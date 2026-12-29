# iOS Shell

A lightweight, single-process iOS-inspired Android shell built with pure Android SDK Java and a `no_std` Rust core (`libiosshell.so`) — **no Gradle, no AndroidX, under 1 MB** (~557 KB APK).

Built and tuned for a Samsung Galaxy F22 (`SM-E225F`, Android 13 / One UI Core 5.1, `720×1600`, 90 Hz) without requiring root.

## Screenshots

### Home, Lock Screen & Control Center

| Home Screen | Lock Screen (Depth Effect) | Control Center |
| :---: | :---: | :---: |
| <img src="preview_home.png" width="240" alt="Home Screen with dynamic Clock and Digital Patro icons" /> | <img src="preview_lock.png" width="240" alt="iOS 26 Adaptive Liquid Glass Lock Screen" /> | <img src="preview_cc.png" width="240" alt="Liquid Glass Control Center" /> |

### Spotlight, Control Panel & Fingerprint Glow

| Spotlight Search | iOS Shell Settings | Fingerprint Unlock (Green) | Fingerprint Rejected (Red) |
| :---: | :---: | :---: | :---: |
| <img src="screenshots/spotlight.png" width="190" alt="Spotlight Search" /> | <img src="screenshots/settings.png" width="190" alt="iOS Shell Settings Panel" /> | <img src="screenshots/fingerprint_unlock.png" width="190" alt="Green fingerprint unlock edge glow" /> | <img src="screenshots/fingerprint_reject.png" width="190" alt="Red fingerprint rejection edge glow and redacted notification" /> |

### Bundled Native Apps

| Rust Camera | Calculator | Alarms | Alarm Editor |
| :---: | :---: | :---: | :---: |
| <img src="screenshots/camera.png" width="190" alt="Rust-processed Camera" /> | <img src="screenshots/calculator.png" width="190" alt="Scientific Calculator" /> | <img src="screenshots/clock_alarms.png" width="190" alt="Alarms list" /> | <img src="screenshots/clock_editor.png" width="190" alt="Alarm editor with weekday circles" /> |

## Features

### Home Screen & Launcher
- **4×6 paged workspace** with critically-damped Rust springs, App Library, edit/jiggle mode, frosted-glass dock, and custom AppWidget + built-in widget hosting (Nepali Bikram Sambat Calendar, Analog Clock, Batteries).
- **Dynamic live icons:**
  - **Clock** renders live hour, minute, and ticking orange second hands directly over a GPU-cached dial.
  - **Digital Patro** (`com.rudrakx.calendar`) dynamically renders today's Nepali Bikram Sambat weekday and date, refreshing automatically at midnight.
- **Spotlight search:** Pull down anywhere on the Home Screen for Rust fuzzy app search, suggestions, and tap-outside-to-dismiss behavior.

### Adaptive Liquid Glass Lock Screen
- **iOS 26 tall adaptive clock:** Vector digits generated in Rust so they stretch vertically without distorting stroke thickness, adapting automatically to any wallpaper.
- **Rust wallpaper depth effect:** Analyzes a subsampled copy of the current wallpaper off the UI thread (~1.5–5 ms), fits the clock height to the skyline/subject, adapts glass tint/rim/scrim, and caches only a few-KB `ALPHA_8` mask so foreground peaks cleanly overlap the clock base.
- **Nepali + Gregorian date & bottom circular glass widgets:** Shows both calendars (`Tuesday, Dec 29 · १४ पुष`) above the clock and three circular Liquid Glass widgets above Flashlight & Camera (Battery + temperature, Next Alarm / Clock, Nepali date + month progress ring).
- **Single-stack notifications & privacy:** Collapses resting notifications into one peeking stack and redacts sensitive/private content (messages, emails, OTPs, VoIP calls) while locked.
- **Side-edge fingerprint glow:** 90 fps emerald-green unlock bloom and crimson-red rejection pulse + padlock shake anchored at the side-mounted fingerprint key, with zero idle memory overhead.

### Liquid Glass Shade & Dynamic Island
- **Split shade:** Top-left pull-down for Notification Center, top-right pull-down for Control Center, frosted directly from the live screen buffer in Rust (`AHardwareBuffer`), with interactive connectivity, brightness, volume, Focus/DND, flashlight, media, and quick-launch controls.
- **Dynamic Island:** Live pill and expanded cards for phone calls, VoIP calls (Signal, WhatsApp, Messenger), alarms, timers, stopwatch, and media playback.
- **Custom iOS status bar** replacing stock icons when enabled via ADB/Shizuku.

