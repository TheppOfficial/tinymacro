package com.thepp.tinymacro.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32

/** Version 2 is intentionally NOT a best-effort upgrade of the lossy, one-pointer TMC1 format. */
object MacroBinaryCodec {
    private const val MAGIC = 0x544d4332 // TMC2
    const val VERSION = 2
    data class Header(val info: ScriptInfo, val configuration: TouchConfiguration?)

    fun writeHeader(output: OutputStream, header: Header) {
        validateInfo(header.info)
        val out = DataOutputStream(output)
        out.writeInt(MAGIC); out.writeInt(VERSION)
        out.writeBoolean(header.info.partial)
        out.writeLong(header.info.createdAt); out.writeLong(header.info.durationNanos)
        out.writeInt(header.info.eventCount); text(out, header.info.name, 320)
        val bytes = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { config ->
                config.writeBoolean(header.configuration != null)
                header.configuration?.let { writeConfiguration(config, it) }
            }
        }.toByteArray()
        writeRecord(out, bytes, MacroLimits.MAX_METADATA_BYTES)
    }

    /** Cheap listing stops before configuration and sample data; it never decodes the script. */
    fun readInfo(id: String, input: InputStream): ScriptInfo {
        val data = DataInputStream(input)
        val magic = data.readInt()
        if (magic == 0x544d4331) throw IOException("Legacy TMC1 tap/swipe scripts must be recorded again")
        if (magic != MAGIC) throw IOException("Not a TinyMacro file")
        if (data.readInt() != VERSION) throw IOException("Unsupported TinyMacro file version")
        val partial = data.readBoolean()
        val created = data.readLong(); val duration = data.readLong(); val count = data.readInt()
        return ScriptInfo(id, text(data, 320), created, duration, count, partial).also { validateInfo(it) }
    }

    fun readHeader(id: String, input: InputStream): Header {
        val info = readInfo(id, input)
        val config = DataInputStream(ByteArrayInputStream(readRecord(DataInputStream(input), MacroLimits.MAX_METADATA_BYTES)))
        val configuration = if (config.readBoolean()) readConfiguration(config) else null
        if (config.read() != -1) throw IOException("Trailing configuration data")
        if (info.eventCount > 0 && configuration == null) throw IOException("Touchscreen metadata is missing")
        return Header(info, configuration)
    }

    fun writeFrame(output: OutputStream, frame: TouchFrame) = writeRecord(DataOutputStream(output), encodeFrame(frame), MacroLimits.MAX_RECORD_BYTES)
    fun readFrame(input: InputStream): TouchFrame = decodeFrame(readRecord(DataInputStream(input), MacroLimits.MAX_RECORD_BYTES))

    fun encodeFrame(frame: TouchFrame): ByteArray {
        if (frame.pointers.size !in 1..MacroLimits.MAX_POINTERS || frame.raw.size > MacroLimits.MAX_RAW_EVENTS) throw IOException("Touch report exceeds supported limits")
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            unsigned(out, frame.timeNanos); unsigned(out, frame.downTimeNanos); unsigned(out, frame.captureTimeNanos)
            unsigned(out, frame.action.toLong()); signed(out, frame.metaState); signed(out, frame.buttonState); signed(out, frame.flags)
            out.writeBoolean(frame.synthetic); unsigned(out, frame.pointers.size.toLong())
            frame.pointers.forEach { pointer ->
                if (pointer.axes.size > 64 || pointer.rawAxes.size > 64) throw IOException("Too many pointer axes")
                unsigned(out, pointer.id.toLong()); unsigned(out, pointer.toolType.toLong()); signed(out, pointer.slot); signed(out, pointer.trackingId)
                unsigned(out, pointer.axes.size.toLong())
                pointer.axes.forEach { out.writeByte(it.axis); out.writeFloat(it.value) }
                unsigned(out, pointer.rawAxes.size.toLong())
                pointer.rawAxes.forEach { unsigned(out, it.code.toLong()); signed(out, it.value) }
            }
            unsigned(out, frame.raw.size.toLong())
            frame.raw.forEach {
                unsigned(out, it.timeNanos); unsigned(out, it.type.toLong()); unsigned(out, it.code.toLong()); signed(out, it.value)
            }
        }
        return bytes.toByteArray().also { if (it.size > MacroLimits.MAX_RECORD_BYTES) throw IOException("Touch report exceeds 128 KiB") }
    }

    fun decodeFrame(bytes: ByteArray): TouchFrame {
        if (bytes.size > MacroLimits.MAX_RECORD_BYTES) throw IOException("Oversized touch report")
        val data = DataInputStream(ByteArrayInputStream(bytes))
        val time = unsigned(data); val downTime = unsigned(data); val captureTime = unsigned(data)
        val action = count(data, 0xffff); val meta = signed(data); val buttons = signed(data); val flags = signed(data)
        val synthetic = data.readBoolean()
        val pointers = List(count(data, MacroLimits.MAX_POINTERS)) {
            val id = count(data, 31); val tool = count(data, 4); val slot = signed(data); val tracking = signed(data)
            val axes = List(count(data, 64)) { AxisValue(data.readUnsignedByte(), data.readFloat()) }
            val rawAxes = List(count(data, 64)) { RawValue(count(data, 0xffff), signed(data)) }
            TouchPointer(id, tool, slot, tracking, axes, rawAxes)
        }
        val raw = List(count(data, MacroLimits.MAX_RAW_EVENTS)) {
            RawTouchEvent(unsigned(data), count(data, 0xffff), count(data, 0xffff), signed(data))
        }
        if (data.read() != -1) throw IOException("Trailing touch report data")
        return TouchFrame(time, downTime, captureTime, action, pointers, raw, meta, buttons, flags, synthetic)
    }

    internal fun writeConfiguration(out: DataOutputStream, config: TouchConfiguration) {
        val d = config.display
        out.writeInt(d.displayId); out.writeInt(d.width); out.writeInt(d.height); out.writeInt(d.rotation); out.writeInt(d.densityDpi); text(out, d.uniqueId)
        out.writeInt(config.deviceId); text(out, config.deviceName); text(out, config.descriptor); text(out, config.node); out.writeInt(config.source)
        unsigned(out, config.axes.size.toLong())
        config.axes.forEach { out.writeInt(it.code); out.writeInt(it.min); out.writeInt(it.max); out.writeInt(it.flat); out.writeInt(it.fuzz); out.writeInt(it.resolution) }
        val c = config.calibration
        text(out, c.sizeMode); text(out, c.pressureMode); text(out, c.orientationMode); text(out, c.distanceMode); out.writeBoolean(c.sizeIsSummed)
        text(out, config.configurationFingerprint); text(out, config.evidence, 110 * 1024)
    }

    internal fun readConfiguration(input: DataInputStream): TouchConfiguration {
        val d = DisplayGeometry(input.readInt(), input.readInt(), input.readInt(), input.readInt(), input.readInt(), text(input))
        if (d.width !in 1..32768 || d.height !in 1..32768 || d.rotation !in 0..3 || d.displayId != 0) throw IOException("Unsupported display geometry")
        val id = input.readInt(); val name = text(input); val descriptor = text(input); val node = text(input); val source = input.readInt()
        val axes = List(count(input, 64)) { RawAxis(input.readInt(), input.readInt(), input.readInt(), input.readInt(), input.readInt(), input.readInt()) }
        // Kernel ranges can be unsigned-wrapped on metadata-only axes (Samsung reports ABS_MT_ORIENTATION
        // min 65239/max 127 and ABS_MT_TOOL_X max -1); the parser only consumes guarded ranges.
        if (axes.map { it.code }.toSet().size != axes.size) throw IOException("Invalid raw axis configuration")
        val c = TouchCalibration(text(input), text(input), text(input), text(input), input.readBoolean())
        return TouchConfiguration(d, id, name, descriptor, node, source, axes, c, text(input), text(input, 110 * 1024))
    }

    internal fun writeRecord(output: DataOutputStream, bytes: ByteArray, max: Int) {
        if (bytes.size !in 1..max) throw IOException("Binary record exceeds limit ($max bytes)")
        output.writeInt(bytes.size); output.write(bytes); output.writeInt(CRC32().also { it.update(bytes) }.value.toInt())
    }
    internal fun readRecord(input: DataInputStream, max: Int): ByteArray {
        val size = input.readInt()
        if (size !in 1..max) throw IOException("Invalid binary record length")
        val bytes = ByteArray(size); input.readFully(bytes)
        if (input.readInt() != CRC32().also { it.update(bytes) }.value.toInt()) throw IOException("Binary record checksum failed")
        return bytes
    }
    internal fun text(out: DataOutputStream, text: String, max: Int = 4096) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > max) throw IOException("Metadata string exceeds $max bytes")
        unsigned(out, bytes.size.toLong()); out.write(bytes)
    }
    internal fun text(input: DataInputStream, max: Int = 4096): String {
        val bytes = ByteArray(count(input, max)); input.readFully(bytes)
        return try { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString() }
        catch (error: Exception) { throw IOException("Invalid UTF-8 metadata", error) }
    }
    internal fun unsigned(out: DataOutputStream, number: Long) {
        if (number < 0) throw IOException("Negative unsigned value")
        var value = number
        while (value >= 128) { out.writeByte(((value and 127) or 128).toInt()); value = value ushr 7 }
        out.writeByte(value.toInt())
    }
    internal fun unsigned(input: DataInputStream): Long {
        var value = 0L
        for (shift in 0..56 step 7) {
            val byte = input.readUnsignedByte()
            value = value or ((byte and 127).toLong() shl shift)
            if (byte and 128 == 0) {
                if (shift > 0 && byte == 0) throw IOException("Noncanonical varint")
                return value
            }
        }
        throw IOException("Unsigned varint overflow")
    }
    private fun signed(out: DataOutputStream, value: Int) = unsigned(out, (value.toLong() shl 1) xor (value.toLong() shr 63))
    private fun signed(input: DataInputStream): Int {
        val encoded = unsigned(input)
        val value = (encoded ushr 1) xor -(encoded and 1)
        if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) throw IOException("Signed integer overflow")
        return value.toInt()
    }
    internal fun count(input: DataInputStream, max: Int): Int {
        val value = unsigned(input)
        if (value > max) throw IOException("Count exceeds $max")
        return value.toInt()
    }
    private fun validateInfo(info: ScriptInfo) {
        if (info.createdAt < 0 || info.durationNanos !in 0..MacroLimits.MAX_DURATION_NANOS || info.eventCount !in 0..MacroLimits.MAX_EVENTS ||
            info.name.isBlank() || info.name.length > 80 || info.name.any { it.isISOControl() }) throw IOException("Invalid script metadata")
    }
}

