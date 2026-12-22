# SideMediaPill

A modern `libxposed` (API 101/102) SystemUI module for Android 15–17 (AOSP / LineageOS) that brings a dynamic, interactive media & live-activity capsule to your status bar, a centered frosted-glass **Lockscreen Now Bar**, and an expandable **176dp** Material 3 frosted-glass card stack—paired with a live `RemotePreferences` companion settings app.

---

## Screenshots

| Status Bar Media Pill | Expanded Frosted Glass Card | Lockscreen Now Bar | Companion Settings |
| :---: | :---: | :---: | :---: |
| *Placeholder: `docs/screenshots/status_bar_pill.png`* | *Placeholder: `docs/screenshots/expanded_card.png`* | *Placeholder: `docs/screenshots/lockscreen_now_bar.png`* | *Placeholder: `docs/screenshots/settings_app.png`* |

---

## Features

### 1. Status Bar Media Pill (`StatusBarMediaPillController`)
- **Seamless Injection:** Attaches a rounded capsule immediately after `clock` inside SystemUI's left-side status bar container (`status_bar_start_side_except_heads_up` on LineageOS 24 / Android 17, with fallback to `status_bar_left_side`).
- **Dynamic Styling & Equalizer:** Renders circular album art or activity icon, marquee/ellipsized title or live synced lyrics, a 3-bar animated `MiniEqualizerView`, dynamic palette colors (`ColorExtractor` / `Material3ThemeHelper`), and a stacked card rim when 2+ activities are active.
- **Native Chip Absorption:** Optionally suppresses duplicate SystemUI ongoing/timer status bar chips (`absorb_system_chips`).
- **Gestures & Sizing:** Single tap opens the expanded card, optional double-tap toggles play/pause (`double_tap_play_pause`), and horizontal swipe skips tracks, toggles play/pause (`horizontal_swipe_action`), or cycles queued activities. Configurable max width (`70–180 dp`), corner radius (`8–24 dp`), height (`20–34 dp`), and scale (`80–130%`).

### 2. Lockscreen Now Bar (`LockscreenNowBarController`)
- **Centered Frosted Capsule:** Injects a single-line frosted-glass capsule into `NotificationShadeWindowView` (`Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL`), hooking `KeyguardStateControllerImpl`, `NotificationShadeWindowView`, and `KeyguardBottomAreaView` so it is visible only while on the lockscreen (`isKeyguardLocked && !isKeyguardOccluded`) and hides immediately upon unlock.
- **Platform Glass Blur:** Uses `ViewRootImpl.createBackgroundBlurDrawable()` (`BackgroundBlurDrawable`) with `GradientDrawable` / `setBackgroundBlurRadius` fallbacks, frosted sheen, and a `1.2dp` `SpecularGlassBorderDrawable` rim.
- **Live Readouts & Gestures:** Displays tabular-numeral timers/percentages, `LockscreenEqualizerView`, `+N` stack count badge, horizontal swipe gestures, and tap-to-open lockscreen-anchored `ExpandedMediaCard`. Configurable bottom offset (`16–96 dp`), max width (`160–280 dp`), and height (`32–52 dp`).

### 3. Expanded Frosted Glass Card (`ExpandedMediaCard` & `WavySeekView`)
- **176dp-Class Card Stack:** Non-blocking `WindowManager` overlay (`FLAG_NOT_TOUCH_MODAL`, `FLAG_WATCH_OUTSIDE_TOUCH`) with `SpringAnimation` entrance/dismissal, swipe-up (or swipe-down on lockscreen) dismissal, and horizontal `SnapCardPager` + `PageIndicatorView` paging between **Media** (Page 0) and active **Live Activities** (Page 1+).
- **3-Layer Material 3 Glass:** Combines real-time `BackgroundBlurDrawable` cross-window blur, live `android.R.color.system_*` Material 3 dynamic palette tinting (`Material3ThemeHelper`), and a `1.2dp` beveled specular border.
- **5 Backdrop & 5 Seekbar Styles:**
  - Card Backdrops: `ken_burns`, `ambient_pulse`, `vinyl_art`, `solid_dark`, `aurora_drift`.
  - Interactive `WavySeekView` Styles: `squiggly_wave`, `double_wave`, `equalizer_bars`, `classic_pill`, `comet_trail` with configurable wave speed (`0.5x–2.0x`) and automatic amplitude flattening when paused.
