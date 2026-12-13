package com.thepp.tinymacro.shizuku;

/** Session IDs prevent late callbacks from modifying a replacement operation. */
oneway interface IMacroCallback {
    void onOperationProgress(long sessionId, long elapsedNanos, long sampledAtNanos, long maxDurationNanos, int eventCount, boolean paused, String detail);
    void onPlaybackStopped(long sessionId, long elapsedNanos, String reason, boolean isError);
}
