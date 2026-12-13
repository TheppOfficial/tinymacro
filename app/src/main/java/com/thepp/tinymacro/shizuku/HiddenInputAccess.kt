package com.thepp.tinymacro.shizuku

import android.graphics.Point
import android.os.ParcelFileDescriptor
import android.util.DisplayMetrics
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.thepp.tinymacro.data.*
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Hidden APIs are used ONLY inside the shell/root Shizuku UserService, never in the app UID. */
internal class HiddenInputAccess {
    private val manager: Any
    private val injectMethod: Method
    private val getDeviceMethod: Method
    private val getIdsMethod: Method
    private val displayManager: Any
    private val getDisplayMethod: Method
    private val getDisplayInfoMethod: Method
    private val displayUniqueIdField: Field
    private val setDisplayMethod: Method?

    init {
        val candidates = listOf("android.hardware.input.InputManagerGlobal", "android.hardware.input.InputManager")
        var resolved: Any? = null
        for (name in candidates) {
            resolved = runCatching { Class.forName(name).getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null) }.getOrNull()
            if (resolved != null) break
        }
        manager = resolved ?: throw IOException("Hidden InputManager/InputManagerGlobal is unavailable on this Android build")
        injectMethod = method(manager, "injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType!!)
        getDeviceMethod = method(manager, "getInputDevice", Int::class.javaPrimitiveType!!)
        getIdsMethod = method(manager, "getInputDeviceIds")
        displayManager = Class.forName("android.hardware.display.DisplayManagerGlobal").getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
            ?: throw IOException("DisplayManagerGlobal is unavailable")
        getDisplayMethod = method(displayManager, "getRealDisplay", Int::class.javaPrimitiveType!!)
        val displayInfoClass = Class.forName("android.view.DisplayInfo")
        getDisplayInfoMethod = displayManager.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType!!).apply { isAccessible = true }
        displayUniqueIdField = displayInfoClass.getDeclaredField("uniqueId").apply {
            if (type != String::class.java) throw IOException("Unsupported DisplayInfo.uniqueId representation")
            isAccessible = true
        }
        setDisplayMethod = runCatching { InputEvent::class.java.getDeclaredMethod("setDisplayId", Int::class.javaPrimitiveType!!).apply { isAccessible = true } }.getOrNull()
    }

    fun devices(): List<InputDevice> = (invoke(getIdsMethod, manager) as IntArray).toList().mapNotNull { device(it) }
    fun device(id: Int): InputDevice? = invoke(getDeviceMethod, manager, id) as? InputDevice
    fun requireIdentityAffine(descriptor: String) {
        // Recent InputManagerGlobal exposes calibration through its cached IInputManager proxy;
        // older InputManager exposes the wrapper directly. Neither needs a fresh input process.
        val service = runCatching { invoke(method(manager, "getInputManagerService"), manager) }.getOrNull()
        val target: Any
        val calibrationMethod: Method
        if (service != null) {
            target = service
            calibrationMethod = method(target, "getTouchCalibrationForInputDevice", String::class.java, Int::class.javaPrimitiveType!!)
        } else {
            // Android 8-13's InputManager wrapper calls this getTouchCalibration; the
            // getTouchCalibrationForInputDevice name belongs to its IInputManager proxy.
            target = manager
            calibrationMethod = method(target, "getTouchCalibration", String::class.java, Int::class.javaPrimitiveType!!)
        }
        val calibration = invoke(calibrationMethod, target, descriptor, 0)
            ?: throw IOException("Cannot verify exact touchscreen affine calibration")
        val coefficients = calibration.javaClass.getMethod("getAffineTransform").invoke(calibration) as? FloatArray
            ?: throw IOException("Unsupported touch calibration representation")
        if (!coefficients.contentEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f))) throw IOException("Custom affine touch calibration is unsupported (verified at full precision)")
    }
    fun generation(device: InputDevice): Int = runCatching {
        device.javaClass.getDeclaredMethod("getGeneration").apply { isAccessible = true }.invoke(device) as Int
    }.getOrElse { throw IOException("Cannot monitor input-device configuration generation on this build") }

    @Suppress("DEPRECATION")
    fun displayGeometry(): DisplayGeometry {
        val display = invoke(getDisplayMethod, displayManager, Display.DEFAULT_DISPLAY) as? Display ?: throw IOException("Default display is unavailable")
        val size = Point(); display.getRealSize(size)
        val metrics = DisplayMetrics(); display.getRealMetrics(metrics)
        val displayInfo = invoke(getDisplayInfoMethod, displayManager, display.displayId)
            ?: throw IOException("DisplayInfo is unavailable for the default display")
        val unique = (displayUniqueIdField.get(displayInfo) as? String)?.takeIf { it.isNotBlank() }
            ?: throw IOException("Stable display identity is unavailable")
        return DisplayGeometry(display.displayId, size.x, size.y, display.rotation, metrics.densityDpi, unique)
    }

    fun inject(event: MotionEvent, displayId: Int) {
        if (setDisplayMethod != null) invoke(setDisplayMethod, event, displayId)
        else if (displayId != Display.DEFAULT_DISPLAY) throw IOException("This Android build cannot target another display")
        // ASYNC is intentional: a game must not hold a privileged worker in WAIT_FOR_FINISH for
        // seconds past a TIMER deadline. Success means accepted for dispatch, not game acceptance.
        if (invoke(injectMethod, manager, event, 0) != true) throw IOException("InputManager rejected touch injection (Shizuku/OEM injection policy)")
    }
    private fun method(target: Any, name: String, vararg types: Class<*>): Method = target.javaClass.getMethod(name, *types).apply { isAccessible = true }
    private fun invoke(method: Method, target: Any, vararg args: Any): Any? = try { method.invoke(target, *args) }
    catch (error: InvocationTargetException) { throw IOException("${method.name}: ${error.targetException.message ?: error.targetException.javaClass.simpleName}", error.targetException) }
}

