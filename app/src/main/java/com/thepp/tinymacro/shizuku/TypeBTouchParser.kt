package com.thepp.tinymacro.shizuku

import com.thepp.tinymacro.data.*
import java.io.IOException
import kotlin.math.PI
import kotlin.math.sqrt

object LinuxTouch {
    const val SYN = 0; const val KEY = 1; const val ABS = 3
    const val REPORT = 0; const val MT_REPORT = 2; const val DROPPED = 3
    const val SLOT = 0x2f; const val TOUCH_MAJOR = 0x30; const val TOUCH_MINOR = 0x31
    const val WIDTH_MAJOR = 0x32; const val WIDTH_MINOR = 0x33; const val ORIENTATION = 0x34
    const val X = 0x35; const val Y = 0x36; const val TOOL = 0x37; const val TRACKING = 0x39
    const val PRESSURE = 0x3a; const val DISTANCE = 0x3b
    const val BTN_TOUCH = 0x14a
}

/** Numeric `getevent -t /dev/input/eventN`, restricted to one positively identified direct device. */
class TypeBTouchParser(
    private val configuration: TouchConfiguration,
    initialSlot: Int = 0,
) {
    private class Slot {
        var tracking = -1
        // Type-B is stateful: TRACKING_ID=-1 releases the contact, but does not
        // reset the slot's other axis values. Later reports may omit unchanged axes.
        val axes = linkedMapOf<Int, Int>()
    }
    private val ranges = configuration.axes.associateBy { it.code }
    private val slotCount = (ranges[LinuxTouch.SLOT]?.max ?: throw IOException("Touchscreen is not Type-B (no ABS_MT_SLOT)")) + 1
    private val slots = Array(slotCount) { Slot() }
    private val requiredAxes = buildSet {
        add(LinuxTouch.X); add(LinuxTouch.Y)
        if (configuration.calibration.pressureMode != "none") add(LinuxTouch.PRESSURE)
        if (LinuxTouch.TOOL in ranges) add(LinuxTouch.TOOL)
        if (configuration.calibration.distanceMode != "none") add(LinuxTouch.DISTANCE)
        if (configuration.calibration.sizeMode != "none") {
            listOf(LinuxTouch.TOUCH_MAJOR, LinuxTouch.TOUCH_MINOR, LinuxTouch.WIDTH_MAJOR, LinuxTouch.WIDTH_MINOR).filter { it in ranges }.forEach { add(it) }
        }
        if (configuration.calibration.orientationMode != "none") add(LinuxTouch.ORIENTATION)
    }
    private var selectedSlot = initialSlot
    private var previous = sortedMapOf<Int, TouchPointer>()
    private var trackingToId = emptyMap<Int, Int>()
    private var downTime = 0L
    private var lastTime = -1L
    private var touchDown: Boolean? = null
    private val raw = ArrayList<RawTouchEvent>()
    val activeDownTimeNanos: Long? get() = if (previous.isEmpty()) null else downTime
    val active: Boolean get() = slots.any { it.tracking >= 0 }

    init {
        if (slotCount !in 2..32 || initialSlot !in slots.indices) throw IOException("Unsupported Type-B slot range (2..32 required)")
        // EVIOCGABS's `value` is not an EVIOCGMTSLOTS snapshot. Never invent initial per-slot
        // coordinates/contact axes from getevent -p. Constant ranges are known; every dynamic
        // mapped axis must first be observed on that slot or this profile fails explicitly.
        slots.forEach { slot -> ranges.values.filter { it.code in requiredAxes && it.min == it.max }.forEach { slot.axes[it.code] = it.min } }
    }

    fun consume(line: String): List<TouchFrame> {
        val match = EVENT.matchEntire(line.trim()) ?: run {
            if (line.isBlank()) return emptyList()
            throw IOException("Unreadable getevent output: ${line.take(200)}")
        }
        val node = match.groupValues[3]
        if (node.isNotEmpty() && node != configuration.node) return emptyList()
        val time = timestamp(match.groupValues[1], match.groupValues[2])
        if (time < lastTime) throw IOException("getevent timestamp went backwards; monotonic capture is required")
        lastTime = time
        val type = match.groupValues[4].toInt(16); val code = match.groupValues[5].toInt(16)
        val value = match.groupValues[6].toLong(16).toInt()
        if (raw.size >= MacroLimits.MAX_RAW_EVENTS) throw IOException("Touchscreen report exceeds 2,048 raw events")
        raw += RawTouchEvent(time, type, code, value)
        if (type == LinuxTouch.SYN) {
            if (code == LinuxTouch.DROPPED) throw IOException("SYN_DROPPED: kernel touch samples were lost; partial recording saved, release all fingers and retry")
            if (code == LinuxTouch.MT_REPORT) throw IOException("Type-A SYN_MT_REPORT protocol is unsupported")
            if (code == LinuxTouch.REPORT) return sync(time).also { raw.clear() }
        }
        if (type == LinuxTouch.ABS) {
            when (code) {
                LinuxTouch.SLOT -> {
                    if (value !in slots.indices) throw IOException("Touchscreen emitted an invalid slot $value")
                    selectedSlot = value
                }
                LinuxTouch.TRACKING -> {
                    if (value < -1 || (value >= 0 && ranges[LinuxTouch.TRACKING]?.let { value !in it.min..it.max } != false)) throw IOException("Invalid tracking ID $value")
                    val slot = slots[selectedSlot]
                    // A nonnegative ID replaces the current contact in this slot; Type-B does not
                    // require a separate -1 event before a replacement.
                    slot.tracking = value
                }
                in 0x30..0x3d -> {
                    val range = ranges[code] ?: throw IOException("Undeclared touchscreen axis 0x${code.toString(16)}")
                    if (value !in range.min..range.max) throw IOException("Touch axis 0x${code.toString(16)} is outside its calibration range")
                    slots[selectedSlot].axes[code] = value
                }
                // Legacy ABS_X/Y and vendor axes are preserved in raw reports but are not used
                // as substitutes for missing Type-B coordinates.
            }
        }
        if (type == LinuxTouch.KEY) {
            if (code == LinuxTouch.BTN_TOUCH) touchDown = value != 0
            if ((code in 0x110..0x117 || code in listOf(0x140, 0x141, 0x142, 0x143, 0x144, 0x146, 0x147, 0x149, 0x14b, 0x14c)) && value != 0) {
                throw IOException("Stylus/button/hover tools are unsupported by this touchscreen capture profile")
            }
        }
        return emptyList()
    }

    private fun sync(time: Long): List<TouchFrame> {
        val occupied = slots.withIndex().filter { it.value.tracking >= 0 }
        if (occupied.size > MacroLimits.MAX_POINTERS) throw IOException("More than 16 simultaneous pointers are unsupported; no fingers were silently dropped")
        if (occupied.map { it.value.tracking }.toSet().size != occupied.size) throw IOException("Duplicate touchscreen tracking IDs")
        val used = previous.keys.toMutableSet() // Do not reuse an UP's ID within the same report.
        val next = sortedMapOf<Int, TouchPointer>()
        occupied.forEach { (slotIndex, slot) ->
            val id = trackingToId[slot.tracking] ?: (0..31).firstOrNull { it !in used } ?: throw IOException("No free Android pointer ID")
            used += id
            next[id] = cook(id, slotIndex, slot, occupied.size)
        }
        val result = ArrayList<TouchFrame>()
        fun emit(action: Int, pointers: Collection<TouchPointer>) {
            result += TouchFrame(time, downTime, time, action, pointers.toList(), if (result.isEmpty()) raw.toList() else emptyList())
        }
        if (next.keys == previous.keys) {
            if (next.isNotEmpty()) emit(TouchActions.MOVE, next.values)
        } else {
            val working = previous.toSortedMap()
            val surviving = previous.keys.intersect(next.keys)
            val moved = surviving.any { previous[it] != next[it] }
            surviving.forEach { working[it] = next.getValue(it) }
            (previous.keys - next.keys).sorted().forEach { id ->
                val index = working.keys.indexOf(id)
                emit(if (working.size == 1) TouchActions.UP else TouchActions.POINTER_UP or (index shl 8), working.values)
                working.remove(id)
            }
            if (moved && working.isNotEmpty()) emit(TouchActions.MOVE, working.values)
            (next.keys - previous.keys).sorted().forEach { id ->
                working[id] = next.getValue(id)
                if (working.size == 1) downTime = time
                val index = working.keys.indexOf(id)
                emit(if (working.size == 1) TouchActions.DOWN else TouchActions.POINTER_DOWN or (index shl 8), working.values)
            }
        }
        previous = next
        trackingToId = next.values.associate { it.trackingId to it.id }
        return result
    }

    private fun cook(id: Int, slotIndex: Int, slot: Slot, touchingCount: Int): TouchPointer {
        val c = configuration.calibration
        val a = slot.axes
        val missing = requiredAxes.filter { it !in a }
        if (missing.isNotEmpty()) throw IOException("Type-B slot $slotIndex omitted initial axis state ${missing.joinToString { "0x${it.toString(16)}" }}; retry with a fresh contact. This driver may require native EVIOCGMTSLOTS state capture; getevent values are not a reliable substitute")
        val tool = a[LinuxTouch.TOOL] ?: 0
        if (tool != 0) throw IOException("Unsupported MT tool $tool (pen/palm); raw tool data was not converted to a finger")
        if (touchDown == false || (c.pressureMode != "none" && (a[LinuxTouch.PRESSURE] ?: 0) <= 0) ||
            (c.distanceMode != "none" && (a[LinuxTouch.DISTANCE] ?: 0) > 0)) {
            throw IOException("Hover/non-contact samples are unsupported; partial recording retained")
        }
        val xRange = ranges.getValue(LinuxTouch.X); val yRange = ranges.getValue(LinuxTouch.Y)
        // Supported profile: any display rotation, orientation-aware, identity affine transform,
        // uncropped full display. InputReader uses inclusive raw ranges, NOT endpoint rounding.
        val xScale = configuration.display.width.toFloat() / (xRange.max.toLong() - xRange.min + 1)
        val yScale = configuration.display.height.toFloat() / (yRange.max.toLong() - yRange.min + 1)
        val geometric = (xScale + yScale) / 2
        fun rawAxis(code: Int) = (a[code] ?: 0).toFloat()
        val touchCode = if (LinuxTouch.TOUCH_MAJOR in ranges) LinuxTouch.TOUCH_MAJOR else LinuxTouch.WIDTH_MAJOR
        val toolCode = if (LinuxTouch.WIDTH_MAJOR in ranges) LinuxTouch.WIDTH_MAJOR else LinuxTouch.TOUCH_MAJOR
        val touchMinorCode = if (touchCode + 1 in ranges) touchCode + 1 else touchCode
        val toolMinorCode = if (toolCode + 1 in ranges) toolCode + 1 else toolCode
        var touchMajor = rawAxis(touchCode); var touchMinor = rawAxis(touchMinorCode)
        var toolMajor = rawAxis(toolCode); var toolMinor = rawAxis(toolMinorCode)
        var size = if (LinuxTouch.TOUCH_MAJOR in ranges) {
            if (LinuxTouch.TOUCH_MINOR in ranges) (touchMajor + touchMinor) / 2 else touchMajor
        } else if (LinuxTouch.WIDTH_MINOR in ranges) (toolMajor + toolMinor) / 2 else toolMajor
        if (c.sizeIsSummed && touchingCount > 1) {
            touchMajor /= touchingCount; touchMinor /= touchingCount; toolMajor /= touchingCount; toolMinor /= touchingCount; size /= touchingCount
        }
        when (c.sizeMode) {
            "none" -> { touchMajor = 0f; touchMinor = 0f; toolMajor = 0f; toolMinor = 0f; size = 0f }
            "geometric" -> { touchMajor *= geometric; touchMinor *= geometric; toolMajor *= geometric; toolMinor *= geometric }
            "diameter" -> { touchMinor = touchMajor; toolMinor = toolMajor }
            "area" -> { touchMajor = sqrt(maxOf(0f, touchMajor)); touchMinor = touchMajor; toolMajor = sqrt(maxOf(0f, toolMajor)); toolMinor = toolMajor }
            "box" -> Unit
            else -> throw IOException("Unsupported size calibration ${c.sizeMode}")
        }
        val sizeMax = ranges[LinuxTouch.TOUCH_MAJOR]?.max ?: ranges[LinuxTouch.WIDTH_MAJOR]?.max ?: 0
        size = if (sizeMax != 0) size / sizeMax else 0f
        val pressure = when (c.pressureMode) {
            "none" -> 1f
            "physical", "amplitude" -> (a[LinuxTouch.PRESSURE] ?: 0).toFloat() / (ranges[LinuxTouch.PRESSURE]?.max?.takeIf { it > 0 } ?: throw IOException("Invalid pressure calibration"))
            else -> throw IOException("Unsupported pressure calibration")
        }
        val touchOrientation = when (c.orientationMode) {
            "none" -> 0f
            "interpolated" -> {
                val range = ranges[LinuxTouch.ORIENTATION] ?: throw IOException("Missing orientation axis")
                val divisor = if (range.max > 0) range.max else -range.min
                if (divisor == 0) 0f else (a[LinuxTouch.ORIENTATION] ?: 0) * (PI / 2 / divisor).toFloat()
            }
            else -> throw IOException("Vector/unknown orientation calibration is unsupported")
        }
        // source.android.com touch-devices: orientation turns with the display (-PI/2 at 90 deg, +PI/2 at 270 deg).
        // Touch angles repeat every PI, so wrap back into [-PI/2, PI/2]. An unknown orientation ("none") stays 0.
        val orientation = if (c.orientationMode == "none") 0f else when (configuration.display.rotation) {
            1 -> touchOrientation - (PI / 2).toFloat()
            3 -> touchOrientation + (PI / 2).toFloat()
            else -> touchOrientation
        }.let { if (it < -(PI / 2).toFloat()) it + PI.toFloat() else if (it > (PI / 2).toFloat()) it - PI.toFloat() else it }
        val distance = if (c.distanceMode == "scaled") (a[LinuxTouch.DISTANCE] ?: 0).toFloat() else 0f
        // Raw panel coordinates are in natural orientation; map them to the current display rotation like InputReader's rotateAndScale.
        val cellsX = (xRange.max.toLong() - xRange.min + 1).toFloat(); val cellsY = (yRange.max.toLong() - yRange.min + 1).toFloat()
        val rawI = (a.getValue(LinuxTouch.X) - xRange.min).toFloat(); val rawJ = (a.getValue(LinuxTouch.Y) - yRange.min).toFloat()
        val displayW = configuration.display.width.toFloat(); val displayH = configuration.display.height.toFloat()
        val (px, py) = when (configuration.display.rotation) {
            0 -> rawI * displayW / cellsX to rawJ * displayH / cellsY
            1 -> rawJ * displayW / cellsY to (cellsX - 1 - rawI) * displayH / cellsX
            2 -> (cellsX - 1 - rawI) * displayW / cellsX to (cellsY - 1 - rawJ) * displayH / cellsY
            3 -> (cellsY - 1 - rawJ) * displayW / cellsY to rawI * displayH / cellsX
            else -> throw IOException("Unsupported display rotation ${configuration.display.rotation}")
        }
        val axes = listOf(AxisValue(0, px),
            AxisValue(1, py), AxisValue(2, pressure), AxisValue(3, size),
            AxisValue(4, touchMajor), AxisValue(5, touchMinor), AxisValue(6, toolMajor), AxisValue(7, toolMinor),
            AxisValue(8, orientation), AxisValue(24, distance))
        return TouchPointer(id, 1, slotIndex, slot.tracking, axes, a.toSortedMap().map { RawValue(it.key, it.value) })
    }

    companion object {
        private val EVENT = Regex("\\[\\s*(\\d+)\\.(\\d{1,9})]\\s+(?:(/dev/input/event\\d+):\\s+)?([0-9a-fA-F]{4})\\s+([0-9a-fA-F]{4})\\s+([0-9a-fA-F]{8})")
        fun timestamp(seconds: String, fraction: String): Long {
            val sec = seconds.toLongOrNull() ?: throw IOException("Invalid getevent seconds")
            if (sec > Long.MAX_VALUE / 1_000_000_000 || fraction.length !in 1..9 || fraction.any { !it.isDigit() }) throw IOException("Invalid getevent timestamp")
            val nanos = fraction.padEnd(9, '0').toLong()
            if (sec * 1_000_000_000 > Long.MAX_VALUE - nanos) throw IOException("Timestamp overflow")
            return sec * 1_000_000_000 + nanos
        }
    }
}
