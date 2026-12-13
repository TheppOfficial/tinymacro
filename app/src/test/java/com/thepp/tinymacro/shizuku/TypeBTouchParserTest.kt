package com.thepp.tinymacro.shizuku

import com.thepp.tinymacro.data.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.Locale

class TypeBTouchParserTest {
    private fun event(parser: TypeBTouchParser, time: String, type: Int, code: Int, value: Int): List<TouchFrame> =
        parser.consume(String.format(Locale.US, "[%s] %04x %04x %08x", time, type, code, value))
    private fun contact(parser: TypeBTouchParser, time: String, slot: Int, tracking: Int, x: Int, y: Int,
                        includeOptionalAxes: Boolean = true) {
        event(parser, time, 3, LinuxTouch.SLOT, slot); event(parser, time, 3, LinuxTouch.TRACKING, tracking)
        event(parser, time, 3, LinuxTouch.X, x); event(parser, time, 3, LinuxTouch.Y, y)
        if (includeOptionalAxes) {
            event(parser, time, 3, LinuxTouch.PRESSURE, 153)
            event(parser, time, 3, LinuxTouch.TOUCH_MAJOR, 10); event(parser, time, 3, LinuxTouch.TOUCH_MINOR, 5)
            event(parser, time, 3, LinuxTouch.WIDTH_MAJOR, 12); event(parser, time, 3, LinuxTouch.WIDTH_MINOR, 6)
            event(parser, time, 3, LinuxTouch.ORIENTATION, -23)
        }
    }
    private fun sync(parser: TypeBTouchParser, time: String) = event(parser, time, 0, 0, 0)

