# Fast Launcher

A lightweight, single-process iOS-inspired Android shell built with pure Android SDK Java and a `no_std` Rust core (`libiosshell.so`) — **no Gradle, no AndroidX, under 1 MB** (~518 KB APK).

Built and tuned for a Samsung Galaxy F22 (`SM-E225F`, Android 13 / One UI Core 5.1, `720×1600`, 90 Hz) without requiring root.

## Screenshots

### Home, Lock Screen & Control Center

| Home Screen | Lock Screen (Depth Effect, Now Playing) | Control Center |
| :---: | :---: | :---: |
| <img src="preview_home.png" width="240" alt="Home Screen with the Nepali Calendar widget and dynamic Clock and Calendar icons" /> | <img src="preview_lock.png" width="240" alt="Lock Screen with the song as a line of light along the mountain ridge and its title filled with the album cover" /> | <img src="preview_cc.png" width="240" alt="Liquid Glass Control Center" /> |

### Music on the Lock Screen

| Drag the light to seek | Scroll up for notifications |
| :---: | :---: |
| <img src="screenshots/lock_music_seek.png" width="240" alt="Seeking: the light further along the ridge, the time in place of the artist" /> | <img src="screenshots/lock_music_notifications.png" width="240" alt="Notifications scrolled into view, with the music under a shorter clock" /> |

### Dynamic Island (Messages, Calls, Music & Timers)

| Message | Message in Private Mode | Incoming Call |
| :---: | :---: | :---: |
| <img src="screenshots/dynamic_island_message.png" width="240" alt="Dynamic Island message card with sender, text and app badge" /> | <img src="screenshots/dynamic_island_private.png" width="240" alt="Dynamic Island message with the sender and text hidden" /> | <img src="screenshots/dynamic_island_call.png" width="240" alt="Dynamic Island incoming call" /> |

| Music (Now Playing) | Music (Compact Pill) | Timer (Expanded) |
| :---: | :---: | :---: |
| <img src="screenshots/dynamic_island_music.png" width="240" alt="Dynamic Island music card with cover art and a wavy seek bar" /> | <img src="screenshots/dynamic_island_music_pill.png" width="240" alt="Dynamic Island compact music pill" /> | <img src="screenshots/dynamic_island_expanded.png" width="240" alt="Dynamic Island expanded live timer" /> |

### Nepali Calendar

| Month, Tithi & Day Details | Festivals | Year |
| :---: | :---: | :---: |
| <img src="screenshots/calendar_month.png" width="240" alt="Nepali month with tithi, moon phase, nakshatra and sun times" /> | <img src="screenshots/calendar_festivals.png" width="240" alt="Festivals and public holidays of the Nepali year" /> | <img src="screenshots/calendar_year.png" width="240" alt="Year overview with holidays in red" /> |

### Spotlight & Control Panel

| Spotlight Search | Fast Launcher Settings |
| :---: | :---: |
| <img src="screenshots/spotlight.png" width="240" alt="Spotlight Search" /> | <img src="screenshots/settings.png" width="240" alt="Fast Launcher Settings Panel" /> |

### Bundled Native Apps

| Phone (Dialer) | Calculator | Clock (Alarms) | Clock (Timer) |
| :---: | :---: | :---: | :---: |
| <img src="screenshots/phone.png" width="160" alt="Bundled Phone Dialer" /> | <img src="screenshots/calculator.png" width="160" alt="Scientific Calculator" /> | <img src="screenshots/clock_alarms.png" width="160" alt="Alarms list" /> | <img src="screenshots/clock_timer.png" width="160" alt="Clock Timer" /> |

## Features

### Home Screen & Launcher
- **4×6 paged workspace** with critically-damped Rust springs, App Library, edit/jiggle mode, frosted-glass dock, and custom AppWidget + built-in widget hosting (Nepali Calendar with tithi, moon phase and sun times, Analog Clock, Batteries).
- **Dynamic live icons:**
  - **Clock** renders live hour, minute, and ticking orange second hands directly over a GPU-cached dial.
  - **Calendar** renders today's Nepali Bikram Sambat weekday and date, refreshing automatically at midnight.
