package com.thepp.tinymacro.shizuku

import android.os.Build
import android.view.InputDevice
import com.thepp.tinymacro.data.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class ProbedTouchscreen(val configuration: TouchConfiguration, val generation: Int,
                                     val initialSlot: Int, val initialAxes: Map<Int, Int>)

/** Fail closed: not every device with ABS_X/Y is a touchscreen or a supported calibration. */
internal object TouchscreenProbe {
    fun discover(input: HiddenInputAccess, recording: Boolean): ProbedTouchscreen {
        val display = input.displayGeometry()
        if (display.rotation !in 0..3) throw IOException("Unsupported display rotation ${display.rotation}")
        val touchDevices = input.devices().filter {
            it.id >= 0 && !it.isVirtual && it.sources and InputDevice.SOURCE_TOUCHSCREEN == InputDevice.SOURCE_TOUCHSCREEN
        }
        val dump = command("/system/bin/dumpsys", "input")
        val readerHeader = Regex("Input Reader State[^\\n]*:")
        val hub = dumpSection(dump, Regex("Event Hub State[^\\n]*:"), readerHeader)
        if (hub.isBlank()) throw IOException("Cannot identify touchscreen: dumpsys input Event Hub layout is unsupported")
        val hubBlocks = splitSections(hub, Regex("(?m)^\\s{2,}(-?\\d+):[^\\n]+$"))
        val reader = dumpSection(dump, readerHeader, Regex("Input Dispatcher State[^\\n]*:"))
        val readerBlocks = splitSections(reader, Regex("(?m)^\\s*Device (-?\\d+):[^\\n]*$"))
        val skipped = mutableListOf<String>()
        val directCandidates = touchDevices.mapNotNull { candidate ->
            val label = "${candidate.id}(${candidate.name})"
            val readerBlock = readerBlocks.firstOrNull { Regex("^\\s*Device ${candidate.id}:").containsMatchIn(it) }
            if (readerBlock == null) { skipped += "$label:no-reader"; return@mapNotNull null }
            val mapper = readerBlock.substringAfter("Touch Input Mapper", "").substringBefore("Last Raw Button State:").substringBefore("Last Raw Touch:")
            if (!mapper.startsWith(" (mode - direct):", true) && !mapper.trimStart().startsWith("(mode - DIRECT):")) {
                skipped += "$label:not-direct"; return@mapNotNull null
            }
            if (Regex("(?m)^\\s*AssociatedDisplay:.*isExternal=true").containsMatchIn(mapper)) {
                skipped += "$label:external-display"; return@mapNotNull null
            }
            // AOSP prints displayId='<uniqueId from touch.displayId IDC>', which is empty for a normal internal touchscreen.
            val associated = Regex("(?m)^\\s*AssociatedDisplay:[^\\n]*$").find(mapper)?.value
            if (associated == null) { skipped += "$label:no-associated-display"; return@mapNotNull null }
            val uniqueDisplayId = Regex("displayId='([^']*)'").find(associated)?.groupValues?.get(1).orEmpty()
            if (uniqueDisplayId.isNotEmpty() && uniqueDisplayId != display.uniqueId) {
                skipped += "$label:not-default-display"; return@mapNotNull null
            }
            val matches = hubBlocks.filter { Regex("(?m)^\\s*Descriptor:\\s*${Regex.escape(candidate.descriptor)}\\s*$").containsMatchIn(it) }
            val node = matches.singleOrNull()?.let { Regex("(?m)^\\s*Path:\\s*(/dev/input/event\\d+)\\s*$").find(it)?.groupValues?.get(1) }
            if (node == null) { skipped += "$label:no-evdev-node(${matches.size})"; return@mapNotNull null }
            val capabilities = runCatching { command("/system/bin/getevent", "-p", node) }.getOrElse {
                skipped += "$label:getevent-err(${it.message?.take(40)})"; return@mapNotNull null
            }
            if (!capabilities.contains("INPUT_PROP_DIRECT") || capabilities.contains("INPUT_PROP_POINTER") || capabilities.contains("INPUT_PROP_SEMI_MT")) {
                skipped += "$label:not-prop-direct"; return@mapNotNull null
            }
            if (!Regex("\\b002f\\*?\\s*:").containsMatchIn(capabilities) || !Regex("\\b0039\\*?\\s*:").containsMatchIn(capabilities)) {
                skipped += "$label:not-type-b"; return@mapNotNull null
            }
            Triple(candidate, matches.single(), Triple(readerBlock, mapper, capabilities))
        }
        if (directCandidates.size != 1) throw IOException("Expected one unambiguous direct touchscreen, found ${directCandidates.size} (skipped: ${skipped.joinToString(", ")}); external/multiple-touchscreen configurations are unsupported")
        val (device, hubBlock, resolved) = directCandidates.single()
        val (readerBlock, mapper, capabilities) = resolved
        if (device.sources and InputDevice.SOURCE_STYLUS == InputDevice.SOURCE_STYLUS || device.sources and 0x8002 == 0x8002) throw IOException("Fused/BT stylus touchscreens require an unsupported calibration profile")
        val node = Regex("(?m)^\\s*Path:\\s*(/dev/input/event\\d+)\\s*$").find(hubBlock)?.groupValues?.get(1)
            ?: throw IOException("Touchscreen evdev path is missing")
        val fusion = Regex("(?m)^\\s*ExternalStylusPresence:\\s*(\\S+)").find(readerBlock)?.groupValues?.get(1)
        if (fusion != null && !fusion.equals("none", ignoreCase = true)) throw IOException("External stylus fusion is unsupported")
        val caps = TouchscreenMetadata.parseCapabilities(node, capabilities)
        if (recording && caps.touchDown) throw IOException("Release all fingers (including the Start button) before starting capture")
        val calibration = TouchscreenMetadata.calibration(mapper, display)
        val axes = caps.axes.associateBy { it.code }
        if (calibration.pressureMode != "none" && (axes[LinuxTouch.PRESSURE]?.max ?: 0) <= 0) throw IOException("Pressure calibration does not match raw touchscreen capabilities")
        if (calibration.orientationMode != "none" && axes[LinuxTouch.ORIENTATION] == null) throw IOException("Orientation calibration has no raw axis")
        if (calibration.sizeMode != "none" && LinuxTouch.TOUCH_MAJOR !in axes && LinuxTouch.WIDTH_MAJOR !in axes) throw IOException("Size calibration has no contact/tool axes")
        if (calibration.distanceMode != "none" && LinuxTouch.DISTANCE !in axes) throw IOException("Distance calibration has no raw axis")
        input.requireIdentityAffine(device.descriptor)
        val configFile = Regex("(?m)^\\s*ConfigurationFile:\\s*(.+)$").find(hubBlock)?.groupValues?.get(1)?.trim().orEmpty()
        // The dump's three-decimal scales are NOT used as exact calibration constants. Custom
        // IDC scales/biases/affine transforms are rejected, and supported defaults are derived
        // from the full-precision integer raw ranges. Keep the evidence for future decoding.
        val fingerprintText = listOf(Build.FINGERPRINT, Build.VERSION.SDK_INT.toString(), device.descriptor, device.name, device.sources.toString(), configFile,
            caps.axes.toString(), calibration.toString(), TouchscreenMetadata.stableMapper(mapper)).joinToString("\n")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(fingerprintText.toByteArray()).joinToString("") { "%02x".format(it) }
        val evidence = "Android=${Build.FINGERPRINT} (SDK ${Build.VERSION.SDK_INT})\ngetevent -p $node\n$capabilities\nInputReader touchscreen mapper\n${TouchscreenMetadata.stableMapper(mapper)}\nConfigurationFile=$configFile"
        if (evidence.toByteArray().size > 110 * 1024) throw IOException("Touchscreen diagnostic metadata exceeds 110 KiB")
        val configuration = TouchConfiguration(display, device.id, device.name, device.descriptor, node,
            InputDevice.SOURCE_TOUCHSCREEN, caps.axes, calibration, fingerprint, evidence)
        return ProbedTouchscreen(configuration, input.generation(device), caps.initialSlot, caps.initialAxes)
    }