/** Capture uses a PFD pipe with bounded, checksummed records, never a Binder script byte array. */
object CaptureStreamCodec {
    private const val MAGIC = 0x544d5332 // TMS2
    sealed class Record {
        data class Started(val startNanos: Long, val configuration: TouchConfiguration) : Record()
        data class Frame(val frame: TouchFrame) : Record()
        data class Discard(val downTimeNanos: Long) : Record()
        data class Finished(val durationNanos: Long, val partial: Boolean, val reason: String) : Record()
    }
    fun begin(out: OutputStream) { DataOutputStream(out).writeInt(MAGIC) }
    fun check(input: InputStream) { if (DataInputStream(input).readInt() != MAGIC) throw IOException("Invalid capture stream") }
    fun write(output: OutputStream, record: Record) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            when (record) {
                is Record.Started -> { out.writeByte(1); out.writeLong(record.startNanos); MacroBinaryCodec.writeConfiguration(out, record.configuration) }
                is Record.Frame -> { out.writeByte(2); out.write(MacroBinaryCodec.encodeFrame(record.frame)) }
                is Record.Discard -> { out.writeByte(3); out.writeLong(record.downTimeNanos) }
                is Record.Finished -> { out.writeByte(4); out.writeLong(record.durationNanos); out.writeBoolean(record.partial); MacroBinaryCodec.text(out, record.reason) }
            }
        }
        MacroBinaryCodec.writeRecord(DataOutputStream(output), bytes.toByteArray(), MacroLimits.MAX_RECORD_BYTES)
        output.flush() // On sudden death the app already owns every fully written report.
    }
    fun read(input: InputStream): Record {
        val bytes = MacroBinaryCodec.readRecord(DataInputStream(input), MacroLimits.MAX_RECORD_BYTES)
        val data = DataInputStream(ByteArrayInputStream(bytes))
        if (bytes[0].toInt() == 2) return Record.Frame(MacroBinaryCodec.decodeFrame(bytes.copyOfRange(1, bytes.size)))
        val record = when (data.readUnsignedByte()) {
            1 -> Record.Started(data.readLong(), MacroBinaryCodec.readConfiguration(data))
            3 -> Record.Discard(data.readLong())
            4 -> Record.Finished(data.readLong(), data.readBoolean(), MacroBinaryCodec.text(data))
            else -> throw IOException("Unknown capture stream record")
        }
        if (data.read() != -1) throw IOException("Trailing capture stream data")
        return record
    }
}
