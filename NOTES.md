# bike-flock notes

Decisions and gotchas, so later sessions don't rediscover them.
Generic Android build-machine setup lives in `~/android-dev/README.md` on the build PC.
Machine- and network-specific details (hostnames, IPs, SSID, fingerprints) are in `LOCAL.md`, which is gitignored.

## Facts that differ from CLAUDE.md
- The build PC / server runs an Ubuntu-24.04-based distro, not Debian.
- The phone is an **Armor X31 Pro on Android 16 (API 36)**, not Android 14. targetSdk/compileSdk = 36.
- App id: **`local.bikeflock`** (project name bike-flock; "PlateCam" in CLAUDE.md is the same app).
- GitHub: `git@github.com:newts/bike-flock.git` (SSH auth).

## Network
- The server sits on the home LAN; the home SSID and its address are set in the app (see LOCAL.md).
- The server is **not** a WireGuard peer; WG runs elsewhere and routes the LAN (see Phase 2).

## Build environment (Phase 0)
- JDK 21 (apt), SDK in `~/Android/Sdk`, AGP 9.5.3, Gradle 9.9.3 (wrapper).
- `sdkmanager` is deprecated → `android sdk install ...` (package names use `/`).
- AGP 9 has built-in Kotlin; don't apply the kotlin-android plugin.
- adb screencap is black when the phone screen is off/locked.

## Camera probe results (Phase 1a, 2026-12-06), full report in `probe/camera-probe.txt`
SoC MediaTek MT6835 (Dimensity 6300), camera HAL is HIDL Camera3.

| id | listed? | facing | pixel array | focal | notes |
|---|---|---|---|---|---|
| 0 | yes | back | 4624x3472 (16 MP) | 5.43 mm f/1.9, ~25 mm eq | main IMX682, **binned only**; flash; FULL |
| 1 | yes | front | 2304x1728 | 3.55 mm | fixed focus |
| 2 | **no** | back | 5760x4312 (24.8 MP) | 5.43 mm f/1.8 | hidden; probably the 25 MP night-vision cam (physical size looks copied from cam 0) |
| 3 | **no** | back | 1600x1200 | 2.24 mm, 106° FOV | hidden; the 2 MP macro, fixed focus |

- **No 64 MP for apps.** Camera 0 has no MAXIMUM_RESOLUTION stream map, no ULTRA_HIGH_RESOLUTION_SENSOR,
  no REMOSAIC. Largest output 4608x3456 JPEG/YUV ("high-res" list, 15 fps); 4096x3072 YUV at 20 fps.
  → `CONTROL_ZOOM_RATIO = 2.0` is the only hope of extra detail; must compare 1x crop vs 2x.
- **Manual exposure: yes** on all cameras (MANUAL_SENSOR, BURST_CAPTURE, FULL level on 0/1/2).
  Exposure 1/10000 s .. 16 s, ISO 100..16000 (analog to 6400). 1/1000 s is fine.
- Zoom ratio range 1.0–4.0. AF: continuous/auto/off on cam 0 and 2. No OIS, no EIS.
- Focal length in px for distance estimates (cam 0, 4624 wide): ≈ 3398 px at 1x. Calibrate anyway.
- Cameras 2 and 3 don't appear in `cameraIdList`, but **both open and stream fine** by id ("2", "3").
- **Camera 2 is monochrome** (output is grayscale): the IR night-vision camera. 5760x4320 JPEG,
  AF works, zoom 1–4. Worth trying for night plates (plates are retroreflective; ALPR cams use IR).
  The IR LEDs are not exposed through Camera2 as far as we know (cam 2 reports flash=false).
- Camera 3 (macro) is fixed focus and blurry beyond ~10 cm: useless for plates.
- **Zoom 2.0 on cam 0 gives real extra detail**, not just an upscaled crop. Test (window screen mesh, 2026-12-06):
  1x centre crop upscaled 2x vs native 2x frame → edge variance 572 vs 2610; mesh visibly resolved at 2x
  with the colour aliasing typical of an in-sensor quad-Bayer remosaic crop. So default capture = cam 0,
  zoom 2.0, 4608x3456 JPEG. (Cam 2 1x vs 2x comparison invalid: the 1x shot missed focus.)
