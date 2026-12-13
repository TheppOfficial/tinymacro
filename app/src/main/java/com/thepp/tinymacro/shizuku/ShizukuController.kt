package com.thepp.tinymacro.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.thepp.tinymacro.BuildConfig
import com.thepp.tinymacro.data.CaptureStreamCodec
import com.thepp.tinymacro.data.LoopMode
import rikka.shizuku.Shizuku
import java.io.EOFException
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit binding lifetime; constructor has NO sticky-listener/half-initialized callbacks. */
class ShizukuController(private val listener: Listener) {
    interface Listener {
        fun onShizukuChanged(available: Boolean, permission: Boolean, shellReady: Boolean, detail: String)
        // Stream callbacks deliberately stay on their reader thread. The engine writes its disk
        // journal there; UI notifications from the engine are always dispatched to main.
        fun onCaptureRecord(sessionId: Long, record: CaptureStreamCodec.Record)
        fun onCaptureClosed(sessionId: Long, reason: String)
        fun onOperationProgress(sessionId: Long, elapsedNanos: Long, sampledAtNanos: Long, maxDurationNanos: Long, eventCount: Int, paused: Boolean, detail: String)
        fun onPlaybackStopped(sessionId: Long, elapsedNanos: Long, reason: String, isError: Boolean)
        fun onShizukuDied(sessionId: Long, reason: String)
        fun onControllerMessage(sessionId: Long, message: String, isError: Boolean)
    }
    private data class Binding(val generation: Long, val args: Shizuku.UserServiceArgs,
                               val connection: ServiceConnection, var binder: IBinder? = null,
                               var death: IBinder.DeathRecipient? = null)
    private class CaptureReader(val id: Long, val fd: ParcelFileDescriptor) {
        val terminal = AtomicBoolean(false)
        @Volatile var deathReason: String? = null
    }
    private val main = Handler(Looper.getMainLooper())
    private val instanceTag = UUID.randomUUID().toString().take(8)
    private var generation = 0L
    private var binding: Binding? = null
    private val pendingUnbinds = linkedMapOf<Long, Binding>()
    @Volatile private var service: IShellService? = null
    @Volatile private var wanted = false
    @Volatile private var initialized = false
    @Volatile private var destroyed = false
    @Volatile private var reader: CaptureReader? = null
    @Volatile private var activeId = 0L
    @Volatile private var bounds = intArrayOf(0, 0, 0, 0)
    @Volatile private var touchBlocking = false

