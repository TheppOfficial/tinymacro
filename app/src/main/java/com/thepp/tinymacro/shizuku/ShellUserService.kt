package com.thepp.tinymacro.shizuku

import android.content.Context
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.thepp.tinymacro.data.*
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.TreeSet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

/** Shell/root-identity UserService: one persistent evdev reader OR one direct framework injector. */
class ShellUserService() : IShellService.Stub() {
    @Suppress("UNUSED_PARAMETER") constructor(context: Context) : this()
    private data class Bounds(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0) {
        fun contains(pointer: TouchPointer) = right > left && bottom > top && pointer.axis(0) >= left && pointer.axis(0) < right && pointer.axis(1) >= top && pointer.axis(1) < bottom
    }
    private open class Operation(val id: Long, val callback: IMacroCallback) {
        val gate = Object()
        @Volatile var stopped = false
        @Volatile var clock: MonotonicTimeline? = null
        var pendingPause = false
        var failure: String? = null
        var thread: Thread? = null
        var death: IBinder.DeathRecipient? = null
    }
    private class Capture(id: Long, callback: IMacroCallback, val output: ParcelFileDescriptor) : Operation(id, callback) {
        @Volatile var process: Process? = null
        @Volatile var stopAt: Long? = null
        var drainUntil = Long.MAX_VALUE
        var parser: TypeBTouchParser? = null
        val forbidden = HashSet<Long>()
        val discarded = HashSet<Long>()
        val controls = TreeSet<Long>()
        val pendingDiscards = HashSet<Long>()
    }
    private class Playback(id: Long, callback: IMacroCallback, val script: ParcelFileDescriptor,
                           val budget: PlaybackBudget) : Operation(id, callback) {
        var injector: DirectTouchInjector? = null
        var rewind = false
    }
    private val operationLock = Any()
    @Volatile private var operation: Operation? = null
    @Volatile private var bounds = Bounds()
    @Volatile private var touchBlocking = false

    override fun startCapture(sessionId: Long, output: ParcelFileDescriptor?, callback: IMacroCallback?, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        if (output == null || callback == null || sessionId <= 0) { output?.close(); return false }
        bounds = Bounds(left, top, right, bottom)
        val session = Capture(sessionId, callback, output)
        return launch(session, "tinymacro-type-b") { captureLoop(session) }.also { if (!it) output.close() }
    }
    override fun play(sessionId: Long, script: ParcelFileDescriptor?, loopMode: Int, loopCount: Int, timerMs: Long, callback: IMacroCallback?): Boolean {
        if (script == null || callback == null || sessionId <= 0) { script?.close(); return false }
        val budget = try {
            if (timerMs !in 1..MacroLimits.MAX_TIMER_MS) throw IOException("Timer must be 1 ms..7 days")
            PlaybackBudget(LoopMode.entries.firstOrNull { it.wireValue == loopMode } ?: throw IOException("Unknown loop mode"), loopCount, timerMs * 1_000_000)
        } catch (error: Exception) { script.close(); throw IllegalArgumentException(error.message, error) }
        val session = Playback(sessionId, callback, script, budget)
        return launch(session, "tinymacro-direct-input") { playbackLoop(session) }.also { if (!it) script.close() }
    }
    override fun stopCapture(sessionId: Long, stopTimeNanos: Long) {
        val session = operation as? Capture ?: return
        if (session.id != sessionId) return
        synchronized(session.gate) {
            if (session.stopAt == null) {
                session.stopAt = minOf(System.nanoTime(), maxOf(0, stopTimeNanos))
                session.drainUntil = System.nanoTime() + DRAIN_NANOS
            }
            session.gate.notifyAll()
        }
    }
    override fun stopPlayback(sessionId: Long) {
        val session = operation as? Playback ?: return
        if (session.id != sessionId) return
        synchronized(session.gate) { session.stopped = true; session.gate.notifyAll() }
    }
    override fun setPaused(sessionId: Long, paused: Boolean, atNanos: Long) {
        val session = operation ?: return
        if (session.id != sessionId) return
        synchronized(session.gate) {
            session.pendingPause = paused
            val clock = session.clock
            if (clock != null) {
                // Commands use the app's same uptime clock, but never predate delayed discovery.
                val at = maxOf(clock.startNanos, minOf(atNanos, System.nanoTime()))
                if (paused) clock.pause(at) else clock.resume(at)
            }
            if (paused && session is Capture) session.parser?.activeDownTimeNanos?.let {
                session.forbidden += it; session.pendingDiscards += it
            }
            if (paused && session is Playback && session.injector?.hasPointers == true) {
                session.rewind = true
                try { session.injector?.cancel() } catch (error: Throwable) { session.failure = error.message ?: "Injected pointer cancellation failed"; session.stopped = true }
            }
            session.gate.notifyAll()
        }
    }
    override fun updateOverlayBounds(left: Int, top: Int, right: Int, bottom: Int) { bounds = Bounds(left, top, right, bottom) }
    override fun setTouchBlocking(enabled: Boolean) { touchBlocking = enabled }
    override fun controlTouchStarted(sessionId: Long, eventTimeMs: Long) {
        val session = operation as? Capture ?: return
        if (session.id != sessionId || eventTimeMs < 0) return
        synchronized(session.gate) {
            session.controls += eventTimeMs
            session.parser?.activeDownTimeNanos?.let { down ->
                if (eventTimeMs >= down / 1_000_000) { session.forbidden += down; session.pendingDiscards += down }
            }
        }
    }
    override fun capabilities(): String = "Type-B direct touchscreen, any display rotation, verified default calibration; PFD streams; persistent MotionEvent injection; not hardware/game-exact"
    override fun destroy() {
        val session = operation
        if (session != null) {
            synchronized(session.gate) { session.stopped = true; session.gate.notifyAll() }
            (session as? Capture)?.process?.destroy()
            // Give the worker its finally block so injected pointers are cancelled before exit.
            session.thread?.join(1_000)
            runCatching { (session as? Playback)?.injector?.cancel() }
        }
        System.exit(0)
    }

