package com.thepp.tinymacro.shizuku

import android.os.Build
import android.view.MotionEvent
import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * MotionEvent.obtain's public timestamps are milliseconds. Use the exact AOSP nanosecond path for
 * each supported API range: API 26-28 expose only the old native initializer, API 29 exposes the
 * display/classification native initializer, and API 30-35 expose the Java wrapper that also
 * updates cursor state. Unknown API/signature combinations fail instead of losing precision.
 */
internal class NanosMotionFactory {
    private enum class Mode { OLD_NATIVE, DISPLAY_NATIVE, JAVA_WRAPPER }

    private val mode: Mode
    private val initializer: Method?
    private val nativeInitializer: Method?
    private val nativePointer: Field?

    init {
        when (Build.VERSION.SDK_INT) {
            in 26..28 -> {
                mode = Mode.OLD_NATIVE
                initializer = null
                nativeInitializer = exactMethod("nativeInitialize", OLD_NATIVE_TYPES, Long::class.javaPrimitiveType!!, static = true, native = true)
                nativePointer = nativePointerField()
            }
            29 -> {
                mode = Mode.DISPLAY_NATIVE
                initializer = null
                nativeInitializer = exactMethod("nativeInitialize", DISPLAY_NATIVE_TYPES, Long::class.javaPrimitiveType!!, static = true, native = true)
                nativePointer = nativePointerField()
            }
            in 30..35 -> {
                mode = Mode.JAVA_WRAPPER
                initializer = exactMethod("initialize", JAVA_INITIALIZER_TYPES, Boolean::class.javaPrimitiveType!!, static = false, native = false)
                // Verify the native contract used by the Java wrapper as well. The wrapper is
                // used for its cursor update, but a vendor-side native layout change must still
                // fail closed rather than be treated as a valid timing path.
                exactMethod("nativeInitialize", DISPLAY_NATIVE_TYPES, Long::class.javaPrimitiveType!!, static = true, native = true)
                nativeInitializer = null
                nativePointer = null
            }
            else -> throw IOException("Unsupported MotionEvent API level ${Build.VERSION.SDK_INT}")
        }
    }

    fun obtain(down: Long, event: Long, action: Int, properties: Array<MotionEvent.PointerProperties>,
               coords: Array<MotionEvent.PointerCoords>, meta: Int, buttons: Int,
               xPrecision: Float, yPrecision: Float, device: Int, source: Int, display: Int, flags: Int): MotionEvent {
        if (mode == Mode.OLD_NATIVE && display != 0) throw IOException("This MotionEvent API only supports the default display")
        val motion = MotionEvent.obtain(down / 1_000_000, event / 1_000_000, action, properties.size,
            properties, coords, meta, buttons, xPrecision, yPrecision, device, 0, source, flags)
            ?: throw IOException("Could not allocate MotionEvent")
        try {
            when (mode) {
                Mode.JAVA_WRAPPER -> initializeWithJavaWrapper(motion, down, event, action, properties,
                    coords, meta, buttons, xPrecision, yPrecision, device, source, display, flags)
                Mode.OLD_NATIVE, Mode.DISPLAY_NATIVE -> initializeWithNative(motion, down, event,
                    action, properties, coords, meta, buttons, xPrecision, yPrecision, device, source,
                    display, flags)
            }
            return motion
        } catch (error: Throwable) {
            motion.recycle()
            val cause = if (error is InvocationTargetException) error.targetException else error
            throw IOException("Nanosecond touch initialization failed: ${cause.message ?: cause.javaClass.simpleName}", cause)
        }
    }

    private fun initializeWithJavaWrapper(motion: MotionEvent, down: Long, event: Long, action: Int,
                                          properties: Array<MotionEvent.PointerProperties>,
                                          coords: Array<MotionEvent.PointerCoords>, meta: Int,
                                          buttons: Int, xPrecision: Float, yPrecision: Float,
                                          device: Int, source: Int, display: Int, flags: Int) {
        val result = initializer!!.invoke(motion, device, source, display, action, flags, 0, meta,
            buttons, 0, 0f, 0f, xPrecision, yPrecision, down, event, properties.size, properties, coords)
        if (result !is Boolean || !result) throw IOException("Could not initialize nanosecond MotionEvent")
    }

    private fun initializeWithNative(motion: MotionEvent, down: Long, event: Long, action: Int,
                                     properties: Array<MotionEvent.PointerProperties>,
                                     coords: Array<MotionEvent.PointerCoords>, meta: Int,
                                     buttons: Int, xPrecision: Float, yPrecision: Float,
                                     device: Int, source: Int, display: Int, flags: Int) {
        val pointer = nativePointer!!.getLong(motion)
        val args = if (mode == Mode.OLD_NATIVE) {
            arrayOf<Any>(pointer, device, source, action, flags, 0, meta, buttons,
                0f, 0f, xPrecision, yPrecision, down, event, properties.size, properties, coords)
        } else {
            arrayOf<Any>(pointer, device, source, display, action, flags, 0, meta, buttons, 0,
                0f, 0f, xPrecision, yPrecision, down, event, properties.size, properties, coords)
        }
        val newPointer = nativeInitializer!!.invoke(null, *args) as? Long
            ?: throw IOException("MotionEvent native initializer returned an invalid pointer")
        if (newPointer == 0L) throw IOException("Could not initialize nanosecond MotionEvent")
        // AOSP nativeInitialize reuses and returns the existing object when the pointer is valid.
        // Keep the field unchanged on a zero return so recycle() retains ownership on API 26-29.
        nativePointer.setLong(motion, newPointer)
    }

    private fun nativePointerField(): Field = MotionEvent::class.java.getDeclaredField("mNativePtr").apply {
        if (type != Long::class.javaPrimitiveType) throw IOException("Unsupported MotionEvent native pointer representation")
        isAccessible = true
    }

    private fun exactMethod(name: String, parameterTypes: Array<Class<*>>, returnType: Class<*>,
                            static: Boolean, native: Boolean): Method = try {
        MotionEvent::class.java.getDeclaredMethod(name, *parameterTypes).also { method ->
            if (method.returnType != returnType || Modifier.isStatic(method.modifiers) != static ||
                Modifier.isNative(method.modifiers) != native) {
                throw IOException("Unexpected MotionEvent.$name signature")
            }
            method.isAccessible = true
        }
    } catch (error: Throwable) {
        if (error is IOException) throw error
        throw IOException("Required MotionEvent.$name signature is unavailable", error)
    }

    private companion object {
        val INT = Int::class.javaPrimitiveType!!
        val LONG = Long::class.javaPrimitiveType!!
        val FLOAT = Float::class.javaPrimitiveType!!
        val POINTER_PROPERTIES = Array<MotionEvent.PointerProperties>::class.java
        val POINTER_COORDS = Array<MotionEvent.PointerCoords>::class.java

        val OLD_NATIVE_TYPES = arrayOf<Class<*>>(
            LONG, INT, INT, INT, INT, INT, INT, INT,
            FLOAT, FLOAT, FLOAT, FLOAT, LONG, LONG, INT, POINTER_PROPERTIES, POINTER_COORDS)
        val DISPLAY_NATIVE_TYPES = arrayOf<Class<*>>(
            LONG, INT, INT, INT, INT, INT, INT, INT, INT, INT,
            FLOAT, FLOAT, FLOAT, FLOAT, LONG, LONG, INT, POINTER_PROPERTIES, POINTER_COORDS)
        val JAVA_INITIALIZER_TYPES = DISPLAY_NATIVE_TYPES.copyOfRange(1, DISPLAY_NATIVE_TYPES.size)
    }
}
