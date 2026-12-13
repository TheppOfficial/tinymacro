package com.thepp.tinymacro.data

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID

/** App-private .tinymacro files. Listings read only the small fixed metadata prefix. */
class ScriptStore(filesDirectory: File) {
    val directory = File(filesDirectory, "scripts")
    init {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create private scripts directory")
        // Capture journals have no standalone recovery metadata and are only valid for the
        // process that owns their in-memory gesture index. Remove abandoned journals from a
        // previous crash rather than presenting them as recoverable scripts.
        directory.listFiles { f -> f.name.endsWith(".capture") }?.forEach { it.delete() }
    }

    @Synchronized fun list(): List<ScriptInfo> = directory.listFiles { f -> f.extension == "tinymacro" }
        ?.mapNotNull { file -> runCatching { file.inputStream().use { MacroBinaryCodec.readInfo(file.nameWithoutExtension, it) } }.getOrNull() }
        ?.sortedWith(compareByDescending<ScriptInfo> { it.createdAt }.thenBy { it.name.lowercase(Locale.ROOT) }) ?: emptyList()

    /** Keep incompatible/corrupt files intact, but never silently pretend they are empty scripts. */
    @Synchronized fun warnings(): List<String> = directory.listFiles { f -> f.extension == "tinymacro" }
        ?.mapNotNull { file -> runCatching { file.inputStream().use { MacroBinaryCodec.readInfo(file.nameWithoutExtension, it) } }
            .exceptionOrNull()?.let { "Script ${file.name}: ${it.message ?: "unreadable metadata"}" } }
        ?.take(3) ?: emptyList()

    @Synchronized fun get(id: String): ScriptInfo? = fileOrNull(id)?.takeIf { it.isFile }?.inputStream()?.use { MacroBinaryCodec.readInfo(id, it) }
    @Synchronized fun file(id: String): File = fileOrNull(id)?.takeIf { it.isFile } ?: throw IOException("Script not found")

    @Synchronized fun create(name: String, replaceId: String? = null): ScriptInfo {
        val clean = cleanName(name)
        checkCollision(clean, null, replaceId)
        val existing = replaceId?.let { get(it) ?: throw IOException("Replacement script not found") }
        val info = ScriptInfo(existing?.id ?: UUID.randomUUID().toString(), clean, existing?.createdAt ?: System.currentTimeMillis(), 0, 0, false)
        atomic(info.id) { output -> MacroBinaryCodec.writeHeader(output, MacroBinaryCodec.Header(info, null)) }
        return info
    }

    @Synchronized fun rename(id: String, name: String, replaceId: String? = null): ScriptInfo {
        val existing = get(id) ?: throw IOException("Script not found")
        val clean = cleanName(name)
        checkCollision(clean, id, replaceId)
        val source = file(id)
        val replacement = replaceId?.takeIf { it != id }?.let { file(it) }
        val backup = replacement?.let { File(directory, ".${it.name}.replacement") }
        if (replacement != null && !replacement.renameTo(backup!!)) throw IOException("Cannot replace the conflicting script")
        val renamed = existing.copy(name = clean)
        try {
            atomic(id) { out ->
                BufferedInputStream(source.inputStream()).use { input ->
                    val header = MacroBinaryCodec.readHeader(id, input)
                    MacroBinaryCodec.writeHeader(out, header.copy(info = renamed))
                    input.copyTo(out)
                }
            }
            backup?.delete()
        } catch (error: Throwable) {
            if (backup != null && !backup.renameTo(replacement!!)) throw IOException("Rename failed; replacement recovery file is ${backup.name}", error)
            throw error
        }
        return renamed
    }

    @Synchronized fun delete(id: String): Boolean = fileOrNull(id)?.delete() ?: false
    @Synchronized fun recording(id: String): RecordingBuffer {
        if (get(id) == null) throw IOException("Select an existing script first")
        return RecordingBuffer(File(directory, ".$id.${UUID.randomUUID()}.capture"))
    }
    @Synchronized fun saveRecording(info: ScriptInfo, config: TouchConfiguration?, recording: RecordingBuffer,
                                    durationNanos: Long, partial: Boolean): ScriptInfo {
        if (get(info.id) == null) throw IOException("Recording target no longer exists")
        val result = recording.prepare(durationNanos, partial)
        if (result.eventCount > 0 && config == null) throw IOException("Recording has no device metadata")
        val saved = info.copy(durationNanos = result.durationNanos, eventCount = result.eventCount, partial = result.partial)
        atomic(info.id) { out ->
            MacroBinaryCodec.writeHeader(out, MacroBinaryCodec.Header(saved, config))
            recording.copyIncludedTo(out)
        }
        return saved
    }