/** One persistent injector, with a real shared downTime and explicit active-pointer cancellation. */
internal class DirectTouchInjector(
    private val input: HiddenInputAccess,
    private val config: TouchConfiguration,
    private val deviceId: Int,
    private val grab: TouchGrab? = null,
    private val blockTouches: () -> Boolean = { false },
) {
    private var active = emptyList<TouchPointer>()
    private var downTimeNanos = 0L
    private var lastEventNanos = 0L
    private val factory = NanosMotionFactory()
    val hasPointers: Boolean @Synchronized get() = active.isNotEmpty()

    @Synchronized fun inject(frame: TouchFrame, eventNanos: Long, downNanos: Long) {
        if (downNanos > eventNanos || eventNanos < lastEventNanos) throw IOException("Playback injection clock went backwards")
        // A gesture starts here: keep physical fingers off the touchscreen until the last pointer lifts.
        if (active.isEmpty() && frame.pointers.isNotEmpty() && blockTouches()) grab?.acquire()
        send(frame.action, frame.pointers, downNanos, eventNanos, frame.metaState, frame.buttonState, frame.flags)
        downTimeNanos = downNanos; lastEventNanos = eventNanos
        active = when (TouchActions.masked(frame.action)) {
            TouchActions.UP, TouchActions.CANCEL -> emptyList()
            TouchActions.POINTER_UP -> frame.pointers.filterIndexed { index, _ -> index != TouchActions.index(frame.action) }
            else -> frame.pointers
        }
        if (active.isEmpty()) grab?.release()
    }
    @Synchronized fun cancel() {
        try {
            if (active.isEmpty()) return
            send(TouchActions.CANCEL, active, downTimeNanos, maxOf(lastEventNanos, System.nanoTime()), 0, 0, 0)
        } finally {
            active = emptyList()
            grab?.release()
        }
    }
    @Synchronized fun close() { grab?.close() }
    private fun send(action: Int, pointers: List<TouchPointer>, down: Long, event: Long, meta: Int, buttons: Int, flags: Int) {
        val properties = Array(pointers.size) { index -> MotionEvent.PointerProperties().apply { id = pointers[index].id; toolType = pointers[index].toolType } }
        val coords = Array(pointers.size) { index -> MotionEvent.PointerCoords().apply { pointers[index].axes.forEach { setAxisValue(it.axis, it.value) } } }
        val xRange = config.axes.first { it.code == LinuxTouch.X }; val yRange = config.axes.first { it.code == LinuxTouch.Y }
        val xPrecision = (xRange.max.toLong() - xRange.min + 1).toFloat() / config.display.width
        val yPrecision = (yRange.max.toLong() - yRange.min + 1).toFloat() / config.display.height
        val motion = factory.obtain(down, event, action, properties, coords, meta, buttons,
            xPrecision, yPrecision, deviceId, config.source, config.display.displayId, flags)
        try { input.inject(motion, config.display.displayId) } finally { motion.recycle() }
    }
}

