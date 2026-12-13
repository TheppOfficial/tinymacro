package com.thepp.tinymacro.data

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class MonotonicTimelineTest {
    @Test fun initialAndTrailingIdleRemainButPauseTimeDoesNot() {
        val second = 1_000_000_000L
        val clock = MonotonicTimeline(10 * second)
        assertEquals(5 * second, clock.elapsed(15 * second)) // initial idle, not first-touch-relative
        clock.pause(20 * second)
        assertEquals(10 * second, clock.elapsed(200 * second))
        clock.resume(200 * second)
        assertEquals(15 * second, clock.elapsed(205 * second))
        clock.pause(210 * second); clock.resume(220 * second)
        assertEquals(100 * second, clock.elapsed(300 * second)) // includes long trailing idle
        // An already-buffered report must use the historical pause mapping, not "now".
        assertEquals(8 * second, clock.elapsed(18 * second))
        assertTrue(clock.pausedAt(100 * second)); assertFalse(clock.pausedAt(205 * second))
        assertTrue(clock.crossesPause(19 * second, 201 * second))
    }
    @Test fun timerCutsLongInitialIdleAndNeverInjectsAtTheDeadline() {
        val timer = PlaybackBudget(LoopMode.TIMER, 1, 250_000_000)
        assertEquals(250_000_000L, timer.nextWaitNanos(120_000_000_000, 0))
        assertEquals(1L, timer.nextWaitNanos(120_000_000_000, 249_999_999))
        assertTrue(timer.permitsEvent(249_999_999))
        assertFalse(timer.permitsEvent(250_000_000))
        assertFalse(timer.permitsPass(0, 250_000_000))
    }
    @Test fun allFourLoopModesHaveExplicitTermination() {
        val once = PlaybackBudget(LoopMode.ONCE, 3, 1_000_000)
        assertTrue(once.permitsPass(0, 10)); assertFalse(once.permitsPass(1, 10))
        val count = PlaybackBudget(LoopMode.COUNT, 3, 1_000_000)
        assertTrue(count.permitsPass(2, 10)); assertFalse(count.permitsPass(3, 10))
        assertTrue(PlaybackBudget(LoopMode.INFINITE, 1, 1_000_000).permitsPass(Long.MAX_VALUE, Long.MAX_VALUE))
    }
    @Test(expected = IOException::class) fun noSilentLoopCountClamp() { PlaybackBudget(LoopMode.COUNT, 0, 1_000_000) }
    @Test(expected = IOException::class) fun controlsCannotMoveBackwards() { MonotonicTimeline(100).apply { pause(120); resume(110) } }
    @Test(expected = IOException::class) fun orphanMoveIsNotConvertedToATap() { PointerSequence().accept(TouchFixtures.frame(action = TouchActions.MOVE)) }
    @Test(expected = IOException::class) fun changingDownTimeIsRejected() {
        val sequence = PointerSequence(); sequence.accept(TouchFixtures.frame())
        sequence.accept(TouchFixtures.frame(time = 6_000_000_000, down = 6_000_000_000, action = TouchActions.MOVE))
    }
    @Test fun stagingValidationDoesNotAdvanceTheCommittedPointerState() {
        val committed = PointerSequence(); committed.accept(TouchFixtures.frame())
        val staged = committed.fork()
        staged.accept(TouchFixtures.frame(time = 6_000_000_000, action = TouchActions.UP))
        assertFalse(staged.active); assertTrue(committed.active)
        committed.accept(TouchFixtures.frame(time = 7_000_000_000, action = TouchActions.CANCEL))
        committed.requireFinished()
    }
    @Test fun partialGestureCanEndWithAnExplicitCancel() {
        val sequence = PointerSequence(); sequence.accept(TouchFixtures.frame())
        sequence.accept(TouchFixtures.frame(time = 70_000_000_000, action = TouchActions.CANCEL).copy(synthetic = true))
        sequence.requireFinished()
    }
}