    fun checkLive(input: HiddenInputAccess, probed: ProbedTouchscreen) {
        if (input.displayGeometry() != probed.configuration.display) throw IOException("Display geometry/rotation changed during the session; stopped without scaling")
        val device = input.device(probed.configuration.deviceId) ?: throw IOException("Captured touchscreen disconnected")
        if (device.descriptor != probed.configuration.descriptor || input.generation(device) != probed.generation) throw IOException("Input device configuration changed during the session")
        input.requireIdentityAffine(device.descriptor)
    }

    /** Text after the [start] header line up to the next [end] header; header text varies by Android version, e.g. "Input Reader State (Nums of device: 8):". */
    private fun dumpSection(text: String, start: Regex, end: Regex): String {
        val begin = start.find(text) ?: return ""
        val stop = end.find(text, begin.range.last + 1)?.range?.first ?: text.length
        return text.substring(begin.range.last + 1, stop)
    }

    private fun splitSections(text: String, start: Regex): List<String> {
        val offsets = start.findAll(text).map { it.range.first }.toList()
        return offsets.mapIndexed { index, offset -> text.substring(offset, offsets.getOrNull(index + 1) ?: text.length) }
    }

    private fun command(vararg args: String): String {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        val timeout = watchdog.schedule({ process.destroy() }, 5, TimeUnit.SECONDS)
        try {
            val bytes = ByteArrayOutputStream()
            process.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer); if (count < 0) break
                    if (bytes.size() + count > 512 * 1024) throw IOException("${args.first()} diagnostics exceed 512 KiB")
                    bytes.write(buffer, 0, count)
                }
            }
            if (!process.waitFor(1, TimeUnit.SECONDS) || process.exitValue() != 0) throw IOException("${args.joinToString(" ")} failed: ${bytes.toString("UTF-8").take(500)}")
            if (timeout.isDone) throw IOException("Touchscreen discovery timed out")
            return bytes.toString("UTF-8")
        } finally { timeout.cancel(false); watchdog.shutdownNow(); process.destroy() }
    }
}