- **Unlock reveal:** After an unlock the icons and widgets fall into place from in front of the screen, the middle first, as the dock rises from below. The motion is one Rust call per frame over pre-rendered GPU textures, held at the panel's 90 Hz.
- **Apps close into their icons:** An app swiped away shrinks and becomes its icon, on the page or in the dock. For other apps Home answers One UI's gesture with the icon's place and its GPU buffer, draws one frame, and leaves the rest to the compositor. The bundled apps, for which One UI runs no gesture, are flown home by Rust from a picture taken while the finger is still moving.
- **Spotlight search:** Pull down anywhere on the Home Screen for Rust fuzzy app search, suggestions, and tap-outside-to-dismiss behavior.

### Adaptive Liquid Glass Lock Screen
- **iOS 26 tall adaptive clock:** Vector digits generated in Rust so they stretch vertically without distorting stroke thickness, adapting automatically to any wallpaper.
- **Rust wallpaper depth effect:** Analyzes a subsampled copy of the current wallpaper off the UI thread (~1.5–5 ms), fits the clock height to the skyline/subject, adapts glass tint/rim/scrim, and caches only a few-KB `ALPHA_8` mask so foreground peaks cleanly overlap the clock base.
- **Nepali + Gregorian date & bottom circular glass widgets:** Shows both calendars (`Tuesday, Dec 29 · १४ पुष`) above the clock and three circular Liquid Glass widgets above Flashlight & Camera (Battery + temperature, Next Alarm / Clock, Nepali date + month progress ring).
- **Single-stack notifications & privacy:** Collapses resting notifications into one peeking stack and redacts sensitive/private content (messages, emails, OTPs, VoIP calls) while locked.
- **Music in the wallpaper:** No card. The song travels as a line of light along the wallpaper's own ridge, in the two main colours of its album cover, and its title, cut from the clock's glass between Flashlight and Camera, fills with the cover itself as it plays. Slide the light or the title sideways to seek; previous / pause / next work without unlocking. Swiped aside it stays away, with the music playing on, until playback is started again.
- **Rust ridge finder:** Of all lines across the picture, the one with the most contrast, calm above and grainy below, found once per wallpaper in about 3 ms. It is not tuned to any one picture, and one without a clear ridge simply gets no line. The glow is blurred only once; after that a frame moves a clip over a cached screen, and none is drawn that would look the same.
- **Notifications wait below the music:** While something plays they stay out of sight until you scroll up, when the clock shortens and the music moves up under it. Scroll down to put them away; swipe up from the bottom edge to unlock.
- **Private Mode** (Fast Launcher settings): every notification in the Dynamic Island, Notification Center, and Lock Screen shows only its app, never the sender or the text, even while unlocked.

### Liquid Glass Shade & Dynamic Island
- **Split shade:** Top-left pull-down for Notification Center, top-right pull-down for Control Center, frosted directly from the live screen buffer in Rust (`AHardwareBuffer`), laid out like an iPhone's: Settings and Power in the corners, carrier and battery under it, then connectivity, now playing, rotation lock, screen mirroring, Focus, brightness, volume, flashlight, timer, calculator and camera.
- **Dynamic Island:** Live pill and expanded cards for incoming messages and VoIP calls (Signal, WhatsApp, Messenger), phone calls, alarms, timers, stopwatch, and media playback. Its edge is a liquid surface simulated in Rust: it swells as the card pours open, follows the finger, and squeezes back into the pill.
- **Glass edge and a living status bar:** The Island's outline catches the light, tinted by what is inside, and the light runs round it as it opens and closes. The clock and battery are pushed aside by its edge and come back out from behind it, drawn in the same frame as the card. A message's picture pops up and its lines rise into place; the card is as high as they need, and springs to its new size when another one comes.
- **Custom iOS status bar** replacing stock icons when enabled via ADB/Shizuku.