- **Volume Swipe & Audio Route Chip:** Right-half vertical drag adjusts `STREAM_MUSIC` volume with a floating `VolumeOverlayView`; tapping the audio output chip opens SystemUI's Media Output dialog.
- **Synced Lyrics (`LyricsRepository`):** Fetches, parses, and caches time-synced LRC lyrics from [LRCLIB](https://lrclib.net/) for both the pill and the expanded card.
- **Power-Aware Animations (`AnimationPolicy`):** Infinite ambient animations (card glow / aurora drift, equalizer bars, wave seekbar, top-bar shimmer, vinyl spin, island chip shimmer / Ken Burns art) pause while the device is in power-save mode or the battery is at or below 15% without charging, and resume automatically when conditions improve.
- **Island Backdrop Parity (`CommandCenterOverlay`):** The Full Top-Bar island honors the same backdrop style as the expanded card — a faded, blurred album-art backdrop layer (RenderEffect on Android 12+), `aurora_drift` / `ambient_pulse` / `solid_dark` glow modes, Ken Burns art breathing on `ken_burns`, vinyl spin on `vinyl_art` — re-tints its glass frost when dynamic colors change, and keeps its glow breathing while idle so it never freezes dim.

### 4. Unified Live Activities & Hardware Events (`LiveActivityManager` & `HardwareActivityController`)
- **Notification-Backed Activities:** Prioritizes and absorbs ongoing **Calls** (`CallStyle` / `CATEGORY_CALL`), **Turn-by-Turn Navigation** (`CATEGORY_NAVIGATION`), **Android 16/17 Live Updates** (`Notification.ProgressStyle`), **Timers, Stopwatches & Alarms** (`Notification.MetricStyle` & chronometers), **Downloads**, and **Screen/Voice Recordings**, with per-app filtering (`ignored_packages`).
- **SystemUI Hardware Events:**
  - **Flashlight:** Live torch timer and Android 13+ torch strength level adjustment.
  - **Bluetooth Audio:** Connected A2DP/Headset device card with battery level, disconnect action, ignored-device filtering (`ignored_bluetooth_devices`), and configurable auto-remove timeout.
  - **Charging:** Transient wattage (`W`) and battery percentage pop-in on charger plug-in.
  - **Wi-Fi Hotspot:** Active tethering indicator with connected client count and quick turn-off action.

### 5. Auto-Expand Engine (`AutoExpandController`)
- Event-triggered temporary previews on **Track Change**, **Bluetooth Connection**, **Charger Plug-In**, and **Timer/Navigation Start**.
- Supports `none`, `inline` (expands the status bar pill up to `240dp`), or `full` (opens `ExpandedMediaCard` with auto-dismiss that cancels immediately if you interact with the card), with configurable preview duration (`2.0s–8.0s`).

### 6. Material 3 Companion Settings App (`MainActivity` & `App`)
- Binds to `XposedService` via `XposedServiceHelper` (`libxposed-service`) to display live hook status (`Active in SystemUI`, `Scoped — Restart SystemUI`, or `SystemUI Scope Missing`), request the `com.android.systemui` scope, and restart SystemUI (`su -c killall com.android.systemui`).
- Syncs all preferences live over `RemotePreferences` (`side_media_pill_prefs`)—changes apply immediately without rebooting.

---

## Requirements

- **Android Version:** Android 15 – Android 17 (AOSP / LineageOS; `minSdk = 26`, `compileSdk = 37`, `targetSdk = 37`)
- **Root / Xposed Environment:** KernelSU Next (or compatible root solution) with **LSPosed** supporting **`libxposed` API 101/102** (`minApiVersion=101`, `targetApiVersion=102`)
- **Target Scope:** `com.android.systemui` (declared in `META-INF/xposed/scope.list`)

---

## Installation

1. Download the latest signed APK from [Releases](https://github.com/Space-Egg111/SideMediaPill/releases) and install it.
2. Open **LSPosed Manager**, enable **SideMediaPill**, and verify that **System UI** (`com.android.systemui`) is selected in its scope.
3. Open the **SideMediaPill** companion app and tap **Restart SystemUI** (or reboot your device).
4. Configure pill dimensions, glass blur, backdrop/seekbar styles, live activity categories, and auto-expand behavior directly in the app.

---

## Building from Source

### Prerequisites
- **JDK 21** (Temurin or equivalent)
- **Android SDK** with Platform API 37 installed (`compileSdk = 37`)

### Build Commands

```bash
git clone https://github.com/Space-Egg111/SideMediaPill.git
cd SideMediaPill

# Debug APK
./gradlew assembleDebug

# Unsigned Release APK (R8 minification & resource shrinking enabled)
./gradlew assembleRelease
```

### Signed Release Builds

Set the following environment variables before running `./gradlew assembleRelease`:

```bash
export KEYSTORE_PATH=/path/to/release.p12
export KEYSTORE_PASSWORD=your_keystore_password
export KEY_ALIAS=your_key_alias
export KEY_PASSWORD=your_key_password

./gradlew assembleRelease
```

The output APK is written to `app/build/outputs/apk/release/`.

---

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