    @Test fun curvedPathAndNonzeroSlotMultitouchKeepSamplesActionsIdsAndAxes() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        val frames = ArrayList<TouchFrame>()
        contact(parser, "100.000001", 0, 11, 100, 200); frames += sync(parser, "100.000001")
        event(parser, "100.010002", 3, LinuxTouch.X, 200); event(parser, "100.010002", 3, LinuxTouch.Y, 170)
        frames += sync(parser, "100.010002")
        contact(parser, "100.020003", 3, 22, 300, 700); frames += sync(parser, "100.020003")
        event(parser, "100.030004", 3, LinuxTouch.SLOT, 0); event(parser, "100.030004", 3, LinuxTouch.TRACKING, -1)
        event(parser, "100.030004", 3, LinuxTouch.SLOT, 3); event(parser, "100.030004", 3, LinuxTouch.X, 350)
        frames += sync(parser, "100.030004")
        event(parser, "100.040005", 3, LinuxTouch.TRACKING, -1); frames += sync(parser, "100.040005")
        assertEquals(listOf(0, 2, 5 or (1 shl 8), 6, 2, 1), frames.map { it.action })
        assertEquals(listOf(0, 1), frames[2].pointers.map { it.id })
        assertEquals(3, frames[2].pointers[1].slot)
        assertEquals(200f, frames[1].pointers[0].axis(0), 0f)
        assertEquals(170f, frames[1].pointers[0].axis(1), 0f)
        assertEquals(350f, frames[4].pointers[0].axis(0), 0f)
        assertEquals(0.6f, frames[0].pointers[0].axis(2), 0.000001f)
        assertEquals(10f, frames[0].pointers[0].axis(4), 0f)
        assertEquals(12f, frames[0].pointers[0].axis(6), 0f)
        assertTrue(frames[0].pointers[0].axis(8) < 0)
        assertTrue(frames[0].raw.isNotEmpty()); assertEquals(100_000_001_000, frames.first().timeNanos)
        assertTrue(frames.all { it.downTimeNanos == frames.first().timeNanos })
        val sequence = PointerSequence()
        frames.forEach { sequence.accept(it.copy(timeNanos = it.timeNanos - frames.first().timeNanos,
            downTimeNanos = it.downTimeNanos - frames.first().timeNanos)) }
        sequence.requireFinished()
    }
    @Test fun simultaneousSlotReplacementDoesNotReuseTheUpIdInTheSameReport() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        contact(parser, "10.000000", 0, 11, 100, 200); sync(parser, "10.000000")
        contact(parser, "10.010000", 3, 22, 300, 700); sync(parser, "10.010000")
        event(parser, "10.020000", 3, LinuxTouch.SLOT, 0); event(parser, "10.020000", 3, LinuxTouch.TRACKING, -1)
        contact(parser, "10.020000", 5, 33, 400, 800)
        val frames = sync(parser, "10.020000")
        assertEquals(listOf(6, 5 or (1 shl 8)), frames.map { it.action })
        assertEquals(listOf(1, 2), frames.last().pointers.map { it.id })
    }
    @Test fun releasedSlotRetainsKnownAxesWhenReusedWithOmittedState() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        contact(parser, "10.000000", 2, 11, 100, 200); sync(parser, "10.000000")
        event(parser, "10.010000", 3, LinuxTouch.SLOT, 2)
        event(parser, "10.010000", 3, LinuxTouch.TRACKING, -1); sync(parser, "10.010000")
        event(parser, "10.020000", 3, LinuxTouch.SLOT, 2)
        event(parser, "10.020000", 3, LinuxTouch.TRACKING, 22)
        val frame = sync(parser, "10.020000").single()
        assertEquals(TouchActions.DOWN, frame.action)
        assertEquals(100f, frame.pointers.single().axis(0), 0f)
        assertEquals(200f, frame.pointers.single().axis(1), 0f)
        assertEquals(0.6f, frame.pointers.single().axis(2), 0.000001f)
        assertEquals(10f, frame.pointers.single().axis(4), 0f)
        assertEquals(12f, frame.pointers.single().axis(6), 0f)
        assertEquals(22, frame.pointers.single().trackingId)
    }
    @Test fun liveTrackingReplacementEmitsAValidUpAndDownWithFreshPointerId() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        val frames = ArrayList<TouchFrame>()
        contact(parser, "10.000000", 0, 11, 100, 200); frames += sync(parser, "10.000000")
        event(parser, "10.010000", 3, LinuxTouch.SLOT, 0)
        event(parser, "10.010000", 3, LinuxTouch.TRACKING, 33)
        frames += sync(parser, "10.010000")
        event(parser, "10.020000", 3, LinuxTouch.TRACKING, -1)
        frames += sync(parser, "10.020000")
        assertEquals(listOf(TouchActions.DOWN, TouchActions.UP, TouchActions.DOWN, TouchActions.UP),
            frames.map { it.action })
        assertEquals(0, frames[1].pointers.single().id)
        assertEquals(11, frames[1].pointers.single().trackingId)
        assertEquals(1, frames[2].pointers.single().id)
        assertEquals(33, frames[2].pointers.single().trackingId)
        val sequence = PointerSequence()
        frames.forEach(sequence::accept)
        sequence.requireFinished()
    }
    @Test fun standardFingerToolButtonDoesNotGetMistakenForAStylus() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        event(parser, "10.000000", 1, 0x145, 1) // BTN_TOOL_FINGER
        contact(parser, "10.000000", 0, 11, 100, 200)
        assertEquals(TouchActions.DOWN, sync(parser, "10.000000").single().action)
    }
    @Test fun calibrationNoneDoesNotRequirePressureOrDistanceState() {
        val config = TouchFixtures.config.copy(
            axes = TouchFixtures.config.axes + RawAxis(LinuxTouch.DISTANCE, 0, 32),
            calibration = TouchCalibration(),
        )
        val parser = TypeBTouchParser(config)
        event(parser, "10.000000", 1, LinuxTouch.BTN_TOUCH, 1)
        contact(parser, "10.000000", 0, 11, 100, 200, includeOptionalAxes = false)
        val pointer = sync(parser, "10.000000").single().pointers.single()
        assertEquals(1f, pointer.axis(2), 0f)
        assertEquals(0f, pointer.axis(24), 0f)
    }
    @Test(expected = IOException::class) fun btnTouchOffRejectsAContactAsHover() {
        val config = TouchFixtures.config.copy(calibration = TouchCalibration())
        val parser = TypeBTouchParser(config)
        event(parser, "10.000000", 1, LinuxTouch.BTN_TOUCH, 0)
        contact(parser, "10.000000", 0, 11, 100, 200, includeOptionalAxes = false)
        sync(parser, "10.000000")
    }
    @Test(expected = IOException::class) fun stylusToolContactsAreNotCapturedAsFingers() {
        val config = TouchFixtures.config.copy(
            axes = TouchFixtures.config.axes + RawAxis(LinuxTouch.TOOL, 0, 2),
            calibration = TouchCalibration(),
        )
        val parser = TypeBTouchParser(config)
        event(parser, "10.000000", 3, LinuxTouch.SLOT, 0)
        event(parser, "10.000000", 3, LinuxTouch.TRACKING, 11)
        event(parser, "10.000000", 3, LinuxTouch.TOOL, 1) // MT_TOOL_PEN
        event(parser, "10.000000", 3, LinuxTouch.X, 100)
        event(parser, "10.000000", 3, LinuxTouch.Y, 200)
        sync(parser, "10.000000")
    }
    @Test(expected = IOException::class) fun outOfRangeCoordinatesAreErrorsNotClamps() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        event(parser, "10.000000", 3, LinuxTouch.X, 1000)
    }
    @Test fun unrelatedInputNodesAreNeverCaptured() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        assertTrue(parser.consume("[10.000000] /dev/input/event8: 0003 0039 0000002a").isEmpty())
        assertFalse(parser.active)
    }
    @Test fun droppedReportsAreFatalAndNamed() {
        try { event(TypeBTouchParser(TouchFixtures.config), "10.000000", 0, 3, 0); fail("SYN_DROPPED ignored") }
        catch (error: IOException) { assertTrue(error.message!!.contains("SYN_DROPPED")) }
    }
    @Test(expected = IOException::class) fun typeAIsNotPretendedToBeOneFinger() {
        TypeBTouchParser(TouchFixtures.config.copy(axes = TouchFixtures.config.axes.filter { it.code != LinuxTouch.SLOT }))
    }
    @Test(expected = IOException::class) fun incompleteNewContactDoesNotInventCoordinates() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        event(parser, "10.000000", 3, LinuxTouch.TRACKING, 11); sync(parser, "10.000000")
    }
    @Test(expected = IOException::class) fun unknownInitialSlotStateFailsClosedForOmittedContactAxes() {
        val parser = TypeBTouchParser(TouchFixtures.config)
        contact(parser, "10.000000", 4, 11, 100, 200, includeOptionalAxes = false)
        sync(parser, "10.000000")
    }
    @Test fun timestampsAreParsedAsDecimalIntegersNotDoubles() {
        assertEquals(123456789_000_001_000L, TypeBTouchParser.timestamp("123456789", "000001"))
        assertEquals(100_123_456_789L, TypeBTouchParser.timestamp("100", "123456789"))
    }
}
