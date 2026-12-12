#!/usr/bin/env python3
"""
Read plates in archived bursts with fast-alpr and vote across the frames of each burst.

For every burst folder (one containing burst.json) that has no result.json yet:
  * run the plate detector + OCR on every frame,
  * group the reads into distinct plates (text similarity, or box position in nearby frames),
  * vote each character, weighted by the OCR's per-character confidence,
  * estimate distance from plate width: distance_m = focal_px * 0.305 / plate_width_px,
  * write result.json and plates.jpg (best crop per plate) next to the frames,
  * upsert one row per plate into an SQLite index (and plates.csv) at the archive root.

Usage:  process.py [--archive DIR] [--force] [--only BURST_NAME ...]
"""
import argparse
import csv
import json
import os
import sqlite3
import sys
import time
from collections import Counter, defaultdict
from pathlib import Path

import cv2
import numpy as np

DETECTOR = "yolo-v9-s-608-license-plate-end2end"
OCR = "cct-s-v2-global-model"
PLATE_W_M = 0.305  # US plate, 12 in

# Focal length in pixels for camera 0 at zoom 1.0 on the full 4624 px sensor width (from the probe:
# 5.43 mm lens). Scaled by zoom ratio and JPEG width. UNCALIBRATED: replace with a measured value
# (photo of a plate at a known distance) and distances become real; until then they are estimates.
FOCAL_PX_1X_SENSOR = 3398.0
SENSOR_W_PX = 4624
CALIBRATED = False

REVIEW_BELOW = 0.80  # overall confidence under this -> flag for human review
MIN_PLATE_PX = 60    # ignore detections narrower than this (unreadable noise)


def load_alpr():
    from fast_alpr import ALPR
    return ALPR(detector_model=DETECTOR, ocr_model=OCR, ocr_device="cpu")


def focal_px(meta):
    cam = meta.get("camera", {})
    zoom = float(cam.get("zoom_ratio") or 1.0)
    w = int(str(cam.get("jpeg_size", "4608x3456")).split("x")[0])
    return FOCAL_PX_1X_SENSOR * zoom * w / SENSOR_W_PX


def char_confs(ocr):
    c = ocr.confidence
    if isinstance(c, (list, tuple, np.ndarray)):
        c = [float(x) for x in c]
        return c[: len(ocr.text)] + [min(c) if c else 0.0] * max(0, len(ocr.text) - len(c))
    return [float(c)] * len(ocr.text)


def read_frames(alpr, burst: Path, meta):
    reads = []
    frames = sorted(burst.glob("[0-9][0-9][0-9].jpg"))
    by_name = {f.get("file"): f for f in meta.get("frames", [])}
    fpx = focal_px(meta)
    for idx, fp in enumerate(frames):
        img = cv2.imread(str(fp))
        if img is None:
            continue
        for r in alpr.predict(img):
            b = r.detection.bounding_box
            w = b.x2 - b.x1
            if w < MIN_PLATE_PX or r.ocr is None or not r.ocr.text:
                continue
            text = r.ocr.text.replace("_", "").strip()
            if not text:
                continue
            cc = char_confs(r.ocr)[: len(text)]
            fm = by_name.get(fp.name, {})
            reads.append({
                "frame": fp.name, "idx": idx, "t_rel_ms": fm.get("t_rel_ms"),
                "text": text, "char_conf": [round(x, 3) for x in cc],
                "conf": round(float(np.mean(cc)), 3), "det_conf": round(float(r.detection.confidence), 3),
                "box": [int(b.x1), int(b.y1), int(b.x2), int(b.y2)], "width_px": int(w),
                "distance_m": round(fpx * PLATE_W_M / w, 2),
            })
    return reads, len(frames)


def similar(a, b):
    """Rough text similarity in [0,1] (1 - normalized edit distance)."""
    if a == b:
        return 1.0
    la, lb = len(a), len(b)
    d = list(range(lb + 1))
    for i in range(1, la + 1):
        prev, d[0] = d[0], i
        for j in range(1, lb + 1):
            cur = d[j]
            d[j] = min(d[j] + 1, d[j - 1] + 1, prev + (a[i - 1] != b[j - 1]))
            prev = cur
    return 1 - d[lb] / max(la, lb)