/** Pure parsing surface used by the source-only JUnit tests. */
object TouchscreenMetadata {
    data class Capabilities(val axes: List<RawAxis>, val initialSlot: Int, val initialAxes: Map<Int, Int>, val touchDown: Boolean)
    fun parseCapabilities(node: String, text: String): Capabilities {
        if (!text.contains(node) || !text.contains("INPUT_PROP_DIRECT") || text.contains("INPUT_PROP_POINTER") || text.contains("INPUT_PROP_SEMI_MT")) {
            throw IOException("$node is not a positively identified direct, distinct-multitouch touchscreen")
        }
        if (text.contains("Can't enable monotonic clock") || text.contains("could not open")) throw IOException("getevent cannot use a readable monotonic touchscreen node: ${text.take(300)}")
        val values = linkedMapOf<Int, Int>()
        val axes = AXIS.findAll(text).map { match ->
            val code = match.groupValues[1].toInt(16)
            values[code] = match.groupValues[2].toInt()
            RawAxis(code, match.groupValues[3].toInt(), match.groupValues[4].toInt(), match.groupValues[6].toInt(), match.groupValues[5].toInt(), match.groupValues[7].toInt())
        }.sortedBy { it.code }.toList()
        // The capture stream rejects duplicate or inverted axes; refuse them here so the probe names the axis instead.
        axes.groupBy { it.code }.filterValues { it.size > 1 }.keys.firstOrNull()?.let { code ->
            throw IOException("getevent reported duplicate raw axis 0x${code.toString(16).padStart(4, '0')}; stopped without recording")
        }
        // Samsung drivers report unsigned-wrapped negative ranges on metadata-only axes (real dumps:
        // ABS_MT_ORIENTATION min 65239, max 127; ABS_MT_TOOL_X max -1), so refuse inversions only on
        // the contact-size axes the parser divides by; X/Y inversions are already refused above.
        listOf(LinuxTouch.TOUCH_MAJOR, LinuxTouch.TOUCH_MINOR, LinuxTouch.WIDTH_MAJOR, LinuxTouch.WIDTH_MINOR).forEach { code ->
            axes.firstOrNull { it.code == code && it.max < it.min }?.let { axis ->
                throw IOException("getevent reported an inverted raw axis 0x${axis.code.toString(16).padStart(4, '0')} (min ${axis.min}, max ${axis.max}) used for touch size; stopped without recording")
            }
        }
        val byCode = axes.associateBy { it.code }
        val slot = byCode[LinuxTouch.SLOT] ?: throw IOException("Type-A/single-touch protocol is unsupported (ABS_MT_SLOT missing)")
        if (slot.min != 0 || slot.max !in 1..31) throw IOException("Unsupported Type-B slot range ${slot.min}..${slot.max}")
        if (LinuxTouch.TRACKING !in byCode) throw IOException("Type-B tracking IDs are missing")
        listOf(LinuxTouch.X, LinuxTouch.Y).forEach {
            val axis = byCode[it] ?: throw IOException("Type-B X/Y axis is missing")
            if (axis.max <= axis.min || axis.max.toLong() - axis.min > Int.MAX_VALUE) throw IOException("Invalid touchscreen coordinate calibration")
        }
        return Capabilities(axes, values[LinuxTouch.SLOT] ?: 0, values, Regex("\\b014a\\*").containsMatchIn(text))
    }