/**
 * Kernel exclusivity on the recorded touchscreen node. While it is held, every other reader of the
 * device — the system InputReader included — receives nothing, so a stray finger cannot reach any
 * app. The macro's MotionEvents are injected through the input manager and never travel through
 * the device node, so they still arrive. This is what lets the safety shield block the user
 * without a touchable overlay window that would swallow the injections themselves.
 *
 * Best effort by design: a device that denies the node or an Android build without the hidden
 * ioctl entry point simply leaves the grab unheld and playback unchanged.
 */
internal class TouchGrab(private val node: String) {
    private var fd: ParcelFileDescriptor? = null
    private var held = false

    @Synchronized fun acquire() {
        if (held) return
        val descriptor = fd ?: runCatching {
            ParcelFileDescriptor.open(File(node), ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull()?.also { fd = it } ?: return
        held = runCatching { Ioctl.set(descriptor.fileDescriptor, EVIOCGRAB, 1) }.getOrDefault(false)
    }

    @Synchronized fun release() {
        if (!held) return
        held = false
        val descriptor = fd ?: return
        runCatching { Ioctl.set(descriptor.fileDescriptor, EVIOCGRAB, 0) }
    }

    @Synchronized fun close() {
        release()
        runCatching { fd?.close() }
        fd = null
    }

    private object Ioctl {
        private val os: Any? = runCatching {
            Class.forName("libcore.io.Libcore").getDeclaredField("os").apply { isAccessible = true }.get(null)
        }.getOrNull()
        private val instanceMethod: Method? = os?.let { target ->
            target.javaClass.methods.firstOrNull { it.name == "ioctlInt" && it.parameterTypes.size == 3 }
        }?.apply { isAccessible = true }
        private val staticMethod: Method? = runCatching {
            Class.forName("android.system.Os").getMethod("ioctlInt", FileDescriptor::class.java,
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        }.getOrNull()

        fun set(descriptor: FileDescriptor, cmd: Int, value: Int): Boolean {
            staticMethod?.let { if (runCatching { it.invoke(null, descriptor, cmd, value) }.isSuccess) return true }
            val method = instanceMethod ?: return false
            val target = os ?: return false
            val argument = when (method.parameterTypes[2]) {
                Int::class.javaPrimitiveType -> value
                else -> mutableInt(value) ?: return false
            }
            runCatching { method.invoke(target, descriptor, cmd, argument) }.getOrElse { return false }
            return true
        }

        private fun mutableInt(value: Int): Any? = runCatching {
            Class.forName("libcore.util.MutableInt").getDeclaredConstructor(Int::class.javaPrimitiveType!!)
                .apply { isAccessible = true }.newInstance(value)
        }.getOrNull()
    }

    private companion object {
        /** _IOW('E', 0x90, int): evdev's exclusive-grab ioctl. */
        const val EVIOCGRAB = 0x40044590
    }
}

