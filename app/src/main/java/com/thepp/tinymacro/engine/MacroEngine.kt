package com.thepp.tinymacro.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.thepp.tinymacro.data.*
import com.thepp.tinymacro.shizuku.ShizukuController
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

/** Application-scoped backend only. The UI's runtime service owns foreground/overlay lifetime. */
class MacroEngine(context: Context) : ShizukuController.Listener {
    enum class State { IDLE, RECORDING, PLAYING }
    data class Snapshot(
        val state: State, val selected: ScriptInfo?, val scriptCount: Int, val eventCount: Int,
        val paused: Boolean, val elapsedMs: Long, val maxDurationMs: Long?,
        val loopMode: LoopMode, val loopCount: Int, val loopTimerMs: Long, val detail: String,
        val shizukuAvailable: Boolean, val shizukuPermission: Boolean, val shellReady: Boolean,
        val capturing: Boolean = false,
    )
    interface Listener {
        fun onEngineSnapshot(snapshot: Snapshot)
        fun onEngineMessage(message: String, isError: Boolean)
    }
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val store = ScriptStore(context.applicationContext.filesDir)
    private val preferences = context.applicationContext.getSharedPreferences("macro-backend-v2", Context.MODE_PRIVATE)
    private val controller = ShizukuController(this)
    private var catalog = store.list()
    private val startupWarnings = store.warnings()
    private var selected = catalog.firstOrNull { it.id == preferences.getString("selected", null) } ?: catalog.firstOrNull()
    private var state = State.IDLE
    private var paused = false
    private var stopping = false
    @Volatile private var destroyed = false
    private var releaseWhenIdle = false
    private val ids = AtomicLong(System.currentTimeMillis() * 1000)
    private var sessionId = 0L
    private var lastEndedSessionId = 0L
    private var recording: RecordingBuffer? = null
    private var finishing = false
    private var finishingCount = 0
    private var finishingDuration = 0L
    private var configuration: TouchConfiguration? = null
    private var recordingClock: MonotonicTimeline? = null
    private val pauseControls = ArrayList<Pair<Boolean, Long>>()
    private var stopAt: Long? = null
    private var stopReason = "Saved"
    private var activeStarted = false
    private var capturing = false
    private var elapsedBase = 0L
    private var elapsedAnchor = 0L
    private var lastElapsedMs = 0L
    private var playbackMaxDurationMs: Long? = null
    private var detail = startupWarnings.firstOrNull().orEmpty()
    private var loopMode = LoopMode.entries.firstOrNull { it.wireValue == preferences.getInt("loop-mode", 0) } ?: LoopMode.ONCE
    private var loopCount = preferences.getInt("loop-count", 1).takeIf { it in 1..MacroLimits.MAX_LOOP_COUNT } ?: 1
    private var loopTimerMs = preferences.getLong("loop-timer", 60_000).takeIf { it in 1..MacroLimits.MAX_TIMER_MS } ?: 60_000L

    private val tick = object : Runnable {
        override fun run() {
            synchronized(lock) {
                if (destroyed || state == State.IDLE) return
                publishLocked()
                main.postDelayed(this, 200)
            }
        }
    }
    init {
        // Sticky Shizuku listeners can fire synchronously. Register only after this object and
        // ALL controller callback fields are initialized, and marshal those callbacks to main.
        main.post { synchronized(lock) { if (!destroyed) controller.initialize() } }
    }

