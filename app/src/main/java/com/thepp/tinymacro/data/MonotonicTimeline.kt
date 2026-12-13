package com.thepp.tinymacro.data

import java.io.IOException

/** Historical mapping is important: getevent reports can arrive after a pause command. */
class MonotonicTimeline(val startNanos: Long) {
    private data class Pause(val start: Long, var end: Long? = null)
    private val pauses = ArrayList<Pause>()
    private var lastControl = startNanos
    val paused: Boolean @Synchronized get() = pauses.lastOrNull()?.end == null && pauses.isNotEmpty()

    @Synchronized fun pause(at: Long) {
        requireControl(at)
        if (!paused) pauses += Pause(at)
    }
    @Synchronized fun resume(at: Long) {
        requireControl(at)
        if (paused) pauses.last().end = at
    }
    @Synchronized fun elapsed(at: Long): Long {
        if (at <= startNanos) return 0
        var elapsed = at - startNanos
        pauses.forEach { pause ->
            // A historical report can arrive before a pause command that was issued later.
            // Ignore a future pause interval when mapping that report.
            if (at > pause.start) elapsed -= minOf(at, pause.end ?: at) - pause.start
        }
        return elapsed
    }
    @Synchronized fun pausedAt(at: Long): Boolean = pauses.any { at >= it.start && (it.end == null || at < it.end!!) }
    @Synchronized fun crossesPause(start: Long, end: Long): Boolean = pauses.any { it.start in start..end }
    private fun requireControl(at: Long) {
        if (at < lastControl) throw IOException("Control timestamp went backwards")
        lastControl = at
    }
}

/** No coerceIn/clamping: invalid options are errors and every recorded idle period is retained. */
class PlaybackBudget(val mode: LoopMode, val count: Int, val timerNanos: Long) {
    init {
        if (count !in 1..MacroLimits.MAX_LOOP_COUNT) throw IOException("Loop count must be 1..${MacroLimits.MAX_LOOP_COUNT}")
        if (timerNanos !in 1_000_000..MacroLimits.MAX_TIMER_MS * 1_000_000) throw IOException("Timer must be 1 ms..7 days")
    }
    val hardLimitNanos: Long? get() = if (mode == LoopMode.TIMER) timerNanos else null
    fun permitsPass(completed: Long, elapsed: Long): Boolean = when (mode) {
        LoopMode.ONCE -> completed < 1
        LoopMode.COUNT -> completed < count
        LoopMode.INFINITE -> true
        LoopMode.TIMER -> elapsed < timerNanos
    }
    fun permitsEvent(elapsed: Long): Boolean = hardLimitNanos?.let { elapsed < it } ?: true
    fun nextWaitNanos(target: Long, elapsed: Long): Long = maxOf(0, minOf(target, hardLimitNanos ?: Long.MAX_VALUE) - elapsed)
}