### Five Bundled Native Apps
- **Phone (`PhoneActivity`):** Full default-dialer role holder in Liquid Glass: Calls (favorites as faces above the recents), Contacts and a keypad with T9 matches, on a glass dock whose search button pours out into a field. A call shows the contact's picture over the whole screen, or as a drop of liquid if it is a small one, and its screen pours out of the Dynamic Island and flattens back into its pill.
- **Clock (`ClockActivity`):** World Clock, repeating Alarms, Stopwatch, and Timers synced with the Dynamic Island.
- **Notes (`NotesActivity`):** Laid out like iOS 26: floating glass buttons, a glass search field at the bottom that rides on the keyboard, inset cards with round swipe actions, and a plain page with checklists, bullets and numbered lists that continue by themselves. SQLite-backed, with folders, pinning, Recently Deleted and Rust full-text search.
- **Calendar (`CalendarActivity`):** An offline Nepali patro for 2080–2099 BS that switches between BS and AD months (AD 2000–2099): a swiped month with tithi and Gregorian dates, moon phase, nakshatra, sunrise and sunset (Kathmandu) for any day, a year overview, and 53 festivals and public holidays. Rust computes all of it from the positions of the Sun and the Moon.
- **Calculator (`CalcActivity`):** Black like Apple's, opening with only the basic keys; a small `f(x)` drop above them is tapped or pulled up into a tray of scientific ones that follows the finger (motion and layout in Rust). Rust expression evaluation and persistent calculation history.

## Architecture

```text
ios-shell/
├── rust_core/src/          # no_std Rust JNI library (libiosshell.so)
│   ├── sys.rs              # Closed-form springs, rubber-band, allocator helpers
│   ├── home.rs             # Fuzzy app search, squircle geometry, blur, categories
│   ├── lock.rs             # Adaptive clock vectors, wallpaper depth mask, ridge finder, card layout, BS calendar
│   ├── sky.rs              # Sun and Moon positions, tithi, nakshatra, sun times, Nepali festivals
│   ├── shade.rs            # Liquid Glass shade physics, edge mesh, HardwareBuffer frost
│   ├── calls.rs            # VoIP notification parsing & locked call screen motion
│   ├── island.rs           # Dynamic Island layout & springs
│   ├── reveal.rs           # Home Screen entrance after an unlock
│   ├── land.rs             # A bundled app shrinking into its icon, or a call into the Island
│   ├── notes.rs            # Notes' bottom bar and list marks
│   ├── phone.rs            # Phone dock, keypad, caller's drop, backdrops, call screen out of the Island
│   ├── apps.rs             # T9 search, notes search, alarm/time formatting
│   ├── calcpad.rs          # Calculator keys and the scientific tray that pours out above them
│   └── calc.rs             # Scientific expression parser & formatter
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
Runs host `cargo test` (128 Rust tests), compiles `libiosshell.so` (`aarch64-linux-android`), packages/aligns/signs `ios-shell.apk`, and enforces the `< 1 MB` APK budget.

### Install on device
```bash
./install.sh
```
Installs `ios-shell.apk` via ADB, grants required runtime/special permissions (contacts/call log, storage, overlay, exact alarms), enables `ShellService` (Accessibility) and `ShellNotifications` (Notification Listener), sets the default Home & Dialer roles, and applies the status bar flags.

### After every restart of the phone

```bash
./after-restart.sh
```

Android undoes two things at every restart: the stock status bar and shade come back, and the helper stops. With the phone unlocked and connected this hides the first and starts the second again. The helper (`rust_helper`, a Rust program of 0.7 MB in memory) runs as the ADB shell user and does one thing: it switches mobile data for Control Center, which Android does not let an app do. Only this app can reach it.

### Restore stock phone
```bash
./restore.sh
```
Hands Home and Dialer roles back to Samsung's defaults and restores the stock status bar and shade.