    fun addListener(listener: Listener) {
        listeners += listener
        main.post {
            if (!destroyed && listener in listeners) {
                runCatching { listener.onEngineSnapshot(snapshot()) }
                startupWarnings.forEach { warning -> runCatching { listener.onEngineMessage(warning, true) } }
            }
        }
    }
    fun removeListener(listener: Listener) { listeners -= listener }
    fun snapshot(): Snapshot = synchronized(lock) { snapshotLocked() }
    fun scripts(): List<ScriptInfo> = synchronized(lock) { catalog.toList() }
    fun selectScript(id: String) = synchronized(lock) {
        if (!requireIdleLocked()) return@synchronized
        try {
            val info = store.get(id) ?: throw IOException("Script no longer exists")
            selected = info; persistSelectionLocked(); publishLocked()
        } catch (error: Throwable) { messageLocked(error.message ?: "Could not select script", true); publishLocked() }
    }
    /** Naming/collision failures are thrown for the UI's explicit replace-name dialog. */
    fun createScript(name: String, replaceId: String? = null): ScriptInfo = synchronized(lock) {
        if (destroyed || state != State.IDLE) throw IOException("Stop the active session before creating/replacing a script")
        val info = store.create(name, replaceId)
        selected = info; refreshCatalogLocked(); persistSelectionLocked(); publishLocked(); info
    }
    fun renameScript(id: String, name: String, replaceId: String? = null): Boolean = synchronized(lock) {
        if (!requireIdleLocked()) return@synchronized false
        try {
            val renamed = store.rename(id, name, replaceId)
            if (selected?.id == id || selected?.id == replaceId) selected = renamed
            refreshCatalogLocked(); persistSelectionLocked(); publishLocked(); true
        } catch (error: Throwable) { messageLocked(error.message ?: "Could not rename script", true); publishLocked(); false }
    }
    fun deleteScript(id: String): Boolean = synchronized(lock) {
        if (!requireIdleLocked()) return@synchronized false
        try {
            if (!store.delete(id)) throw IOException("Script not found or could not be deleted")
            refreshCatalogLocked()
            if (selected?.id == id) selected = catalog.firstOrNull()
            persistSelectionLocked(); publishLocked(); true
        } catch (error: Throwable) { messageLocked(error.message ?: "Could not delete script", true); publishLocked(); false }
    }