    private fun launch(session: Operation, name: String, body: () -> Unit): Boolean = synchronized(operationLock) {
        if (operation != null) return@synchronized false
        operation = session
        val death = IBinder.DeathRecipient {
            synchronized(session.gate) { session.failure = "TinyMacro callback disconnected"; session.stopped = true; session.gate.notifyAll() }
            (session as? Capture)?.process?.destroy()
        }
        session.death = death
        try {
            session.callback.asBinder().linkToDeath(death, 0)
            session.thread = Thread({
                try { body() } finally {
                    runCatching { session.callback.asBinder().unlinkToDeath(death, 0) }
                    synchronized(operationLock) { if (operation === session) operation = null }
                }
            }, name).also { it.start() }
            true
        } catch (error: Throwable) { operation = null; false }
    }

    private fun captureLoop(session: Capture) {
        val output = ParcelFileDescriptor.AutoCloseOutputStream(session.output)
        var partial = false; var reason = "Saved"; var frameCount = 0
        var duration = 0L
        var reader: Thread? = null
        val queue = LinkedBlockingQueue<String>(4_096)
        val readFailure = AtomicReference<Throwable?>()
        val readerDone = AtomicBoolean(false)
        try {
            CaptureStreamCodec.begin(output)
            val input = HiddenInputAccess()
            val probed = TouchscreenProbe.discover(input, recording = true)
            if (session.stopped) throw IOException(session.failure ?: "Capture cancelled before startup")
            val clock = MonotonicTimeline(System.nanoTime())
            val parser = TypeBTouchParser(probed.configuration, probed.initialSlot)
            synchronized(session.gate) {
                session.clock = clock; session.parser = parser
                if (session.pendingPause) clock.pause(clock.startNanos)
            }
            CaptureStreamCodec.write(output, CaptureStreamCodec.Record.Started(clock.startNanos, probed.configuration))
            val process = ProcessBuilder("/system/bin/getevent", "-t", probed.configuration.node).redirectErrorStream(true).start()
            session.process = process
            reader = Thread({
                try {
                    process.inputStream.bufferedReader().use { lines ->
                        while (true) {
                            val line = lines.readLine() ?: break
                            if (!queue.offer(line)) throw IOException("getevent capture backlog exceeded 4,096 lines; no samples silently dropped")
                        }
                    }
                } catch (error: Throwable) { if (!session.stopped && session.stopAt == null) readFailure.compareAndSet(null, error) }
                finally { readerDone.set(true) }
            }, "tinymacro-getevent-reader").also { it.start() }
            var lastProgress = 0L; var lastCheck = 0L
            while (true) {
                val now = System.nanoTime()
                synchronized(session.gate) {
                    duration = clock.elapsed(session.stopAt ?: now)
                    if (duration >= MacroLimits.MAX_DURATION_NANOS && session.failure != "24-hour recording limit reached; partial script saved") {
                        session.stopAt = (session.stopAt ?: now) - (duration - MacroLimits.MAX_DURATION_NANOS)
                        session.drainUntil = now + DRAIN_NANOS
                        session.failure = "24-hour recording limit reached; partial script saved"
                    }
                }
                if (session.stopped) throw IOException(session.failure ?: "Capture cancelled")
                val discards = synchronized(session.gate) {
                    session.pendingDiscards.map { CaptureStreamCodec.Record.Discard(clock.elapsed(it)) }.also { session.pendingDiscards.clear() }
                }
                discards.forEach { CaptureStreamCodec.write(output, it) }
                val line = queue.poll(10, TimeUnit.MILLISECONDS)
                if (line != null) {
                    val records = synchronized(session.gate) {
                        val frames = parser.consume(line)
                        val records = ArrayList<CaptureStreamCodec.Record>()
                        frames.forEach { frame ->
                            if (frame.downTimeNanos < clock.startNanos) session.forbidden += frame.downTimeNanos
                            if (frame.captureTimeNanos < clock.startNanos) return@forEach
                            if (frame.captureTimeNanos > System.nanoTime() + 1_000_000_000) throw IOException("getevent is not using CLOCK_MONOTONIC")
                            if (session.stopAt?.let { frame.captureTimeNanos > it } == true) return@forEach
                            val masked = TouchActions.masked(frame.action)
                            val newlyDown = when (masked) { TouchActions.DOWN -> frame.pointers; TouchActions.POINTER_DOWN -> listOf(frame.pointers[TouchActions.index(frame.action)]); else -> emptyList() }
                            val control = session.controls.ceiling(frame.downTimeNanos / 1_000_000)?.let { it <= frame.captureTimeNanos / 1_000_000 } == true
                            if (clock.pausedAt(frame.captureTimeNanos) || clock.crossesPause(frame.downTimeNanos, frame.captureTimeNanos) || newlyDown.any { bounds.contains(it) } || control) session.forbidden += frame.downTimeNanos
                            if (frame.downTimeNanos in session.forbidden) {
                                if (session.discarded.add(frame.downTimeNanos)) records += CaptureStreamCodec.Record.Discard(clock.elapsed(frame.downTimeNanos))
                            } else {
                                val relative = clock.elapsed(frame.captureTimeNanos)
                                if (relative >= MacroLimits.MAX_DURATION_NANOS) return@forEach
                                if (frameCount >= MacroLimits.MAX_EVENTS - 1) throw IOException("500,000-event recording limit reached; partial script saved")
                                records += CaptureStreamCodec.Record.Frame(frame.copy(timeNanos = relative, downTimeNanos = clock.elapsed(frame.downTimeNanos)))
                                frameCount++
                            }
                            if (masked in listOf(TouchActions.UP, TouchActions.CANCEL)) {
                                session.controls.headSet(frame.captureTimeNanos / 1_000_000, true).clear()
                            }
                        }
                        records
                    }
                    records.forEach { CaptureStreamCodec.write(output, it) }
                }
                readFailure.get()?.let { throw IOException("getevent reader failed: ${it.message}", it) }
                if (now - lastCheck >= 250_000_000) { TouchscreenProbe.checkLive(input, probed); lastCheck = now }
                if (now - lastProgress >= 250_000_000) {
                    session.callback.onOperationProgress(session.id, clock.elapsed(session.stopAt ?: now), now, MacroLimits.MAX_DURATION_NANOS, frameCount, clock.paused, if (clock.paused) "Recording paused; interrupted gesture excluded" else "Capturing Type-B multitouch")
                    lastProgress = now
                }
                if (session.stopAt != null && now >= session.drainUntil && queue.isEmpty()) break
                if (readerDone.get() && queue.isEmpty()) {
                    if (session.stopAt == null) throw IOException("getevent exited unexpectedly; partial script saved")
                    break
                }
            }
            duration = minOf(MacroLimits.MAX_DURATION_NANOS, clock.elapsed(session.stopAt ?: System.nanoTime()))
            if (session.failure != null) { reason = session.failure!!; partial = true }
        } catch (error: Throwable) {
            partial = true; reason = session.failure ?: error.message ?: error.javaClass.simpleName
            duration = minOf(MacroLimits.MAX_DURATION_NANOS, session.clock?.elapsed(session.stopAt ?: System.nanoTime()) ?: 0L)
        } finally {
            session.process?.destroy(); session.process = null
            runCatching { reader?.join(300) }
            runCatching { CaptureStreamCodec.write(output, CaptureStreamCodec.Record.Finished(duration, partial, reason)) }
            runCatching { output.close() }
        }
    }

