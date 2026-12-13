package com.thepp.tinymacro.data

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException

class MacroBinaryCodecTest {
    @Test fun fullPointerAndRawAxesRoundTripWithoutTimingLoss() {
        val frame = TouchFixtures.frame(time = 125_000_000_123, action = TouchActions.POINTER_DOWN or (1 shl 8),
            pointers = listOf(TouchFixtures.pointer(), TouchFixtures.pointer(7, 303.75f, 702.25f)))
        assertEquals(frame, MacroBinaryCodec.decodeFrame(MacroBinaryCodec.encodeFrame(frame)))
        assertEquals(125_000_000_123, MacroBinaryCodec.decodeFrame(MacroBinaryCodec.encodeFrame(frame)).timeNanos)
    }
    @Test fun metadataReadDoesNotDecodeOrRequireSamples() {
        val info = ScriptInfo("fixture", "Path", 42, 400_000_000_000, 3, true)
        val bytes = ByteArrayOutputStream().also { MacroBinaryCodec.writeHeader(it, MacroBinaryCodec.Header(info, TouchFixtures.config)) }.toByteArray()
        // Exactly the metadata prefix, ending before the configuration length/checksum.
        val prefix = bytes.copyOfRange(0, 4 + 4 + 1 + 8 + 8 + 4 + 1 + 4)
        assertEquals(info, MacroBinaryCodec.readInfo("fixture", ByteArrayInputStream(prefix)))
        assertEquals(TouchFixtures.config, MacroBinaryCodec.readHeader("fixture", ByteArrayInputStream(bytes)).configuration)
    }
    @Test(expected = IOException::class) fun checksumDetectsLostOrCorruptedFrame() {
        val bytes = ByteArrayOutputStream().also { MacroBinaryCodec.writeFrame(it, TouchFixtures.frame()) }.toByteArray()
        bytes[bytes.size - 1] = (bytes.last().toInt() xor 1).toByte()
        MacroBinaryCodec.readFrame(ByteArrayInputStream(bytes))
    }
    @Test(expected = IOException::class) fun legacyLossyFilesAreNotReinterpretedAsMultitouch() {
        MacroBinaryCodec.readInfo("legacy", ByteArrayInputStream(byteArrayOf(0x54, 0x4d, 0x43, 0x31)))
    }
    @Test(expected = IOException::class) fun overflowingVarintIsRejected() {
        MacroBinaryCodec.unsigned(DataInputStream(ByteArrayInputStream(ByteArray(10) { 0xff.toByte() })))
    }
    @Test(expected = IOException::class) fun noncanonicalVarintIsRejected() {
        MacroBinaryCodec.unsigned(DataInputStream(ByteArrayInputStream(byteArrayOf(0x80.toByte(), 0))))
    }
    @Test fun largerThanBinderLimitUsesIndividuallyBoundedRecords() {
        val count = 20_000
        val duration = 300_000_000_000L
        val info = ScriptInfo("large", "Long path", 123, duration, count, false)
        val output = ByteArrayOutputStream()
        MacroBinaryCodec.writeHeader(output, MacroBinaryCodec.Header(info, TouchFixtures.config))
        repeat(count) { index ->
            val action = when (index) { 0 -> TouchActions.DOWN; count - 1 -> TouchActions.UP; else -> TouchActions.MOVE }
            MacroBinaryCodec.writeFrame(output, TouchFixtures.frame(5_000_000_123 + index * 1_000_000L, action = action))
        }
        assertTrue(output.size() > 1024 * 1024)
        val input = ByteArrayInputStream(output.toByteArray())
        assertEquals(info, MacroBinaryCodec.readHeader("large", input).info)
        val sequence = PointerSequence()
        repeat(count) { sequence.accept(MacroBinaryCodec.readFrame(input)) }
        sequence.requireFinished()
        assertEquals(-1, input.read())
    }
    @Test fun captureTerminalAndDiscardRecordsRoundTrip() {
        val records = listOf(CaptureStreamCodec.Record.Started(500L, TouchFixtures.config),
            CaptureStreamCodec.Record.Frame(TouchFixtures.frame()), CaptureStreamCodec.Record.Discard(5_000_000_123),
            CaptureStreamCodec.Record.Finished(100_000_000_000, true, "SYN_DROPPED"))
        val out = ByteArrayOutputStream()
        CaptureStreamCodec.begin(out); records.forEach { CaptureStreamCodec.write(out, it) }
        val input = ByteArrayInputStream(out.toByteArray())
        CaptureStreamCodec.check(input); records.forEach { assertEquals(it, CaptureStreamCodec.read(input)) }
    }
}