    fun startRecording(): Boolean = synchronized(lock) {
        if (!requireIdleLocked() || !requireShellLocked()) return@synchronized false
        val target = selected ?: run { messageLocked("Create or select a script before recording", true); return@synchronized false }
        try {
            val journal = store.recording(target.id)
            beginLocked(State.RECORDING)
            capturing = true
            recording = journal; detail = "Preparing identified Type-B touchscreen capture"
            publishLocked()
            if (!controller.startCapture(sessionId)) {
                capturing = false
                recording?.close(); recording = null
                val ended = sessionId
                idleLocked("Could not start capture; shell busy or unavailable")
                messageLocked(detail, true, ended); publishLocked(); return@synchronized false
            }
            true
        } catch (error: Throwable) {
            capturing = false
            recording?.close(); recording = null
            val ended = sessionId
            idleLocked("Could not start recording: ${error.message}"); messageLocked(detail, true, ended); publishLocked(); false
        }
    }
    fun stopRecording(reason: String = "Saved") = synchronized(lock) {
        if (state != State.RECORDING || stopping) return@synchronized
        stopping = true; stopAt = System.nanoTime(); stopReason = reason
        detail = "Draining touchscreen reports and saving"
        controller.stopCapture(sessionId, stopAt!!)
        publishLocked()
        // Stay RECORDING until the final stream record/EOF: late buffered UP/MOVEs belong to
        // this session, not to the next recording. No new operation can start during draining.
    }
    fun play(): Boolean = synchronized(lock) {
        if (!requireIdleLocked() || !requireShellLocked()) return@synchronized false
        val info = selected ?: run { messageLocked("Select a script first", true); return@synchronized false }
        if (info.eventCount == 0) { messageLocked("The selected script has no recorded touch events", true); return@synchronized false }
        try {
            val file = store.file(info.id)
            beginLocked(State.PLAYING)
            detail = "Validating complete script and compatible touchscreen"
            publishLocked()
            if (!controller.play(sessionId, file, loopMode, loopCount, loopTimerMs)) {
                val ended = sessionId
                idleLocked("Could not start playback; shell busy or unavailable")
                messageLocked(detail, true, ended); publishLocked(); return@synchronized false
            }
            true
        } catch (error: Throwable) {
            val ended = sessionId
            idleLocked("Could not start playback: ${error.message}"); messageLocked(detail, true, ended); publishLocked(); false
        }
    }
    fun setPlaybackOptions(mode: LoopMode, count: Int, timerMs: Long) = synchronized(lock) {
        if (!requireIdleLocked()) return@synchronized
        if (count !in 1..MacroLimits.MAX_LOOP_COUNT || timerMs !in 1..MacroLimits.MAX_TIMER_MS) {
            messageLocked("Use count 1..${MacroLimits.MAX_LOOP_COUNT} and timer 1 ms..7 days; values are never clamped", true); publishLocked(); return@synchronized
        }
        loopMode = mode; loopCount = count; loopTimerMs = timerMs
        preferences.edit().putInt("loop-mode", mode.wireValue).putInt("loop-count", count).putLong("loop-timer", timerMs).apply()
        publishLocked()
    }
    fun togglePause() = synchronized(lock) {
        if (state == State.IDLE || stopping || destroyed) return@synchronized
        val now = System.nanoTime(); val next = !paused
        if (!controller.setPaused(sessionId, next, now)) {
            runtimeErrorLocked("Could not pause/resume the privileged session"); return@synchronized
        }
        if (state == State.RECORDING) {
            pauseControls += next to now
            recordingClock?.let { if (next) it.pause(maxOf(it.startNanos, now)) else it.resume(maxOf(it.startNanos, now)) }
            if (next) recording?.discardOpenGesture()
        } else {
            elapsedBase = elapsedNanosLocked(now); elapsedAnchor = now
        }
        paused = next
        detail = if (next) {
            if (state == State.RECORDING) "Recording paused; unfinished gestures excluded" else "Playback paused; injected pointers cancelled"
        } else if (state == State.RECORDING) "Recording resumed; wait for all fingers to lift" else "Playback resumed; interrupted gesture restarts from DOWN"
        publishLocked()
    }
    fun stopPlayback() = synchronized(lock) {
        if (state != State.PLAYING || stopping) return@synchronized
        val now = System.nanoTime()
        elapsedBase = elapsedNanosLocked(now); elapsedAnchor = now
        stopping = true; detail = "Stopping and cancelling injected pointers"; publishLocked()
        val id = sessionId
        if (!controller.stopPlayback(id)) { runtimeErrorLocked("Playback service disconnected; cancellation could not be confirmed"); return@synchronized }
        main.postDelayed({ synchronized(lock) {
            if (state == State.PLAYING && sessionId == id && stopping) {
                controller.releaseShell()
                idleLocked("Playback stop timed out; shell released, pointer cancellation unconfirmed")
                messageLocked(detail, true, id); publishLocked()
            }
        } }, 3_000)
    }
    fun stopActive() { when (snapshot().state) { State.RECORDING -> stopRecording(); State.PLAYING -> stopPlayback(); State.IDLE -> Unit } }
    fun requestShizukuPermission() = controller.requestPermission()
    fun prepareShell() = synchronized(lock) { if (!destroyed) { controller.initialize(); controller.prepareShell(); publishLocked() } }
    fun releaseShell() = synchronized(lock) {
        if (destroyed) return@synchronized
        if (state == State.IDLE) { controller.releaseShell(); publishLocked() }
        else { releaseWhenIdle = true; stopActive() }
    }
    fun updateOverlayBounds(left: Int, top: Int, right: Int, bottom: Int) { controller.updateOverlayBounds(left, top, right, bottom) }
    fun setTouchBlocking(blocked: Boolean) = controller.setTouchBlocking(blocked)
    fun controlTouchStarted(eventTimeMs: Long) = synchronized(lock) {
        if (state != State.RECORDING || finishing || eventTimeMs < 0) return@synchronized
        recording?.excludeControl(eventTimeMs)
        controller.controlTouchStarted(sessionId, eventTimeMs)
    }
    fun destroy() = synchronized(lock) {
        if (destroyed) return@synchronized
        if (state == State.RECORDING) {
            controller.stopCapture(sessionId, System.nanoTime())
            finishRecordingLocked(true, "TinyMacro closed; available partial script saved", elapsedNanosLocked())
        } else if (state == State.PLAYING) controller.stopPlayback(sessionId)
        destroyed = true; controller.destroy(); main.removeCallbacksAndMessages(null); listeners.clear()
    }