    private fun playbackLoop(session: Playback) {
        var reason = "Completed"; var error = false
        val stream = ParcelFileDescriptor.AutoCloseInputStream(session.script)
        try {
            if (stream.channel.size() > MacroLimits.MAX_FILE_BYTES) throw IOException("Script exceeds 256 MiB")
            val header = MacroBinaryCodec.readHeader("playback", BufferedInputStream(stream))
            if (header.info.eventCount == 0 || header.info.durationNanos <= 0) throw IOException("The selected script has no complete recorded touch timeline")
            val config = header.configuration ?: throw IOException("Script has no touchscreen metadata")
            // Validate the entire file before sending a DOWN. Corruption late in a long file is
            // an error, not a surprise partially injected gesture.
            stream.channel.position(0)
            val validation = BufferedInputStream(stream)
            MacroBinaryCodec.readHeader("playback", validation)
            val sequence = PointerSequence()
            repeat(header.info.eventCount) {
                if (session.stopped) throw IOException("Playback stopped")
                val frame = MacroBinaryCodec.readFrame(validation)
                if (frame.timeNanos > header.info.durationNanos) throw IOException("Frame exceeds recorded duration")
                sequence.accept(frame)
            }
            sequence.requireFinished()
            if (validation.read() != -1) throw IOException("Trailing script data")
            val input = HiddenInputAccess()
            val probed = TouchscreenProbe.discover(input, recording = false)
            config.requireCompatible(probed.configuration)
            val grab = if (probed.configuration.node.isNotBlank()) TouchGrab(probed.configuration.node) else null
            val injector = DirectTouchInjector(input, config, probed.configuration.deviceId, grab) { touchBlocking }
            val clock = MonotonicTimeline(System.nanoTime())
            synchronized(session.gate) { session.clock = clock; session.injector = injector; if (session.pendingPause) clock.pause(clock.startNanos) }
            var completed = 0L
            var nextPassStart = 0L
            var nextCheck = 0L
            while (!session.stopped && session.budget.permitsPass(completed, clock.elapsed(System.nanoTime()))) {
                stream.channel.position(0)
                var cursor = CountingInput(BufferedInputStream(stream))
                MacroBinaryCodec.readHeader("playback", cursor)
                var passStart = nextPassStart
                var index = 0; var gestureOffset = cursor.count; var gestureIndex = 0; var gestureDown = 0L
                val passNow = System.nanoTime()
                session.callback.onOperationProgress(session.id, clock.elapsed(passNow), passNow,
                    plannedEnd(session.budget, passStart, header.info.durationNanos, completed), header.info.eventCount, clock.paused, "Pass ${completed + 1} • ${session.budget.mode.label}")
                while (index < header.info.eventCount && !session.stopped) {
                    val offset = cursor.count
                    val frame = MacroBinaryCodec.readFrame(cursor)
                    if (TouchActions.masked(frame.action) == TouchActions.DOWN) { gestureOffset = offset; gestureIndex = index; gestureDown = frame.downTimeNanos }
                    var restart = false
                    while (true) {
                        val now = System.nanoTime()
                        if (now >= nextCheck) { TouchscreenProbe.checkLive(input, probed); nextCheck = now + 250_000_000 }
                        val outcome = synchronized(session.gate) {
                            val elapsed = clock.elapsed(now)
                            if (session.stopped || !session.budget.permitsEvent(elapsed)) 0
                            else if (clock.paused) { session.gate.wait(50); 1 }
                            else if (session.rewind) { session.rewind = false; 2 }
                            else {
                                val target = passStart + frame.timeNanos
                                val wait = session.budget.nextWaitNanos(target, elapsed)
                                if (wait > 0) { timedWait(session.gate, minOf(wait, 50_000_000)); 1 }
                                else {
                                    // Re-check geometry/calibration for EVERY injected report as well
                                    // as idle waits; never scale a frame after a rotation change.
                                    TouchscreenProbe.checkLive(input, probed)
                                    val actual = System.nanoTime(); val current = clock.elapsed(actual)
                                    if (!session.budget.permitsEvent(current)) 0 else {
                                        if (current - target > 100_000_000) throw IOException("Playback fell more than 100 ms behind its recorded timeline; stopped instead of dropping/compressing samples")
                                        val eventNanos = actual - maxOf(0, current - target)
                                        injector.inject(frame, eventNanos, eventNanos - (frame.timeNanos - frame.downTimeNanos))
                                        3
                                    }
                                }
                            }
                        }
                        when (outcome) {
                            0 -> {
                                if (session.failure == null && session.budget.mode == LoopMode.TIMER && !session.budget.permitsEvent(clock.elapsed(System.nanoTime()))) reason = "Timer completed"
                                session.stopped = true; break
                            }
                            2 -> { restart = true; break }
                            3 -> break
                        }
                    }
                    if (restart) {
                        // Cancellation is required while paused. Replaying the WHOLE interrupted
                        // gesture is the only supported resume policy; never inject orphan MOVEs.
                        stream.channel.position(gestureOffset)
                        cursor = CountingInput(BufferedInputStream(stream), gestureOffset)
                        index = gestureIndex; passStart = clock.elapsed(System.nanoTime()) - gestureDown
                        val resumedAt = System.nanoTime()
                        session.callback.onOperationProgress(session.id, clock.elapsed(resumedAt), resumedAt,
                            plannedEnd(session.budget, passStart, header.info.durationNanos, completed), header.info.eventCount, false, "Resumed; interrupted gesture restarted from its DOWN")
                        continue
                    }
                    index++
                }
                // Include trailing idle even for a one-pass script. TIMER cuts this wait exactly
                // at its active-time limit, rather than waiting for the end of the pass.
                while (!session.stopped) {
                    val now = System.nanoTime()
                    if (now >= nextCheck) { TouchscreenProbe.checkLive(input, probed); nextCheck = now + 250_000_000 }
                    val done = synchronized(session.gate) {
                        val elapsed = clock.elapsed(now)
                        if (!session.budget.permitsEvent(elapsed)) { session.stopped = true; reason = "Timer completed"; true }
                        else if (clock.paused) { session.gate.wait(50); false }
                        else {
                            val wait = session.budget.nextWaitNanos(passStart + header.info.durationNanos, elapsed)
                            if (wait == 0L) true else { timedWait(session.gate, minOf(wait, 50_000_000)); false }
                        }
                    }
                    if (done) break
                }
                nextPassStart = passStart + header.info.durationNanos
                completed++
            }
            if (session.failure != null) throw IOException(session.failure)
            if (session.budget.mode == LoopMode.TIMER && !session.budget.permitsEvent(clock.elapsed(System.nanoTime()))) reason = "Timer completed"
            if (session.stopped && reason == "Completed") reason = "Stopped"
        } catch (failure: Throwable) {
            reason = session.failure ?: failure.message ?: failure.javaClass.simpleName
            error = !(session.stopped && session.failure == null)
            if (!error) reason = "Stopped"
        } finally {
            try { synchronized(session.gate) { session.injector?.cancel() } }
            catch (failure: Throwable) { reason = "Could not cancel injected pointers: ${failure.message}"; error = true }
            finally { runCatching { session.injector?.close() } }
            runCatching { stream.close() }
            val elapsed = session.clock?.elapsed(System.nanoTime()) ?: 0L
            val finalElapsed = if (reason == "Timer completed") minOf(elapsed, session.budget.timerNanos) else elapsed
            runCatching { session.callback.onPlaybackStopped(session.id, finalElapsed, reason, error) }
        }
    }

    private class CountingInput(input: InputStream, initial: Long = 0) : FilterInputStream(input) {
        var count = initial; private set
        override fun read(): Int = `in`.read().also { if (it >= 0) count++ }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = `in`.read(bytes, offset, length).also { if (it > 0) count += it }
        override fun skip(amount: Long): Long = `in`.skip(amount).also { count += it }
    }
    companion object {
        private const val DRAIN_NANOS = 150_000_000L
        private fun plannedEnd(budget: PlaybackBudget, passStart: Long, duration: Long, completed: Long): Long = when (budget.mode) {
            LoopMode.ONCE -> passStart + duration
            LoopMode.COUNT -> passStart + duration * (budget.count - completed)
            LoopMode.INFINITE -> -1L
            LoopMode.TIMER -> budget.timerNanos
        }
        private fun timedWait(gate: Object, nanos: Long) { gate.wait(nanos / 1_000_000, (nanos % 1_000_000).toInt()) }
    }
}
