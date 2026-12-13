# TinyMacro device acceptance checklist

These are **not executed results**. No app has been compiled, installed or tested on a device by the coding agent. Perform them after your own build, on a device where automation is permitted. Start with a safe test surface, not a purchase/login/security screen.

## Setup and lifecycle

- Fresh install, Shizuku missing: scrollable setup dialog has Play and Open Shizuku options and no home screen.
- Installed but stopped Shizuku: Open Shizuku works; return after starting it and Retry works.
- Denied Shizuku permission: recording/playback remains unavailable, explanation is actionable.
- Overlay permission off: Android's overlay settings opens and denial does not crash or loop.
- Android 13+: notification grant/deny is handled; notification has no sound, vibration or heads-up.
- Battery optimization: the relevant settings flow opens; OEM restrictions remain clearly explained.
- Setup complete: launcher finishes, overlay remains across apps; there is only one dashboard on repeated launch.
- Dashboard stays until explicitly closed; no dashboard on boot, no sticky restart after termination.
- Cross stops/unbinds both the regular service and privileged engine; notification disappears.
- Notification Stop works while recording, playback, paused and idle.

## Scripts and dialogs

- New script requires a nonblank valid name, then explicit selection and Record.
- No selected script: Record or Play opens selection rather than creating/running an unnamed script.
- Record an existing script: overwrite confirmation is required; Cancel leaves it untouched.
- Rename and delete are available, use overlay-safe dialogs, and work after the launcher has finished.
- Duplicate names: choose another, replace or cancel; no unexpected data loss on cancellation.
- Names with spaces and Unicode work; path-like names cannot escape private storage.
- Open keyboard in name/count/timer dialogs; dismiss and confirm do not leave a focus-blocking overlay.
- Stop recording saves; reopening the app preserves script selection and scripts.
- Clearing app data removes scripts. No request for broad shared storage access.
- Corrupt/truncated/unsupported-version files are handled explicitly without a crash.

## Recording integrity

- Single tap, double tap, long press, curved drag, quick zigzag and multiple independent taps.
- Two-finger pinch/rotate, simultaneous held joystick + tap, finger add/remove ordering, repeated reuse of a slot.
- Pressure/contact variation where the device supports it; check documented limits rather than assuming raw equivalence.
- Leading wait before the first touch and trailing wait before Stop are retained.
- Waits longer than one minute are not shortened.
- Idle-only recording has its correct duration and is handled consistently.
- Pause/Resume between gestures excludes pause time.
- Pause or Stop during an ongoing gesture does not leave an invalid pointer sequence.
- Touch/drag floating controls while recording: no dashboard touches appear during replay.
- A game finger held while another finger touches controls is finalized safely and not replayed as a stuck finger.
- Disconnect Shizuku: stop promptly, save available events as partial and display an error.
- Unsupported protocol/calibration or `SYN_DROPPED`: error/partial save, no silent simplification.
- Long recording: IPC does not exceed Binder's transaction-size limit; limits/backpressure are reported.

## Playback integrity

- Replay on the same orientation/resolution/device and compare trajectories, pointer order and waits on the test surface.
- Changed orientation/resolution/device configuration: reject rather than silently scale/rotate incorrectly.
- Playback does not spawn a new shell process for every touch sample.
- ONCE stops after the full recorded duration including final wait.
- COUNT repeats the entire timeline exactly the selected number of passes.
- INFINITE runs until stopped and uses elapsed / infinity.
- TIMER stops at the chosen active-time budget, even halfway through a long wait/gesture; cancels any active fingers.
- Pause freezes the active timer and stops injection; Resume does not produce stuck fingers.
- Stop/cross/notification stop cancels all injected pointers and terminates the privileged work.
- Stop then immediately restart: callbacks from the old session cannot end or contaminate the new one.
- Shizuku death, user service death and injection rejection produce an error and return to a safe idle/stopped state.

## Floating appearance

- Vertical by default, opacity initially 100%; horizontal and slider values persist.
- Recording/playback show timer + Pause/Resume + Stop only, not the five idle controls.
- Playback finite timer displays elapsed / maximum correctly for count/timer modes.
- Drag positions persist and clamp inside the current display after rotation.
- Move dashboard outside the game's gesture path; protected screens may intentionally suppress overlays.