def group(reads, frame_w):
    """Greedy grouping: a read joins a group if its text is similar to the group's,
    or its box centre is near a member's in a frame within 2 of it."""
    groups = []
    for r in sorted(reads, key=lambda r: (r["idx"], -r["width_px"])):
        cx = (r["box"][0] + r["box"][2]) / 2
        cy = (r["box"][1] + r["box"][3]) / 2
        best, best_s = None, 0.0
        for g in groups:
            if any(m["idx"] == r["idx"] for m in g):
                continue  # one read per frame per plate
            s = max(similar(r["text"], m["text"]) for m in g)
            for m in g:
                if abs(m["idx"] - r["idx"]) <= 2:
                    mx = (m["box"][0] + m["box"][2]) / 2
                    my = (m["box"][1] + m["box"][3]) / 2
                    if np.hypot(cx - mx, cy - my) < 0.08 * frame_w:
                        s = max(s, 0.75)
            if s >= 0.6 and s > best_s:
                best, best_s = g, s
        if best is None:
            groups.append([r])
        else:
            best.append(r)
    return groups


def vote(members, n_frames):
    """Confidence-weighted per-character vote among reads of the most-supported length."""
    len_w = defaultdict(float)
    for m in members:
        len_w[len(m["text"])] += m["conf"]
    L = max(len_w, key=len_w.get)
    same = [m for m in members if len(m["text"]) == L]
    plate, confs, alts = [], [], []
    for i in range(L):
        w = defaultdict(float)
        for m in same:
            w[m["text"][i]] += m["char_conf"][i]
        ch = max(w, key=w.get)
        total = sum(w.values())
        # share of the vote, times the mean confidence of the reads that agreed
        agree = [m["char_conf"][i] for m in same if m["text"][i] == ch]
        c = (w[ch] / total) * (sum(agree) / len(agree))
        plate.append(ch)
        confs.append(round(c, 3))
        if len(w) > 1:
            alts.append({"pos": i, "votes": {k: round(v, 2) for k, v in sorted(w.items(), key=lambda kv: -kv[1])}})
    text = "".join(plate)
    overall = round(min(confs), 3) if confs else 0.0
    support = len(same) / max(1, n_frames)
    reasons = []
    if overall < REVIEW_BELOW:
        reasons.append(f"low confidence {overall:.2f}")
    if len(members) < 2:
        reasons.append("seen in only 1 frame")
    if len(same) < 0.6 * len(members):
        reasons.append(f"{len(members) - len(same)} read(s) of a different length")
    dists = [m["distance_m"] for m in members]
    return {
        "plate": text, "confidence": overall, "char_conf": confs,
        "frames_seen": len(members), "frames_agreeing_length": len(same), "frame_support": round(support, 2),
        "disagreements": alts, "review": bool(reasons), "review_reasons": reasons,
        "closest_m": round(min(dists), 2), "farthest_m": round(max(dists), 2),
        "distance_track": [{"frame": m["frame"], "t_rel_ms": m["t_rel_ms"], "distance_m": m["distance_m"]}
                           for m in sorted(members, key=lambda m: m["idx"])],
        "best_frame": max(members, key=lambda m: (m["conf"], m["width_px"]))["frame"],
        "reads": [{k: m[k] for k in ("frame", "text", "conf", "det_conf", "width_px", "distance_m")}
                  for m in sorted(members, key=lambda m: m["idx"])],
        "_best": max(members, key=lambda m: (m["conf"], m["width_px"])),
    }


def closing_speed(track):
    pts = [(p["t_rel_ms"] / 1000.0, p["distance_m"]) for p in track if p["t_rel_ms"] is not None]
    if len(pts) < 3 or pts[-1][0] - pts[0][0] < 0.2:
        return None
    t, d = np.array(pts).T
    slope = np.polyfit(t, d, 1)[0]  # m/s, negative = approaching
    return round(float(-slope), 2)


