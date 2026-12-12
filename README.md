# bike-flock

An Android app that photographs license plates of cars passing a bicycle, plus the receiving side on a
home Linux server where the photos are archived and, later, read with an ALPR model.

- **Phone:** Ulefone Armor X31 Pro (Android 16, MediaTek MT6835). App id `local.bikeflock`.
- **Radar (planned):** Garmin Varia eRTL615 over BLE, to fire bursts automatically when a car approaches.
- **Server:** a home Linux box (Ubuntu-based). It receives bursts over SFTP, archives them by date, and (planned) reads plates with fast-alpr.

The full brief is in [CLAUDE.md](CLAUDE.md). Decisions, measurements and gotchas are in [NOTES.md](NOTES.md).

## How it works

```
 trigger (slider / repeat timer / radar*)
        │
        ▼
 Camera2 burst: cam 0, zoom 2.0x, 8 × 4608x3456 JPEG, 1/1000 s, AF locked
        │
        ▼
 bursts/YYYYMMDD-HHMMSS-<trigger>/000.jpg … 007.jpg + burst.json   (phone, app storage)
        │  network change / new burst / every 15 min / Sync button
        ▼
 SFTP (ed25519 key, pinned host key) → server:/srv/platecam/incoming/<burst>
        │  .part upload → size check → rename; burst.json last; then delete on phone
        ▼
 platecam-archive (systemd path + timer) → /srv/platecam/archive/YYYY/MM/DD/<burst>
        │
        ▼
 alpr/process.py: fast-alpr, per-burst voting → result.json, plates.jpg, plates.sqlite/csv
```
`*` = not built yet.

Each `burst.json` records trigger, time, GPS fix (accuracy, speed, bearing), camera settings, and
per-frame exposure, ISO, focus, AF state and sensor timestamps. It has a slot for a radar snapshot.

## Repo layout

| Path | What |
|---|---|
| `app/src/main/java/local/bikeflock/` | The app (Kotlin, plain Views, no Play Services) |
| `MainActivity`, `SlideToFire` | Preview, slide-to-fire, repeat toggle, status lines |
| `CameraController`, `BurstWriter` | Camera2 burst capture; JPEG + EXIF + `burst.json` |
| `Settings`, `SettingsActivity` | All tunables, sync config, public key / host key display |
| `LocationTracker` | Platform GPS |
| `SshKeys`, `Syncer`, `SyncWorker`, `NetState` | Key generation, SFTP upload, WorkManager scheduling, Wi-Fi/VPN detection |
| `CameraProbe`, `ProbeActivity`, `TestShots`, `FocusSweep` | Diagnostics: Camera2 capability dump, test shots, focus sweep |
| `server/` | Server setup: `setup-server.sh`, sshd drop-in, archiver script and systemd units |
| `alpr/` | Plate reading: `process.py` (fast-alpr + per-burst voting), `requirements.txt` |
| `probe/` | Saved camera probe report |

## Build and install

Requires the Android SDK at `~/Android/Sdk` and JDK 21 (see `~/android-dev/README.md` on the build machine).

```sh
export ANDROID_HOME=~/Android/Sdk          # if your shell didn't load ~/.profile
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat | grep bikeflock
```

Wireless adb (lost when the phone reboots): with USB attached, `adb -d tcpip 5555`, then
`adb connect <phone-ip>:5555`.

## Server setup (one time)

```sh
adb pull /sdcard/Android/data/local.bikeflock/files/platecam.pub server/platecam.pub
sudo bash server/setup-server.sh
```

Run it from your own account; the archive will be owned by you. The script is idempotent. It creates:

- a locked, SFTP-only, chrooted `platecam` user
- `/srv/platecam/{incoming,archive}`
- an sshd drop-in that applies only to `platecam` (validated with `sshd -t` before reload)
- the archiver with its path and timer units

Host addresses and the home SSID are set in the app's Settings screen, not in source. Keys are never committed.

## Status (2026-12-08)

| Phase | State |
|---|---|
| 0: Android build env (command line, no Android Studio) | ✅ Done |
| 1: Camera probe, burst capture, slide-to-fire | ✅ Done. Daylight plates readable at ~8–12 m |
| 2: Sync to server | ✅ LAN sync verified end to end. ⏳ Still to test: burst taken away → auto-upload on return home; sync over WireGuard on cellular |
| 3: Garmin Varia radar over BLE | ⬜ Not started. Waiting for the Python reference code in `reference/` |
| 4: Plate reading on the server (fast-alpr) | 🟡 `alpr/process.py` works on the first 13 bursts (all real plates read correctly); not automated yet, distance uncalibrated |

### Key findings so far

- **No 64 MP for apps.** Camera 0 gives 16 MP binned only. `zoom 2.0` is a real in-sensor crop with
  more detail, so that's the default.
- **Focus distance is uncalibrated** on this phone; the dioptre values it reports are bogus. Bursts use
  "AF lock" instead: trigger AF on the preview, then shoot without re-focusing.
- **1/1000 s** in daylight needs only ISO ~450. Remaining softness comes from the phone's noise
  reduction, not motion blur.
- **IR illumination can't be used.** The night-vision camera (hidden id 2, monochrome) works, but its
  IR LEDs are switched through sysfs that only a system app can write (SELinux). That would need
  root, so night capture is on hold; daylight first.
- WireGuard clients reach the server at its LAN address, so no separate WG host is needed.

### Next

1. Finish the Phase 2 checks above.
2. More daylight bursts of moving cars; consider a calibrated fixed focus from `FocusSweep`.
3. Phase 3 radar, once the reference code is in `reference/`.
4. Phase 4 fast-alpr pipeline with per-burst character voting and plate-size distance estimates.