    override fun onCaptureRecord(sessionId: Long, record: CaptureStreamCodec.Record) = synchronized(lock) {
        if (destroyed || finishing || state != State.RECORDING || this.sessionId != sessionId) return@synchronized
        try {
            when (record) {
                is CaptureStreamCodec.Record.Started -> {
                    if (configuration != null) throw IOException("Duplicate capture start record")
                    configuration = record.configuration
                    recordingClock = MonotonicTimeline(record.startNanos).also { clock ->
                        pauseControls.forEach { (pause, at) -> if (pause) clock.pause(maxOf(clock.startNanos, at)) else clock.resume(maxOf(clock.startNanos, at)) }
                    }
                    activeStarted = true; capturing = false
                    detail = if (paused) "Recording paused" else "Capturing all Type-B touch samples"
                    publishLocked()
                }
                is CaptureStreamCodec.Record.Frame -> {
                    if (configuration == null) throw IOException("Touch frame arrived before capture metadata")
                    if (stopAt?.let { record.frame.captureTimeNanos > it } != true) recording?.append(record.frame)
                }
                is CaptureStreamCodec.Record.Discard -> recording?.discard(record.downTimeNanos)
                is CaptureStreamCodec.Record.Finished -> finishRecordingLocked(record.partial, if (record.partial) record.reason else stopReason, record.durationNanos)
            }
        } catch (error: Throwable) { runtimeErrorLocked("Recording error: ${error.message ?: error.javaClass.simpleName}") }
    }
    override fun onCaptureClosed(sessionId: Long, reason: String) = synchronized(lock) {
        if (state == State.RECORDING && this.sessionId == sessionId && !destroyed) finishRecordingLocked(true, reason, elapsedNanosLocked())
    }
    override fun onOperationProgress(sessionId: Long, elapsedNanos: Long, sampledAtNanos: Long, maxDurationNanos: Long, eventCount: Int, paused: Boolean, detail: String) = synchronized(lock) {
        if (destroyed || state == State.IDLE || this.sessionId != sessionId || stopping) return@synchronized
        if (state == State.PLAYING) {
            val now = System.nanoTime()
            val reported = elapsedNanos + if (!this.paused && !paused) maxOf(0, now - sampledAtNanos) else 0L
            elapsedBase = if (activeStarted) maxOf(elapsedNanosLocked(now), reported) else reported
            elapsedAnchor = now; activeStarted = true
            playbackMaxDurationMs = maxDurationNanos.takeIf { it >= 0 }?.div(1_000_000)
        }
        if (!this.paused && detail.isNotBlank()) this.detail = detail
        publishLocked()
    }
    override fun onPlaybackStopped(sessionId: Long, elapsedNanos: Long, reason: String, isError: Boolean) = synchronized(lock) {
        if (destroyed || state != State.PLAYING || this.sessionId != sessionId) return@synchronized
        val ended = this.sessionId
        lastElapsedMs = elapsedNanos / 1_000_000
        idleLocked(reason); messageLocked(reason, isError, ended); publishLocked()
    }
    override fun onShizukuChanged(available: Boolean, permission: Boolean, shellReady: Boolean, detail: String) = synchronized(lock) {
        if (destroyed) return@synchronized
        if (state == State.IDLE && detail.isNotBlank()) this.detail = detail
        publishLocked()
    }
    override fun onShizukuDied(sessionId: Long, reason: String) = synchronized(lock) {
        if (destroyed || state != State.IDLE && this.sessionId != sessionId) return@synchronized
        if (state == State.RECORDING) {
            // Controller drains the finite pipe before EOF/fallback saves. Do not throw away
            // reports already sent by the dying process or let another recording replace them.
            stopping = true; stopAt = stopAt ?: System.nanoTime(); detail = "$reason; saving buffered partial recording"
            messageLocked(detail, true); publishLocked()
        } else if (state == State.PLAYING) {
            val ended = this.sessionId
            lastElapsedMs = elapsedNanosLocked() / 1_000_000
            idleLocked("$reason; playback halted, pointer cancellation not guaranteed after process death")
            messageLocked(detail, true, ended); publishLocked()
        } else publishLocked()
    }
    override fun onControllerMessage(sessionId: Long, message: String, isError: Boolean) = synchronized(lock) {
        if (destroyed || sessionId != 0L && this.sessionId != sessionId) return@synchronized
        if (sessionId != 0L && isError && state != State.IDLE) runtimeErrorLocked(message)
        else { messageLocked(message, isError); publishLocked() }
    }