def crops_sheet(burst: Path, plates):
    tiles = []
    for p in plates:
        b = p["_best"]
        img = cv2.imread(str(burst / b["frame"]))
        x1, y1, x2, y2 = b["box"]
        pad = int(0.25 * (x2 - x1))
        crop = img[max(0, y1 - pad):y2 + pad, max(0, x1 - pad):x2 + pad]
        scale = 360 / max(1, crop.shape[1])
        crop = cv2.resize(crop, (360, max(1, int(crop.shape[0] * scale))))
        label = np.full((34, 360, 3), 255, np.uint8)
        tag = f"{p['plate']}  {p['confidence']:.2f}{'  REVIEW' if p['review'] else ''}"
        cv2.putText(label, tag, (6, 24), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (0, 0, 200) if p["review"] else (0, 120, 0), 2)
        tiles.append(np.vstack([label, crop]))
    if not tiles:
        return
    h = max(t.shape[0] for t in tiles)
    tiles = [np.vstack([t, np.full((h - t.shape[0], 360, 3), 255, np.uint8)]) for t in tiles]
    cv2.imwrite(str(burst / "plates.jpg"), np.hstack(tiles), [cv2.IMWRITE_JPEG_QUALITY, 90])


def process(alpr, burst: Path):
    meta = json.loads((burst / "burst.json").read_text())
    t0 = time.time()
    reads, n_frames = read_frames(alpr, burst, meta)
    frame_w = int(str(meta.get("camera", {}).get("jpeg_size", "4608x3456")).split("x")[0])
    plates = [vote(g, n_frames) for g in group(reads, frame_w)]
    plates.sort(key=lambda p: (-p["frames_seen"], -p["confidence"]))
    for p in plates:
        p["closing_speed_mps"] = closing_speed(p["distance_track"])
    crops_sheet(burst, plates)
    gps = meta.get("gps") or {}
    result = {
        "format": "bike-flock-result/1", "burst": burst.name, "time": meta.get("time"),
        "gps": {k: gps.get(k) for k in ("lat", "lon", "accuracy_m", "speed_kmh", "bearing_deg")},
        "models": {"detector": DETECTOR, "ocr": OCR},
        "focal_px": round(focal_px(meta), 1), "distance_calibrated": CALIBRATED,
        "frames": n_frames, "processing_s": round(time.time() - t0, 2),
        "plates": [{k: v for k, v in p.items() if not k.startswith("_")} for p in plates],
    }
    tmp = burst / "result.json.tmp"
    tmp.write_text(json.dumps(result, indent=2))
    tmp.replace(burst / "result.json")
    return result


def index(db: sqlite3.Connection, res):
    db.execute("DELETE FROM plates WHERE burst = ?", (res["burst"],))
    for p in res["plates"]:
        db.execute(
            "INSERT INTO plates VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            (res["burst"], res["time"], res["gps"].get("lat"), res["gps"].get("lon"), p["plate"],
             p["confidence"], p["frames_seen"], p["closest_m"], p["closing_speed_mps"], int(p["review"]),
             "; ".join(p["review_reasons"])))
    db.commit()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--archive", default=os.environ.get("PLATECAM_ARCHIVE", "/srv/platecam/archive"))
    ap.add_argument("--force", action="store_true", help="re-process bursts that already have result.json")
    ap.add_argument("--only", nargs="*", help="burst folder names to process")
    a = ap.parse_args()
    root = Path(a.archive)
    bursts = sorted(p.parent for p in root.glob("*/*/*/*/burst.json"))
    if a.only:
        bursts = [b for b in bursts if b.name in a.only]
    todo = [b for b in bursts if a.force or not (b / "result.json").exists()]
    if not todo:
        return
    db = sqlite3.connect(root / "plates.sqlite")
    db.execute("""CREATE TABLE IF NOT EXISTS plates (burst TEXT, time TEXT, lat REAL, lon REAL, plate TEXT,
                  confidence REAL, frames_seen INT, closest_m REAL, closing_speed_mps REAL, review INT, reasons TEXT)""")
    alpr = load_alpr()
    for b in todo:
        try:
            r = process(alpr, b)
        except Exception as e:  # keep going; one bad burst shouldn't stop the rest
            print(f"{b.name}: ERROR {e}", file=sys.stderr)
            continue
        index(db, r)
        summary = ", ".join(f"{p['plate']} {p['confidence']:.2f} x{p['frames_seen']} {p['closest_m']}m"
                            + (" REVIEW" if p["review"] else "") for p in r["plates"]) or "no plates"
        print(f"{b.name}: {summary}  ({r['processing_s']} s)")
    with open(root / "plates.csv", "w", newline="") as f:
        w = csv.writer(f)
        cur = db.execute("SELECT * FROM plates ORDER BY time, burst")
        w.writerow([c[0] for c in cur.description])
        w.writerows(cur)
    db.close()


if __name__ == "__main__":
    main()
