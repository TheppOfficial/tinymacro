package com.thepp.tinymacro.data

internal object TouchFixtures {
    val config = TouchConfiguration(
        DisplayGeometry(0, 1000, 2000, 0, 420, "local:fixture"), 4, "Fixture touchscreen", "fixture-descriptor", "/dev/input/event2", 0x1002,
        listOf(RawAxis(0x2f, 0, 9), RawAxis(0x30, 0, 255), RawAxis(0x31, 0, 255),
            RawAxis(0x32, 0, 255), RawAxis(0x33, 0, 255), RawAxis(0x34, -90, 90),
            RawAxis(0x35, 0, 999), RawAxis(0x36, 0, 1999), RawAxis(0x39, 0, 65535), RawAxis(0x3a, 0, 255)),
        TouchCalibration("geometric", "physical", "interpolated", "none"), "fixture-calibration", "test evidence",
    )
    fun pointer(id: Int = 0, x: Float = 100.25f, y: Float = 200.5f) = TouchPointer(id, 1, id, 500 + id,
        listOf(AxisValue(0, x), AxisValue(1, y), AxisValue(2, 0.6f), AxisValue(3, 0.2f),
            AxisValue(4, 10f), AxisValue(5, 5f), AxisValue(6, 12f), AxisValue(7, 6f), AxisValue(8, -0.4f), AxisValue(24, 0f)),
        listOf(RawValue(0x35, 100), RawValue(0x36, 200), RawValue(0x3a, 153), RawValue(0x34, -23)))
    fun frame(time: Long = 5_000_000_123, down: Long = 5_000_000_123, action: Int = TouchActions.DOWN,
              pointers: List<TouchPointer> = listOf(pointer())) = TouchFrame(time, down, 1_000_000_000_000L + time, action, pointers,
        listOf(RawTouchEvent(1_000_000_000_000L + time, 3, 0x35, 100), RawTouchEvent(1_000_000_000_000L + time, 0, 0, 0)))
}