    fun calibration(mapper: String, display: DisplayGeometry): TouchCalibration {
        fun value(key: String): String? = Regex("(?m)^\\s*${Regex.escape(key)}:\\s*([^\\n]+)").find(mapper)?.groupValues?.get(1)?.trim()
        fun required(key: String): String = value(key) ?: throw IOException("Unsupported InputReader dump: $key is missing")
        if (!mapper.startsWith(" (mode - direct):", true) && !mapper.trimStart().startsWith("(mode - DIRECT):")) throw IOException("Touchscreen InputReader is not in DIRECT mode")
        if (required("OrientationAware") != "true") throw IOException("Non-orientation-aware touchscreen calibration is unsupported")
        if (value("AssociatedDisplay")?.contains("isExternal=true") == true) throw IOException("External touchscreen calibration/timestamp smoothing is unsupported")
        val affine = listOf("X scale" to "1.000", "X ymix" to "0.000", "X offset" to "0.000", "Y xmix" to "0.000", "Y scale" to "1.000", "Y offset" to "0.000")
        affine.forEach { (key, expected) -> if (required(key).toFloatOrNull() != expected.toFloat()) throw IOException("Custom affine touch calibration is unsupported ($key)") }
        // AOSP reports SurfaceWidth/SurfaceHeight in the natural (unrotated) orientation, so odd rotations swap the display size.
        val quarterTurn = display.rotation % 2 == 1
        val naturalWidth = if (quarterTurn) display.height else display.width
        val naturalHeight = if (quarterTurn) display.width else display.height
        val surfaceWidth = value("SurfaceWidth")?.removeSuffix("px")?.toIntOrNull()
        val surfaceHeight = value("SurfaceHeight")?.removeSuffix("px")?.toIntOrNull()
        val bounds = value("DisplayBounds")?.split('x')?.map { it.toIntOrNull() }
        val surfaceMatches = surfaceWidth == naturalWidth && surfaceHeight == naturalHeight
        val boundsMatch = bounds?.size == 2 && bounds[0] == display.width && bounds[1] == display.height ||
            bounds?.size == 2 && bounds[0] == naturalWidth && bounds[1] == naturalHeight
        if (!(surfaceMatches || (surfaceWidth == null && surfaceHeight == null && boundsMatch))) {
            throw IOException("Touchscreen surface does not match the real display; cropped/folded/overridden geometry is unsupported")
        }
        // AOSP computes SurfaceOrientation = viewport rotation + touch.orientation mount (mod 4), or 0 for per-window input rotation.
        // The mapping assumes surface == display rotation, so any other value is refused rather than guessed.
        val surfaceRotation = value("SurfaceOrientation")?.removeSuffix("deg")?.trim()?.toIntOrNull()?.let { if (it >= 90) it / 90 else it }
        if (surfaceRotation != null && surfaceRotation != display.rotation) throw IOException("Touchscreen surface rotation $surfaceRotation does not match display rotation ${display.rotation} (touch mount offset or per-window input rotation); stopped without mapping")
        // Both old and new AOSP dumps include their viewport. Refuse partial viewport mappings.
        val logical = Regex("logicalFrame=\\[\\s*0,\\s*0,\\s*${display.width},\\s*${display.height}]")
        val physical = Regex("physicalFrame=\\[\\s*0,\\s*0,\\s*${display.width},\\s*${display.height}]")
        if (!logical.containsMatchIn(mapper) || !physical.containsMatchIn(mapper) || !Regex("displayId=0(?:,|\\s)").containsMatchIn(mapper)) throw IOException("Cannot verify an uncropped default-display touchscreen viewport")
        val size = required("touch.size.calibration").lowercase(Locale.ROOT)
        val pressure = required("touch.pressure.calibration").lowercase(Locale.ROOT)
        val orientation = required("touch.orientation.calibration").lowercase(Locale.ROOT)
        val distance = required("touch.distance.calibration").lowercase(Locale.ROOT)
        if (size !in listOf("none", "geometric", "diameter", "box", "area") || pressure !in listOf("none", "physical", "amplitude") ||
            orientation !in listOf("none", "interpolated") || distance !in listOf("none", "scaled")) throw IOException("Unsupported touchscreen pressure/size/orientation/distance calibration")
        listOf("touch.size.scale", "touch.size.bias", "touch.pressure.scale", "touch.distance.scale").forEach { key ->
            if (value(key) != null) throw IOException("Explicit $key is unsupported; rounded dump constants are not safe calibration values")
        }
        if (value("HaveTilt") == "true") throw IOException("Tilt/stylus fusion calibration is unsupported")
        if (value("ExternalStylusPresence")?.let { it != "NONE" && it != "none" } == true) throw IOException("External stylus fusion is unsupported")
        return TouchCalibration(size, pressure, orientation, distance, value("touch.size.isSummed") == "true")
    }

    fun stableMapper(mapper: String): String = mapper.lineSequence().filterNot {
        it.contains("Last ") || it.contains("Generation:") || it.contains("Raw Touch: pointerCount")
    }.joinToString("\n")
    private val AXIS = Regex("\\b([0-9a-fA-F]{4})\\*?\\s*:\\s*value\\s+(-?\\d+),\\s*min\\s+(-?\\d+),\\s*max\\s+(-?\\d+),\\s*fuzz\\s+(-?\\d+),\\s*flat\\s+(-?\\d+),\\s*resolution\\s+(-?\\d+)")
}