### Five Bundled Native Apps
- **Phone (`PhoneActivity`):** Full default-dialer role holder with Favorites, Recents, Contacts, T9 keypad search in Rust, and iOS-style in-call screen.
- **Clock (`ClockActivity`):** World Clock, repeating Alarms, Stopwatch, and Timers synced with the Dynamic Island.
- **Notes (`NotesActivity`):** SQLite-backed notes, folders, pinning, Recently Deleted, checklist formatting, and Rust full-text search.
- **Calculator (`CalcActivity`):** Basic + scientific modes with Rust expression evaluation and persistent calculation history.
- **Camera (`CameraActivity`):** Zero-lag 3-thread Camera2 pipeline with a multi-threaded `no_std` Rust computational photography engine (`YUV_420_888`):
  - Instant viewfinder thumbnail (`~3–6 ms`) with background Rust processing and NV21 JPEG + EXIF saving.
  - **Photo** (`Off` / `HDR` / `HDR+` EV-bracketed exposure fusion with handheld alignment & ghost rejection), **Night**, **40-frame streaming Astrophotography**, **Portrait** (face-aware bokeh), **Video** (1080p H.264 + stabilization + pause/resume), **Time-Lapse** (`5×`–`60×`), and **Slow-Mo** (`ConstrainedHighSpeedCaptureSession`).
  - Four color profiles (`Pixel Natural`, `Vivid`, `Leica Moody`, `Monochrome`), sharpness control, tap-to-focus + EV slider + AE/AF lock, grid, timer, and horizon level.

## Architecture

```text
ios-shell/
├── rust_core/src/          # no_std Rust JNI library (libiosshell.so)
│   ├── sys.rs              # Closed-form springs, rubber-band, allocator helpers
│   ├── home.rs             # Fuzzy app search, squircle geometry, blur, categories
│   ├── lock.rs             # Adaptive clock vectors, wallpaper depth mask, card layout, BS calendar, glow
│   ├── shade.rs            # Liquid Glass shade physics, edge mesh, HardwareBuffer frost
│   ├── calls.rs            # VoIP notification parsing & locked call screen motion
│   ├── island.rs           # Dynamic Island layout & springs
│   ├── apps.rs             # T9 search, notes search, alarm/time formatting
│   ├── calc.rs             # Scientific expression parser & formatter
│   └── camera.rs           # Alignment, HDR+ fusion, Night/Astro stacker, bokeh, tone & sharpening
├── src/com/f22/iosshell/   # Pure Android SDK Java UI & system integration
├── res/                    # Vector drawables, adaptive icons, styles, strings
├── build.sh                # Reproducible zero-Gradle build (cargo test -> NDK -> aapt2 -> javac -> d8 -> apksigner)
├── install.sh              # ADB install + permissions, roles, Accessibility & Notification Listener grants
└── restore.sh              # Restores stock Samsung launcher, dialer & status bar
```

## Build & Install

### Prerequisites
- Rust toolchain with `aarch64-linux-android` target
- Android SDK (`build-tools/36.0.0`, `platforms/android-36`, `ndk/27.1.12297006`)
- OpenJDK 11+ and `adb`

Override `SDK=/path/to/android/sdk` if your Android SDK is not at `$HOME/Library/Android/sdk`.

### Build
```bash
./build.sh
```
Runs host `cargo test` (80 Rust tests), compiles `libiosshell.so` (`aarch64-linux-android`), packages/aligns/signs `ios-shell.apk`, and enforces the `< 1 MB` APK budget.

### Install on device
```bash
./install.sh
```
Installs `ios-shell.apk` via ADB, grants required runtime/special permissions (`CAMERA`, `RECORD_AUDIO`, contacts/call log, storage, overlay, exact alarms), enables `ShellService` (Accessibility) and `ShellNotifications` (Notification Listener), sets the default Home & Dialer roles, and applies the status bar flags.

### Restore stock phone
```bash
./restore.sh
```
Hands Home and Dialer roles back to Samsung's defaults and restores the stock status bar and shade.