    private fun checkCollision(name: String, ownId: String?, replaceId: String?) {
        if (replaceId != null && get(replaceId) == null) throw IOException("Replacement script not found")
        val collision = list().firstOrNull { it.id != ownId && it.name.equals(name, ignoreCase = true) }
        if (collision != null && collision.id != replaceId) throw IOException("A script named '$name' already exists")
        if (replaceId != null && replaceId != ownId && collision?.id != replaceId) throw IOException("Replacement does not match the conflicting name")
    }
    private fun fileOrNull(id: String): File? = if (id.matches(Regex("[A-Za-z0-9-]{1,64}"))) File(directory, "$id.tinymacro") else null

    private fun atomic(id: String, write: (BufferedOutputStream) -> Unit) {
        val target = fileOrNull(id) ?: throw IOException("Invalid script ID")
        val temp = File(directory, ".$id.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { stream ->
                val buffered = BufferedOutputStream(stream)
                write(buffered); buffered.flush()
                if (stream.channel.size() > MacroLimits.MAX_FILE_BYTES) throw IOException("Script exceeds the 256 MiB limit")
                stream.fd.sync()
            }
            // Both files are in one private directory on Android/Linux. rename(2) replaces the
            // destination atomically; never delete the old file to make a failed rename succeed.
            if (!temp.renameTo(target)) throw IOException("Atomic script replacement failed; old script preserved")
        } finally { temp.delete() }
    }

    companion object {
        fun cleanName(name: String): String {
            val clean = name.trim()
            if (clean.isBlank()) throw IOException("Enter a script name")
            if (clean.length > 80 || clean.any { it.isISOControl() }) throw IOException("Use at most 80 characters without control characters")
            return clean
        }
    }
}

/** Disk-backed capture journal. Only gesture offsets/identities, never entire paths, live in RAM. */
class RecordingBuffer(private val spool: File) : AutoCloseable {
    private data class Gesture(val downTime: Long, val offset: Long, val firstIndex: Int,
                               val absoluteStart: Long, var absoluteEnd: Long, var count: Int = 0,
                               var excluded: Boolean = false)
    data class Result(val durationNanos: Long, val eventCount: Int, val partial: Boolean)
    private val file = RandomAccessFile(spool, "rw")
    private val gestures = ArrayList<Gesture>()
    private val byDownTime = HashMap<Long, Gesture>()
    private val discardedTimes = HashSet<Long>()
    private val controls = java.util.TreeSet<Long>()
    private var sequence = PointerSequence()
    private var current: Gesture? = null
    private var last: TouchFrame? = null
    private var writtenCount = 0
    private var prepared: Result? = null
    val eventCount: Int @Synchronized get() = gestures.sumOf { if (it.excluded) 0 else it.count }
    val lastTimeNanos: Long @Synchronized get() = last?.timeNanos ?: 0L

