# TinyMacro

Tinymacro is the **first ever** macro recorder/player for android that has near 1:1 precision with the recorded macro. It tries it's best to capture the feeling of desktop macro recorder/players by using Shizuku as the backend. But it should be kept in mind that no Android macro recorder/player can truly mimic the feel of desktop macro recorder/players.

## Current State

Currently this app is in **Alpha** state so expect bugs and errors while using this app.

***Please note:** Currently the safety overlay feature is broken. So **please** do not bug report for that.*

## Compiling app

The Gradle wrapper is included as standard build tooling; it is not an APK or a compiled TinyMacro application.

Build configuration:

| Component | Version |
| --- | --- |
| Android Gradle Plugin | 8.7.3 |
| Kotlin | 2.0.21 |
| Gradle wrapper | 8.9 |
| Java toolchain requirement | JDK 17 |
| Android compile / target SDK | 35 |
| Minimum Android SDK | 26 (Android 8.0) |
| Shizuku API / provider | 13.1.5 |

Open this directory in Android Studio with JDK 17 and Android SDK 35 installed. Set the SDK location locally through Android Studio or an uncommitted `local.properties` file. After your own review, use Android Studio or the included wrapper to build. Wrapper and distribution SHA-256 checksums are pinned. You may need Internet access to download the Android plugin, Kotlin, Shizuku artifacts and Gradle distribution.

## Intended flow

1. Install and start [official Shizuku](https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api).
2. Open TinyMacro's launcher icon. If Shizuku is unavailable, the scrollable setup dialog offers both its Play listing and its installed app, with instructions.
3. Authorize TinyMacro in Shizuku. Android also requires **Display over other apps** for the dashboard. Setup exposes battery-optimization and notification settings without asking for Accessibility.
4. With setup complete, the launcher finishes and a silent foreground service owns the floating dashboard. Opening the icon is the only automatic trigger; there is no boot/autostart receiver.
5. Choose **Select script**, then **New script**, enter a name, and select it. Press **Start record** to record immediately. Press Stop to save to the selected script. Recording over an existing script requires confirmation.
6. Choose a recorded script and press **Play**. Floating UI settings include:
   - vertical (default) or horizontal dashboard;
   - opacity, initially 100%;
   - once, indefinitely, a chosen repeat count, or until a chosen active-playback duration.
7. Recording and playback show only the timer, Pause/Resume and Stop controls. The playback timer shows elapsed / maximum; indefinite playback has no finite maximum. Pause time is excluded from active duration.
8. The idle cross button terminates the dashboard and privileged session. Stop the current operation first to return to the idle dashboard. The silent notification also provides a stop/close safety action.

Selection includes create, rename and delete. Duplicate names require an explicit decision; they are not silently overwritten. Floating controls are excluded from captured gestures. Scripts are private to the app and are removed if its data is cleared or the app is uninstalled. No broad storage permission, cloud upload, or background collection outside an explicit recording session is intended.

## Touch fidelity — important

TinyMacro must **not** be described as a universal hardware-identical touch cloner.

The source replaces shell tap/swipe approximations with privileged event capture and framework multi-pointer injection, intended to preserve sampled paths, pointer transitions, contact details supported by the backend, relative ordering, and recorded waits. It does not recreate a game state or wait for a game to be ready.

There are unavoidable boundaries:

- ADB-mode Shizuku normally runs as the Android shell. AOSP permits shell to read input devices but forbids writing the physical touchscreen's event node. Shizuku alone does not bypass that policy.
- Framework `MotionEvent` injection is not raw hardware replay. Android input calibration, resampling/batching, scheduling, game frame timing, and OEM restrictions can change what an app observes.
- The checked-in implementation keeps nanosecond event construction where AOSP exposes it: API 26–28 use the old native initializer, API 29 uses the display/classification native initializer, and API 30–35 use the private Java wrapper. Unknown signatures fail closed instead of silently reducing timing precision.
- Touchscreen protocol and calibration must be supported. Unsupported devices must produce an error, not silently become one-finger/straight-line macros.
- Replay is for the same compatible device/display configuration. Keep orientation, resolution, calibration and game layout unchanged. No automatic scaling is intended.
- Pressure/contact geometry and device-specific axes may not map identically through the framework. Stylus, hover, external displays, unusual touchscreen protocols and vendor axes are not promised.
- An overlay occupies part of the screen: game touches at that location are intercepted. Move the dashboard away from the gesture path. Android or individual apps can hide overlays over protected screens.
- Injected events can be rejected by Android, apps or anti-cheat systems. Use only where allowed; this project does not bypass anti-cheat or security policy.
- Shizuku must be restarted after reboot in non-root mode. If it disappears mid-operation, recording stops and available events are saved as partial; playback stops with an error.
- If an atomic save itself fails, the previous script is preserved and the process-only capture journal is discarded; journals are not presented as recoverable scripts after a process restart.

Read [`docs/DEVICE_CHECKLIST.md`](docs/DEVICE_CHECKLIST.md) for the on-device acceptance checks.