    private fun beginLocked(next: State) {
        state = next; sessionId = ids.incrementAndGet(); paused = false; stopping = false; activeStarted = false; capturing = false
        finishing = false; finishingCount = 0; finishingDuration = 0L
        configuration = null; recordingClock = null; pauseControls.clear(); stopAt = null; stopReason = "Saved"
        elapsedBase = 0; elapsedAnchor = System.nanoTime(); lastElapsedMs = 0
        playbackMaxDurationMs = when (loopMode) {
            LoopMode.ONCE -> selected?.durationNanos?.div(1_000_000)
            LoopMode.COUNT -> selected?.durationNanos?.div(1_000_000)?.times(loopCount)
            LoopMode.INFINITE -> null
            LoopMode.TIMER -> loopTimerMs
        }
        main.removeCallbacks(tick); main.post(tick)
    }
    private fun finishRecordingLocked(partial: Boolean, reason: String, duration: Long) {
        if (state != State.RECORDING || finishing) return
        val id = sessionId
        val journal = recording
        val config = configuration
        val target = selected
        // A dying service might not have delivered its pause/discard marker yet. Even a delayed
        // pre-pause DOWN must not survive as a gesture spanning the omitted pause interval.
        recordingClock?.let { journal?.discardOpenGestureCrossingPause(it, stopAt ?: System.nanoTime()) }
        finishing = true; stopping = true
        finishingCount = journal?.eventCount ?: 0
        finishingDuration = minOf(MacroLimits.MAX_DURATION_NANOS, maxOf(duration, journal?.lastTimeNanos ?: 0L))
        val end = finishingDuration
        detail = "$reason; atomically saving available recording"
        publishLocked()
        // A 256 MiB script must not hold the UI/state lock during its final copy. Snapshot/list
        // reads remain cheap and the RECORDING state prevents replacement until save commits.
        val saver = Thread({
            var saved: ScriptInfo? = null
            var failure: Throwable? = null
            var updatedCatalog: List<ScriptInfo>? = null
            try {
                if (journal != null && config != null) {
                    saved = store.saveRecording(target ?: throw IOException("Recording target is missing"), config, journal, end, partial)
                    updatedCatalog = store.list()
                }
            } catch (error: Throwable) { failure = error }
            finally {
                runCatching { if (failure == null) journal?.close() else journal?.discardFailedCapture() }
            }
            synchronized(lock) {
                if (state != State.RECORDING || sessionId != id || !finishing) return@synchronized
                recording = null; configuration = null; recordingClock = null; pauseControls.clear()
                finishing = false
                if (failure != null) {
                    idleLocked("Could not save recording: ${failure?.message}; capture journal discarded and previous script preserved")
                    messageLocked(detail, true, id)
                } else {
                    saved?.let { selected = it; catalog = updatedCatalog ?: catalog; lastElapsedMs = it.durationNanos / 1_000_000 }
                    idleLocked(reason); persistSelectionLocked()
                    val info = saved
                    val text = if (info != null) "$reason • ${info.eventCount} events${if (info.partial) " (partial)" else ""}" else "Recording did not start; previous script preserved. $reason"
                    messageLocked(text, partial || info?.partial == true, id)
                }
                publishLocked()
            }
        }, "tinymacro-atomic-save")
        try { saver.start() } catch (error: Throwable) {
            runCatching { journal?.discardFailedCapture() }
            finishing = false; recording = null; configuration = null; recordingClock = null; pauseControls.clear()
            idleLocked("Could not start recording saver: ${error.message}; capture journal discarded and previous script preserved")
            messageLocked(detail, true, id); publishLocked()
        }
    }
    private fun runtimeErrorLocked(reason: String) {
        when (state) {
            State.RECORDING -> { controller.stopCapture(sessionId, System.nanoTime()); finishRecordingLocked(true, reason, elapsedNanosLocked()) }
            State.PLAYING -> {
                val ended = sessionId
                controller.stopPlayback(sessionId); controller.releaseShell(); lastElapsedMs = elapsedNanosLocked() / 1_000_000
                idleLocked(reason); messageLocked(reason, true, ended); publishLocked()
            }
            State.IDLE -> { messageLocked(reason, true); publishLocked() }
        }
    }
    private fun idleLocked(reason: String) {
        if (sessionId != 0L) lastEndedSessionId = sessionId
        state = State.IDLE; sessionId = 0; paused = false; stopping = false; activeStarted = false; capturing = false; detail = reason
        main.removeCallbacks(tick)
        if (releaseWhenIdle) { releaseWhenIdle = false; controller.releaseShell() }
    }
    private fun elapsedNanosLocked(now: Long = System.nanoTime()): Long = when {
        state == State.RECORDING && finishing -> finishingDuration
        state == State.RECORDING -> recordingClock?.elapsed(stopAt ?: now) ?: 0L
        state == State.PLAYING && activeStarted -> elapsedBase + if (paused || stopping) 0 else maxOf(0, now - elapsedAnchor)
        else -> 0L
    }
    private fun snapshotLocked(): Snapshot {
        val maxMs = when (state) {
            State.RECORDING -> MacroLimits.MAX_DURATION_NANOS / 1_000_000
            State.PLAYING -> playbackMaxDurationMs
            State.IDLE -> null
        }
        val count = if (state == State.RECORDING) { if (finishing) finishingCount else recording?.eventCount ?: 0 } else selected?.eventCount ?: 0
        return Snapshot(state, selected, catalog.size, count,
            paused, if (state == State.IDLE) lastElapsedMs else elapsedNanosLocked() / 1_000_000, maxMs,
            loopMode, loopCount, loopTimerMs, detail, controller.available, controller.permission, controller.shellReady,
            capturing)
    }
    private fun refreshCatalogLocked() { catalog = store.list() }
    private fun persistSelectionLocked() { check(state == State.IDLE); preferences.edit().putString("selected", selected?.id).apply() }
    private fun requireIdleLocked(): Boolean {
        if (destroyed || state != State.IDLE) { messageLocked("Stop the active session first", true); return false }
        return true
    }
    private fun requireShellLocked(): Boolean {
        if (!controller.available || !controller.permission) { messageLocked("Start Shizuku and grant TinyMacro permission first", true); return false }
        if (!controller.shellReady) { messageLocked("Prepare the privileged shell and wait until it is ready", true); return false }
        return true
    }
    private fun messageLocked(message: String, isError: Boolean, originSessionId: Long = sessionId) {
        detail = message
        main.post {
            val deliver = synchronized(lock) {
                if (destroyed) false
                else originSessionId == 0L || sessionId == originSessionId ||
                    (sessionId == 0L && lastEndedSessionId == originSessionId)
            }
            if (deliver) listeners.forEach { listener -> runCatching { listener.onEngineMessage(message, isError) } }
        }
    }
    private fun publishLocked() {
        main.post {
            if (!destroyed) {
                // A queued update from a drained/dead session must not tell the UI to tear down
                // its foreground service after a new operation has already started.
                val value = snapshot()
                listeners.forEach { listener -> runCatching { listener.onEngineSnapshot(value) } }
            }
        }
    }
}
