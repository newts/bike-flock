# bike-flock notes

Decisions and gotchas, so later sessions don't rediscover them.
Generic Android-on-server setup lives in `~/android-dev/README.md`.

## Facts that differ from CLAUDE.md
- server runs **an Ubuntu-based distro** (Ubuntu 24.04 base), not Debian. Packages come from Ubuntu noble.
- The phone is an **Armor X31 Pro on Android 16 (API 36)**, not Android 14. targetSdk/compileSdk = 36.
- App id: **`local.bikeflock`** (project name bike-flock; "PlateCam" in CLAUDE.md is the same app).
- GitHub: `git@github.com:newts/bike-flock.git` (SSH auth works from server).

## Network
- server LAN: `<lan-address>` on <iface>, gateway <lan-address>. Home SSID `<home-ssid>`.
- server is **not** a WireGuard peer. WG is elsewhere (a 10.x network); still to work out whether
  the phone on WG can reach <lan-address> directly. (Open question for Phase 2.)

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