    val available: Boolean get() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    val permission: Boolean get() = available && runCatching { !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
    val shellReady: Boolean get() = service?.asBinder()?.isBinderAlive == true && wanted

    private val received = Shizuku.OnBinderReceivedListener { main.post { if (!destroyed) refresh("Shizuku connected") } }
    private val dead = Shizuku.OnBinderDeadListener { main.post { transportDied("Shizuku stopped") } }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { requestCode, result ->
        if (requestCode == PERMISSION_REQUEST_CODE) main.post {
            if (!destroyed) {
                refresh(if (result == PackageManager.PERMISSION_GRANTED) "Shizuku permission granted" else "Shizuku permission denied")
                if (result != PackageManager.PERMISSION_GRANTED) listener.onControllerMessage(0L, "Shizuku permission denied", true)
            }
        }
    }

    fun initialize() {
        if (initialized || destroyed) return
        initialized = true
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        main.post { if (!destroyed) refresh("") }
    }
    fun requestPermission() {
        if (!available) { notifyMessage("Start Shizuku first", true); refresh(""); return }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) { notifyMessage("Shizuku API before v11 is unsupported", true); return }
        runCatching {
            if (permission) refresh("Shizuku permission already granted") else Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        }.onFailure { notifyMessage("Permission request failed: ${it.message}", true) }
    }
    fun prepareShell() {
        if (destroyed) return
        wanted = true
        main.post {
            if (destroyed) return@post
            if (!available || !permission) refresh("Start Shizuku and grant permission before preparing the shell")
            else bindIfNeeded()
        }
    }
    fun releaseShell() {
        wanted = false
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { releaseShellOnMain() }
            return
        }
        releaseShellOnMain()
    }
    private fun releaseShellOnMain(notify: Boolean = true) {
        val old = binding
        binding = null; service = null; generation++
        old?.let(::retainForUnbind)
        attemptPendingUnbinds(notify)
        if (notify) main.post {
            if (!destroyed) listener.onShizukuChanged(available, permission, false,
                if (pendingUnbinds.isEmpty()) "Shell released" else "Previous shell release is pending")
        }
    }

    fun startCapture(id: Long): Boolean {
        if (reader != null || !shellReady) return false
        val pipe = ParcelFileDescriptor.createPipe()
        val capture = CaptureReader(id, pipe[0]); reader = capture
        return try {
            Thread({ readCapture(capture) }, "tinymacro-capture-stream").start()
            val b = bounds
            activeId = id
            call("Capture") { it.startCapture(id, pipe[1], callback, b[0], b[1], b[2], b[3]) }
        } catch (error: Throwable) {
            runCatching { capture.fd.close() }; terminate(capture, "Capture reader could not start: ${error.message}")
            false
        } finally { runCatching { pipe[1].close() } }
    }
    fun stopCapture(id: Long, at: Long) {
        if (!call("Stop capture") { it.stopCapture(id, at); true }) drainAfterDeath("Capture service disconnected")
        val capture = reader?.takeIf { it.id == id } ?: return
        main.postDelayed({
            if (reader === capture && !capture.terminal.get()) {
                capture.deathReason = "Capture did not drain within 3 seconds; available partial data saved"
                runCatching { capture.fd.close() }
                Thread({ terminate(capture, capture.deathReason!!) }, "tinymacro-drain-fallback").start()
            }
        }, 3_000)
    }
    fun play(id: Long, file: File, mode: LoopMode, count: Int, timerMs: Long): Boolean {
        if (!shellReady) return false
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            activeId = id
            call("Playback") { it.setTouchBlocking(touchBlocking); it.play(id, fd, mode.wireValue, count, timerMs, callback) }
        }
    }
    fun stopPlayback(id: Long): Boolean = call("Stop playback") { it.stopPlayback(id); true }
    fun setPaused(id: Long, paused: Boolean, at: Long): Boolean = call("Pause/resume") { it.setPaused(id, paused, at); true }
    fun updateOverlayBounds(left: Int, top: Int, right: Int, bottom: Int) {
        bounds = intArrayOf(left, top, right, bottom)
        if (shellReady) call("Overlay bounds") { it.updateOverlayBounds(left, top, right, bottom); true }
    }
    fun controlTouchStarted(id: Long, eventTimeMs: Long) {
        if (shellReady) call("Exclude overlay gesture") { it.controlTouchStarted(id, eventTimeMs); true }
    }
    /** Physical fingers are ignored by the shell while it injects a gesture, so the safety shield
     *  can protect a run without being a touchable overlay that would swallow the injections. */
    fun setTouchBlocking(blocked: Boolean) {
        touchBlocking = blocked
        if (shellReady) call("Touch blocking") { it.setTouchBlocking(blocked); true }
    }
    fun destroy() {
        if (destroyed) return
        wanted = false
        destroyed = true
        if (initialized) {
            Shizuku.removeBinderReceivedListener(received); Shizuku.removeBinderDeadListener(dead); Shizuku.removeRequestPermissionResultListener(permissionResult)
        }
        reader?.let { runCatching { it.fd.close() }; terminate(it, "TinyMacro closed; partial recording saved") }
        main.removeCallbacksAndMessages(null)
        // All bind/unbind/generation mutations remain on the main handler. Clear queued callbacks
        // first, then post the final cleanup so a worker-thread destroy cannot erase its own
        // unbind request.
        main.post { releaseShellOnMain(notify = false) }
    }

    private val callback = object : IMacroCallback.Stub() {
        override fun onOperationProgress(sessionId: Long, elapsedNanos: Long, sampledAtNanos: Long, maxDurationNanos: Long, eventCount: Int, paused: Boolean, detail: String?) {
            main.post { if (!destroyed) listener.onOperationProgress(sessionId, elapsedNanos, sampledAtNanos, maxDurationNanos, eventCount, paused, detail.orEmpty()) }
        }
        override fun onPlaybackStopped(sessionId: Long, elapsedNanos: Long, reason: String?, isError: Boolean) {
            main.post { if (!destroyed) { if (activeId == sessionId) activeId = 0; listener.onPlaybackStopped(sessionId, elapsedNanos, reason.orEmpty(), isError) } }
        }
    }

    private fun readCapture(capture: CaptureReader) {
        try {
            ParcelFileDescriptor.AutoCloseInputStream(capture.fd).buffered().use { input ->
                CaptureStreamCodec.check(input)
                while (!capture.terminal.get()) {
                    val record = CaptureStreamCodec.read(input)
                    if (record is CaptureStreamCodec.Record.Finished) {
                        if (capture.terminal.compareAndSet(false, true)) {
                            if (reader === capture) reader = null
                            if (activeId == capture.id) activeId = 0
                            listener.onCaptureRecord(capture.id, if (capture.deathReason == null) record else record.copy(partial = true, reason = capture.deathReason!!))
                        }
                        return
                    }
                    listener.onCaptureRecord(capture.id, record)
                }
            }
        } catch (error: Throwable) {
            terminate(capture, capture.deathReason ?: if (error is EOFException) "Capture stream closed unexpectedly; available partial data saved" else "Capture stream failed: ${error.message}")
        } finally { runCatching { capture.fd.close() } }
    }
    private fun terminate(capture: CaptureReader, reason: String) {
        if (capture.terminal.compareAndSet(false, true)) {
            if (reader === capture) reader = null
            if (activeId == capture.id) activeId = 0
            listener.onCaptureClosed(capture.id, reason)
        }
    }
    private fun drainAfterDeath(reason: String) {
        val capture = reader ?: return
        capture.deathReason = reason
        // Do not discard the pipe on Binder death: consume its already-written reports to EOF.
        // The bounded fallback only handles a genuinely stuck OEM descriptor/service.
        main.postDelayed({
            if (!capture.terminal.get()) {
                runCatching { capture.fd.close() }
                Thread({ terminate(capture, reason) }, "tinymacro-death-drain").start()
            }
        }, 1_000)
    }
    private fun transportDied(reason: String) {
        if (destroyed) return
        val old = binding
        val oldShell = service
        val oldId = activeId
        binding = null; service = null; generation++
        // A Shizuku server can disappear before its UserService process. Stop the old operation
        // through the cached Binder if it is still alive, then detach that unique binding tag.
        runCatching { if (oldId != 0L) { oldShell?.stopPlayback(oldId); oldShell?.stopCapture(oldId, System.nanoTime()) } }
        old?.let(::retainForUnbind)
        attemptPendingUnbinds(notify = false)
        drainAfterDeath(reason)
        listener.onShizukuDied(oldId, reason)
        listener.onShizukuChanged(available, permission, false, reason)
    }
    private fun refresh(detail: String) {
        if (destroyed) return
        main.post {
            if (destroyed) return@post
            listener.onShizukuChanged(available, permission, shellReady, detail)
            if (wanted && available && permission) bindIfNeeded()
        }
    }
    private fun bindIfNeeded() {
        if (binding != null || !wanted || destroyed || !available || !permission) return
        attemptPendingUnbinds(notify = true)
        if (pendingUnbinds.isNotEmpty()) {
            refreshStatus("Previous shell release is pending; retrying before a new shell")
            return
        }
        val version = ++generation
        val args = Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, ShellUserService::class.java.name))
            .daemon(false).tag("tinymacro-shell-$instanceTag-$version").version(3).processNameSuffix("shell").debuggable(BuildConfig.DEBUG)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) { main.post {
                val current = binding
                if (destroyed || !wanted || current?.generation != version) {
                    // A stale callback can arrive after release or a replacement bind. Retain
                    // its exact connection tag if the first unbind attempt itself fails.
                    retainForUnbind(Binding(version, args, this, binder = binder))
                    attemptPendingUnbinds(notify = false)
                    return@post
                }
                if (binder == null || !binder.isBinderAlive) { transportDied("Shell service returned a dead Binder"); return@post }
                val death = IBinder.DeathRecipient { main.post { if (binding?.generation == version) transportDied("Shizuku UserService died") } }
                try {
                    binder.linkToDeath(death, 0); current.binder = binder; current.death = death
                    service = IShellService.Stub.asInterface(binder)
                    val b = bounds; service?.updateOverlayBounds(b[0], b[1], b[2], b[3])
                    refresh("Privileged touch shell ready")
                } catch (error: Throwable) { transportDied("Could not connect touch shell: ${error.message}") }
            } }
            override fun onServiceDisconnected(name: ComponentName?) { main.post { if (binding?.generation == version) transportDied("Shizuku UserService disconnected") } }
        }
        binding = Binding(version, args, connection)
        try {
            Shizuku.bindUserService(args, connection)
            main.postDelayed({
                if (binding?.generation == version && service == null) { releaseShell(); notifyMessage("Touch shell binding timed out; prepare it again", true) }
            }, 15_000)
            refreshStatus("Preparing privileged touch shell")
        } catch (error: Throwable) {
            val failed = binding
            binding = null
            generation++
            failed?.let(::retainForUnbind)
            attemptPendingUnbinds(notify = true)
            notifyMessage("Could not prepare touch shell: ${error.message}", true)
            refreshStatus("")
        }
    }
    private fun retainForUnbind(value: Binding) {
        if (value.generation !in pendingUnbinds) pendingUnbinds[value.generation] = value
    }
    private fun attemptPendingUnbinds(notify: Boolean) {
        val entries = pendingUnbinds.entries.toList()
        entries.forEach { (version, candidate) ->
            try {
                candidate.death?.let { candidate.binder?.unlinkToDeath(it, 0) }
                Shizuku.unbindUserService(candidate.args, candidate.connection, true)
                pendingUnbinds.remove(version)
            } catch (error: Throwable) {
                if (notify) notifyMessage("Could not release shell: ${error.message}", true)
            }
        }
    }
    private fun refreshStatus(detail: String) { main.post { if (!destroyed) listener.onShizukuChanged(available, permission, shellReady, detail) } }
    private fun notifyMessage(message: String, error: Boolean, sessionId: Long = 0L) { main.post { if (!destroyed) listener.onControllerMessage(sessionId, message, error) } }
    private fun call(name: String, action: (IShellService) -> Boolean): Boolean {
        val shell = service ?: return false
        val id = activeId
        return try { action(shell) }
        catch (error: RemoteException) { main.post { if (service === shell) transportDied("$name failed: privileged Binder disconnected") }; false }
        catch (error: Throwable) { notifyMessage("$name failed: ${error.message ?: error.javaClass.simpleName}", true, id); false }
    }
    companion object { const val PERMISSION_REQUEST_CODE = 7001 }
}