    @Synchronized fun append(frame: TouchFrame) {
        check(prepared == null)
        if (frame.downTimeNanos in discardedTimes || byDownTime[frame.downTimeNanos]?.excluded == true) return
        if (writtenCount >= MacroLimits.MAX_EVENTS || (!frame.synthetic && writtenCount >= MacroLimits.MAX_EVENTS - 1)) throw IOException("500,000-event capture limit reached; partial script saved")
        val bytes = MacroBinaryCodec.encodeFrame(frame)
        val reserve = if (frame.synthetic) 0 else MacroLimits.MAX_RECORD_BYTES
        if (file.length() + bytes.size + 8 > MacroLimits.MAX_FILE_BYTES - MacroLimits.MAX_METADATA_BYTES - reserve) throw IOException("256 MiB capture limit reached; partial script saved")
        val candidate = sequence.fork().also { it.accept(frame) }
        val isDown = TouchActions.masked(frame.action) == TouchActions.DOWN
        val offset = file.filePointer
        val gesture = if (isDown) Gesture(frame.downTimeNanos, offset, writtenCount, frame.captureTimeNanos, frame.captureTimeNanos)
            else current ?: throw IOException("Capture frame has no gesture")
        try {
            file.writeInt(bytes.size); file.write(bytes); file.writeInt(java.util.zip.CRC32().also { it.update(bytes) }.value.toInt())
        } catch (error: Throwable) {
            runCatching { file.setLength(offset); file.seek(offset) }
            throw IOException("Could not append touch report; valid journal prefix retained: ${error.message}", error)
        }
        sequence = candidate
        if (isDown) { current = gesture; gestures += gesture; byDownTime[gesture.downTime] = gesture }
        writtenCount++; gesture.count++; gesture.absoluteEnd = frame.captureTimeNanos; last = frame
        if (controls.ceiling(gesture.absoluteStart / 1_000_000)?.let { it <= gesture.absoluteEnd / 1_000_000 } == true) {
            gesture.excluded = true; sequence.discardGesture()
        }
        if (TouchActions.masked(frame.action) in listOf(TouchActions.UP, TouchActions.CANCEL)) current = null
    }

    @Synchronized fun discard(downTimeNanos: Long) {
        discardedTimes += downTimeNanos
        byDownTime[downTimeNanos]?.let {
            it.excluded = true
            if (current === it) { sequence.discardGesture(); current = null }
        }
    }
    @Synchronized fun excludeControl(eventTimeMs: Long) {
        controls += eventTimeMs
        gestures.forEach {
            if (eventTimeMs in it.absoluteStart / 1_000_000..it.absoluteEnd / 1_000_000 ||
                (current === it && eventTimeMs >= it.absoluteStart / 1_000_000)) {
                it.excluded = true
                if (current === it) { sequence.discardGesture(); current = null }
            }
        }
    }
    @Synchronized fun discardOpenGesture() { current?.let { discard(it.downTime) } }
    @Synchronized fun discardOpenGestureCrossingPause(timeline: MonotonicTimeline, endAbsoluteNanos: Long) {
        current?.let { if (timeline.crossesPause(it.absoluteStart, endAbsoluteNanos)) discard(it.downTime) }
    }

    @Synchronized fun prepare(duration: Long, partial: Boolean): Result {
        prepared?.let { return it }
        if (duration !in 0..MacroLimits.MAX_DURATION_NANOS) throw IOException("Recording duration is outside the 24-hour limit")
        val end = maxOf(duration, lastTimeNanos)
        var interrupted = false
        if (sequence.active) {
            val previous = last ?: throw IOException("Missing active pointer state")
            val pointers = if (TouchActions.masked(previous.action) == TouchActions.POINTER_UP) {
                previous.pointers.filterIndexed { index, _ -> index != TouchActions.index(previous.action) }
            } else previous.pointers
            append(previous.copy(timeNanos = end, captureTimeNanos = previous.captureTimeNanos + end - previous.timeNanos,
                action = TouchActions.CANCEL, pointers = pointers, raw = emptyList(), synthetic = true))
            interrupted = true
        }
        sequence.requireFinished(); file.fd.sync()
        return Result(end, eventCount, partial || interrupted).also { prepared = it }
    }
    @Synchronized fun copyIncludedTo(output: java.io.OutputStream) {
        check(prepared != null)
        val validator = PointerSequence()
        var index = 0; var gestureIndex = 0; var copied = 0
        spool.inputStream().buffered().use { input ->
            while (index < writtenCount) {
                while (gestureIndex + 1 < gestures.size && index >= gestures[gestureIndex + 1].firstIndex) gestureIndex++
                val frame = MacroBinaryCodec.readFrame(input)
                if (!gestures[gestureIndex].excluded) { validator.accept(frame); MacroBinaryCodec.writeFrame(output, frame); copied++ }
                index++
            }
        }
        validator.requireFinished()
        if (copied != prepared!!.eventCount) throw IOException("Capture journal count mismatch")
    }
    @Synchronized fun discardFailedCapture() { file.close(); spool.delete() }
    @Synchronized override fun close() { file.close(); spool.delete() }
}
