# SideMediaPill

A `libxposed` (API 101/102) SystemUI module for Android 15–17 (AOSP / LineageOS) that adds a media & live-activity pill or full top-bar takeover to the status bar, a frosted-glass **Lockscreen Now Bar**, and an expandable card stack—configured live via a Material 3 companion app.

## Features

- **Status Bar Pill & Full Top-Bar Takeover** (`StatusBarMediaPillController`, `FullTopBarController`)
  - Compact side capsule with album art, marquee titles/lyrics, animated equalizer, chip absorption, tap/double-tap/swipe gestures, and configurable size/radius/scale.
  - Optional cutout-aware dual-wing full bar with clock/battery, bottom progress line, stack dots, idle stock-bar restore, and an expandable **Island Dock** (`CommandCenterOverlay`).
- **Lockscreen Now Bar** (`LockscreenNowBarController`)
  - Centered bottom frosted-glass capsule on the lockscreen with timers, equalizer, stack count badge, swipe gestures, and tap-to-expand card.
- **Expanded Frosted Glass Card** (`ExpandedMediaCard`, `WavySeekView`, `Material3ThemeHelper`)
  - Paged card stack for media and active live activities with 3-layer Material 3 frosted glass (`BackgroundBlurDrawable` + dynamic palette tint + specular rim).
  - 5 backdrop styles (`ken_burns`, `ambient_pulse`, `vinyl_art`, `solid_dark`, `aurora_drift`), 5 seekbar styles, LRCLIB synced lyrics, vertical volume swipe, audio output picker, and power-aware animation pausing (`AnimationPolicy`).
- **Live Activities & Hardware Events** (`LiveActivityManager`, `HardwareActivityController`)
  - Tracks calls, navigation, `ProgressStyle` live updates, timers/stopwatches/alarms (`MetricStyle`), downloads, and recordings, plus flashlight (with Android 13+ brightness), Bluetooth audio, charging wattage, and Wi-Fi hotspot.
  - Per-app and per-Bluetooth-device ignore filters and configurable Bluetooth auto-dismiss timeout.
- **Auto-Expand Previews** (`AutoExpandController`)
  - Temporarily expands inline or full-card on track changes, Bluetooth connects, charger plug-in, and new timers/navigation.
- **Companion Settings App** (`MainActivity`)
  - Four-tab Material 3 UI (**General**, **Style**, **Behavior**, **Activities**) with live `RemotePreferences` syncing, persistent LSPosed status indicator, scope request button, and root SystemUI restart.

## Requirements

- Android 15 – 17 (AOSP / LineageOS; `minSdk = 26`, `targetSdk = 37`)
- Root (KernelSU Next or compatible) + LSPosed supporting `libxposed` API 101/102
- Scope: `com.android.systemui`

## Installation

1. Download the latest APK from [Releases](https://github.com/Space-Egg111/SideMediaPill/releases) and install it.
2. Enable **SideMediaPill** in **LSPosed Manager** and confirm **System UI** (`com.android.systemui`) is scoped.
3. Open **SideMediaPill** and tap **Restart SystemUI** (or reboot).

## Building from Source

Requires **JDK 21** and the **Android SDK** with Platform API 37.

```bash
git clone https://github.com/Space-Egg111/SideMediaPill.git
cd SideMediaPill

./gradlew assembleDebug    # Debug APK
./gradlew assembleRelease  # Unsigned release APK (R8 enabled)
```

For signed release builds, set `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` before running `./gradlew assembleRelease`. Outputs are written to `app/build/outputs/apk/`.

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
