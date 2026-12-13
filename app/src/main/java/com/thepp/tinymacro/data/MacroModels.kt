package com.thepp.tinymacro.data

import java.io.IOException

/** Deliberate resource limits, never delay clamps. Hitting one ends capture with an error. */
object MacroLimits {
    const val MAX_EVENTS = 500_000
    const val MAX_FILE_BYTES = 256L * 1024 * 1024
    const val MAX_RECORD_BYTES = 128 * 1024
    const val MAX_METADATA_BYTES = 128 * 1024
    const val MAX_RAW_EVENTS = 2_048
    const val MAX_POINTERS = 16
    const val MAX_DURATION_NANOS = 24L * 60 * 60 * 1_000_000_000
    const val MAX_LOOP_COUNT = 10_000
    const val MAX_TIMER_MS = 7L * 24 * 60 * 60 * 1_000
}

enum class LoopMode(val wireValue: Int, val label: String) {
    ONCE(0, "Once"), COUNT(1, "Fixed count"), INFINITE(2, "Until stopped"), TIMER(3, "Timed"),
}

data class ScriptInfo(
    val id: String,
    val name: String,
    val createdAt: Long,
    val durationNanos: Long,
    val eventCount: Int,
    val partial: Boolean,
)

data class DisplayGeometry(
    val displayId: Int, val width: Int, val height: Int, val rotation: Int,
    val densityDpi: Int, val uniqueId: String,
)

data class RawAxis(val code: Int, val min: Int, val max: Int, val flat: Int = 0,
                   val fuzz: Int = 0, val resolution: Int = 0)

data class TouchCalibration(
    val sizeMode: String = "none", val pressureMode: String = "none",
    val orientationMode: String = "none", val distanceMode: String = "none",
    val sizeIsSummed: Boolean = false,
)

/** Exact raw capabilities and the stable framework identity, not an event-node guess. */
data class TouchConfiguration(
    val display: DisplayGeometry,
    val deviceId: Int,
    val deviceName: String,
    val descriptor: String,
    val node: String,
    val source: Int,
    val axes: List<RawAxis>,
    val calibration: TouchCalibration,
    val configurationFingerprint: String,
    val evidence: String,
) {
    fun requireCompatible(other: TouchConfiguration) {
        if (display != other.display) throw IOException("Display geometry, density or rotation changed; no scaling is supported")
        if (descriptor != other.descriptor || deviceName != other.deviceName || source != other.source ||
            axes != other.axes || calibration != other.calibration ||
            configurationFingerprint != other.configurationFingerprint) {
            throw IOException("Touchscreen/device calibration changed; record a new script on this configuration")
        }
        // Event node numbers and Android device IDs can change after reboot. Match the descriptor,
        // capability ranges and calibration instead, then inject with the current device ID.
    }
}

data class AxisValue(val axis: Int, val value: Float)
data class RawValue(val code: Int, val value: Int)
data class TouchPointer(
    val id: Int, val toolType: Int, val slot: Int, val trackingId: Int,
    val axes: List<AxisValue>, val rawAxes: List<RawValue>,
) {
    fun axis(axis: Int): Float = axes.firstOrNull { it.axis == axis }?.value ?: 0f
}

data class RawTouchEvent(val timeNanos: Long, val type: Int, val code: Int, val value: Int)

/** All times are nanoseconds on the monotonic/uptime clock. File times exclude recording pauses. */
data class TouchFrame(
    val timeNanos: Long,
    val downTimeNanos: Long,
    val captureTimeNanos: Long,
    val action: Int,
    val pointers: List<TouchPointer>,
    val raw: List<RawTouchEvent> = emptyList(),
    val metaState: Int = 0,
    val buttonState: Int = 0,
    val flags: Int = 0,
    val synthetic: Boolean = false,
)

/** Android action constants kept here so parser/codec/timing tests need no Android runtime. */
object TouchActions {
    const val DOWN = 0; const val UP = 1; const val MOVE = 2; const val CANCEL = 3
    const val POINTER_DOWN = 5; const val POINTER_UP = 6
    fun masked(action: Int) = action and 0xff
    fun index(action: Int) = action ushr 8
}

/** Reject corrupt/orphan pointer sequences BEFORE any injection, rather than inventing taps. */
class PointerSequence {
    private var ids = emptySet<Int>()
    private var downTime: Long? = null
    private var lastTime = 0L
    val active: Boolean get() = ids.isNotEmpty()

    fun accept(frame: TouchFrame) {
        fun reject(text: String): Nothing = throw IOException("Invalid touch stream: $text")
        if (frame.timeNanos < lastTime || frame.timeNanos !in 0..MacroLimits.MAX_DURATION_NANOS ||
            frame.downTimeNanos !in 0..frame.timeNanos) reject("non-monotonic event/down time")
        if (frame.pointers.size !in 1..MacroLimits.MAX_POINTERS) reject("pointer count")
        val next = frame.pointers.map { it.id }.toSet()
        if (next.size != frame.pointers.size || next.any { it !in 0..31 }) reject("pointer IDs")
        frame.pointers.forEach { pointer ->
            if (pointer.toolType !in 1..4 || pointer.axes.size > 64 || pointer.rawAxes.size > 64 ||
                pointer.axes.map { it.axis }.toSet().size != pointer.axes.size ||
                pointer.axes.any { it.axis !in 0..63 || !it.value.isFinite() } ||
                pointer.axes.none { it.axis == 0 } || pointer.axes.none { it.axis == 1 }) reject("pointer axes/tools")
        }
        val action = TouchActions.masked(frame.action)
        val index = TouchActions.index(frame.action)
        if (action !in listOf(TouchActions.POINTER_DOWN, TouchActions.POINTER_UP) && index != 0) reject("action index")
        if (action != TouchActions.DOWN && downTime != frame.downTimeNanos) reject("changed downTime")
        when (action) {
            TouchActions.DOWN -> {
                if (ids.isNotEmpty() || next.size != 1 || frame.downTimeNanos != frame.timeNanos) reject("orphan DOWN")
                downTime = frame.downTimeNanos; ids = next
            }
            TouchActions.POINTER_DOWN -> {
                if (index !in frame.pointers.indices || ids.isEmpty() || next.size != ids.size + 1 ||
                    next - frame.pointers[index].id != ids) reject("POINTER_DOWN")
                ids = next
            }
            TouchActions.MOVE -> if (ids.isEmpty() || ids != next) reject("orphan MOVE")
            TouchActions.POINTER_UP -> {
                if (index !in frame.pointers.indices || ids.size < 2 || ids != next) reject("POINTER_UP")
                ids = ids - frame.pointers[index].id
            }
            TouchActions.UP -> {
                if (ids.size != 1 || ids != next) reject("orphan UP")
                ids = emptySet(); downTime = null
            }
            TouchActions.CANCEL -> {
                if (ids.isEmpty() || ids != next) reject("orphan CANCEL")
                ids = emptySet(); downTime = null
            }
            else -> reject("unsupported action $action")
        }
        lastTime = frame.timeNanos
    }

    /** Stage validation without advancing the committed journal on a failed disk write. */
    fun fork(): PointerSequence = PointerSequence().also {
        it.ids = ids; it.downTime = downTime; it.lastTime = lastTime
    }
    fun discardGesture() { ids = emptySet(); downTime = null }
    fun requireFinished() { if (active) throw IOException("Unterminated touch gesture") }
}