- Test-shot gotchas: JPEGs come out sideways (sensor orientation 90°, we didn't set JPEG_ORIENTATION);
  "high-res" sizes on the front camera are upscaled (4608x3456 from a 2304x1728 sensor).
- Gotcha: with the screen off/locked, camera streaming fails with `Error starting camera streaming ops: -13`
  (app-op denied) and the device closes. Test with the phone unlocked and the app in front.

## Phase 1b/1c: burst capture (2026-12-06)
- App structure (plain Views, no Compose/AppCompat; only dependency is androidx.exifinterface):
  `MainActivity` (preview + slider + status), `SettingsActivity`, `ProbeActivity` (1a probe + test shots),
  `CameraController` (Camera2), `BurstWriter` (files, EXIF, burst.json), `LocationTracker`, `SlideToFire`.
- Exposure: the preview runs auto-exposure; on trigger the burst uses the fixed shutter (default 1/1000 s) and
  ISO = preview_ISO × preview_exposure / shutter, capped at the ISO cap (default 3200; analog max is 6400).
  `iso_capped: true` in burst.json means the frames are darker than the meter wanted.
- Focus: default "freeze": AF off for the burst, lens set to the distance continuous AF last reported.
- Burst speed (cam 0, 4608x3456, 2x zoom, 1/1000 s): first ~6 frames at 33 ms intervals (30 fps, faster than
  the 15 fps min-frame-duration claims), then 100–170 ms gaps. Needed ImageReader maxImages = burst+2;
  with 6 buffers it stalled after 4 frames. 8 frames ≈ 430 ms.
- The HAL applies JPEG_ORIENTATION by rotating pixels (EXIF Orientation = 0); portrait gives 3456x4608.
- Rolling shutter skew ≈ 32 ms at full size: moving cars will lean slightly. Fine for plates.
- Sensor timestamps are not REALTIME on this phone, so per-frame wall time = trigger time + offset from frame 0.
- burst.json is written last via a .tmp file + rename (Phase 2 relies on its presence = complete).
- User says the IR camera (id 2) switches its IR LEDs on automatically in the dark. Intended use: plates
  closer than ~3 m. Cameras can't run concurrently (no concurrent camera id sets), so switching 0↔2 on the fly
  (e.g. by radar distance) means closing and reopening the camera: expect ~0.5–1 s. Revisit in Phase 3.

## Focus (parking-lot test, 2026-12-06 15:50, 13 bursts in ~/bike-flock-data/bursts)
- **All plates were out of focus** (defocus, not motion blur: 1/1000 s). Burst used focus mode "freeze":
  AF off at the LENS_FOCUS_DISTANCE preview AF reported. Preview reported PASSIVE_FOCUSED at ~4.0 "dpt"
  for subjects 3–10 m away. LENS_INFO_FOCUS_DISTANCE_CALIBRATION is UNCALIBRATED on cam 0, and in practice
  the reported number does not put the lens back in focus when used as a manual value.
- Fix: default focus mode is now **"lock"**: send CONTROL_AF_TRIGGER_START on the preview stream at trigger
  (locks the lens wherever continuous AF has it), burst with AF_MODE_CONTINUOUS_PICTURE and no trigger
  (stays locked), then AF_TRIGGER_CANCEL afterwards. No distance numbers involved.
  (Setting key renamed focusMode → focusMode2 so old installs pick up the new default.)
- Probe → **Focus sweep** shoots continuous-AF + manual values 0–10 and scores centre sharpness, to find which
  manual value really focuses at a measured distance (for a future fixed-focus mode). Not yet calibrated.
- Exposure at dusk: preview metered 1/30 s ISO ~150–330 → 1/1000 s wanted ISO 5000–11000, capped at 3200
  (~1.5 stops under). Images dim but usable. Daylight should be fine; at dusk consider 1/500 s or ISO cap 6400.
- Aiming: phone held portrait put cars in the top third, 2/3 asphalt. Holding landscape gives landscape
  frames (JPEG orientation follows the device).

## Wireless adb
- `adb -d tcpip 5555` once over USB, then `adb connect <phone-ip>:5555` (reserve the phone's DHCP address on
  the router to keep it). Survives unplugging, not a phone reboot.

## IR illumination (night test 2026-12-06 17:34)
- IR burst (cam 2, 1/250 s, ISO 6400) came out black (mean luminance ~1/255): **the IR LEDs did not turn on**.
- The LEDs are not a camera feature: no Camera2 or MediaTek vendor tag controls them (`dumpsys media.camera`).
  The stock camera (`com.mediatek.camera`, /system_ext/app/PriCamera, a SYSTEM/persistent app) writes
  `1`/`0` to `/sys/class/flash_irtouch/flash_irtouch_data/irtouch_value` (method `setRedLightValue`;
  older builds used `/sys/class/flashlight_core/flashlight/flashlight_irtorch`). Props: ro.odm.infrared=1.
- SELinux blocks both the adb shell and our app (`runas_app` context): "Permission denied". **Without root,
  a third-party app cannot switch the IR LEDs.** Options: root (bootloader unlock + Magisk, wipes the phone),
  an external 850 nm IR illuminator (cam 2 sees any IR), or the stock app hand-off trick (untested, unlikely).

## Phase 2: sync (2026-12-06)
- **Library:** `com.github.mwiede:jsch` 2.28.9 + `org.bouncycastle:bcprov-jdk18on` 1.87. JSch picks JDK 11/15
  classes for XDH/EdDSA from META-INF/versions, which Android (D8) ignores, so `SshKeys` forces JSch's
  Bouncy Castle implementations: `xdh`, `keypairgen.eddsa`, `keypairgen_fromprivate.eddsa`, `ssh-ed25519`
  → `com.jcraft.jsch.bc.*`. No BC provider registration needed (JSch uses BC's lightweight API).
- **Gotcha:** `KeyPair.writePrivateKey()` throws UnsupportedOperationException for Ed25519 (PEM format);
  use `writeOpenSSHv1PrivateKey(out, null)`.
- Phone key: Ed25519, private in `filesDir/ssh/id_ed25519` (app-only), public copied to
  `/sdcard/Android/data/local.bikeflock/files/platecam.pub`.
- Host key pinned TOFU as a SHA256 fingerprint in prefs, one pin for all addresses. Verify the pin against
  `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub` on the server.
- Path choice: SSID == home → LAN; VPN up → WG host (empty = LAN host); then try the rest anyway with a 2 s
  TCP test, because the SSID is usually hidden to background work.
- **WireGuard:** the sshd log shows logins from WG client addresses, so WG clients reach the server at its LAN
  address directly (the WG server routes the LAN). wgHost left empty = use LAN address.
- Remote protocol: `incoming/<burst>.part/`, files as `x.part` → size check → rename, burst.json last, list +
  compare sizes, then rename dir to `<burst>` (atomic; triggers the path unit). Archiver moves it to
  `archive/YYYY/MM/DD/` (owned by the user who ran setup) and leaves `incoming/done/<burst>` so a crash-retry doesn't re-upload.
- Triggers: NetworkCallback (default network + any Wi-Fi), WorkManager periodic 15 min, after every burst,
  and the Sync button. Uploaded bursts are logged to files/uploaded.log.
- Server side: `server/setup-server.sh` (run with sudo; idempotent). sshd drop-in validated with `sshd -t`;
  it ends with `Match all` because it is Included at the top of sshd_config. Check the firewall allows SSH from
  the LAN and WG subnet.
- Test trick: adb shell can create folders in /sdcard/Android/data/local.bikeflock/files/bursts/ to fake a burst.

### Phase 2 verified (2026-12-07)
- Setup script run; first real sync over home Wi-Fi uploaded 2 bursts, archived to
  /srv/platecam/archive/YYYY/MM/DD/ owned by the setup user, deleted from phone.
- Gotcha: sync-now used ExistingWorkPolicy.KEEP, so a failed attempt sitting in retry backoff swallowed later
  network-change kicks. Now REPLACE (Syncer.running guards overlap).
- Daylight burst 20261207-121655-slider: 1/1000 s ISO 449, AF lock (af_state 4) on all frames; plates at ~8-12 m
  readable at full res. Softness is NR, not blur/focus.
- Non-login shells here lack ANDROID_HOME: `export ANDROID_HOME=~/Android/Sdk` before ./gradlew.

### Background killing (2026-12-10)
- 11 bursts sat on the phone for 7 h: the app was `stopped=true` (force-stopped), which cancels all WorkManager
  jobs until the app is opened again. Culprits: MediaTek **DuraSpeed** (com.mediatek.duraspeed, force-stops
  background apps), the vendor `background_power_saving_enable=1`, and the app being background-restricted
  (`RUN_ANY_IN_BACKGROUND: ignore`).
- Fixed over adb: `cmd appops set local.bikeflock RUN_ANY_IN_BACKGROUND allow` and
  `cmd deviceidle whitelist +local.bikeflock`. DuraSpeed's allow-list must be set on the phone
  (Settings > DuraSpeed, or `am start -n com.mediatek.duraspeed/.DuraSpeedMainActivity`).
- App now also kicks a sync on every MainActivity.onResume, so opening the app always uploads.
- Daylight parking-lot test: 11 repeat bursts, 1/1000 s ISO 250-830, AF locked; all plates readable at full res.

## Phase 4: plate reading (2026-12-11)
- `alpr/process.py`, venv in `alpr/.venv` (gitignored; `python3 -m venv alpr/.venv && alpr/.venv/bin/pip install -r alpr/requirements.txt`).
  Run: `alpr/.venv/bin/python alpr/process.py [--force] [--only <burst>]`. Writes `result.json` + `plates.jpg` per
  burst and `plates.sqlite` / `plates.csv` at the archive root. CPU only (~0.25 s/frame, ~2 s/burst).
- Detector `yolo-v9-s-608` (t-384 found the same plates on this set but s-608 had higher det conf and found one more
  background plate); OCR `cct-s-v2-global-model` gives per-character confidences.
- Frames go to the detector whole (4608 px downscaled to 608): plates >= ~120 px wide in the JPEG are still found.
  If small/far plates get missed later, try tiling the frame before detection.
- Voting: reads grouped by text similarity or box position in nearby frames; per-character confidence-weighted vote
  among reads of the most-supported length. Review flag: confidence < 0.80, seen in 1 frame, or < 60% of reads agree on length.
- First run on 13 bursts: every real plate read correctly at 0.84-1.00; the dealer "Motor Vehicle Plates" card scored
  0.06 and was flagged. Distances use an UNCALIBRATED focal length (3398 px at 1x for the 4624 px sensor): calibrate
  with a plate at a measured distance and set FOCAL_PX_1X_SENSOR / CALIBRATED in process.py.
- Closing speed from plate-width change is noisy for small or edge-clipped plates; fine for big near ones
  (walking test gave ~0.85 m/s vs GPS 2.6 km/h).
- Not automated yet: run by hand, or add a systemd unit running as the archive owner after platecam-archive.
