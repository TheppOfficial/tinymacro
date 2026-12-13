package com.thepp.tinymacro.shizuku;

import android.os.ParcelFileDescriptor;
import com.thepp.tinymacro.shizuku.IMacroCallback;

/** Small control messages only. Capture and complete scripts travel through file descriptors. */
interface IShellService {
    boolean startCapture(long sessionId, in ParcelFileDescriptor output, IMacroCallback callback,
                         int left, int top, int right, int bottom) = 0;
    void stopCapture(long sessionId, long stopTimeNanos) = 1;
    boolean play(long sessionId, in ParcelFileDescriptor script, int loopMode, int loopCount,
                 long timerMs, IMacroCallback callback) = 2;
    void stopPlayback(long sessionId) = 3;
    void setPaused(long sessionId, boolean paused, long atNanos) = 4;
    void updateOverlayBounds(int left, int top, int right, int bottom) = 5;
    void controlTouchStarted(long sessionId, long eventTimeMs) = 6;
    String capabilities() = 7;
    // Ignore physical fingers while a playback gesture is being injected. Injected events bypass
    // the input devices, so blocking at the device level cannot swallow the macro's own touches.
    void setTouchBlocking(boolean enabled) = 8;

    // Reserved Shizuku user-service destroy transaction, do not renumber.
    void destroy() = 16777114;
}
