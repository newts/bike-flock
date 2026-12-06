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
