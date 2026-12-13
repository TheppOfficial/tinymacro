package com.thepp.tinymacro.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.os.BatteryManager
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.thepp.tinymacro.R
import com.thepp.tinymacro.data.LoopMode
import com.thepp.tinymacro.engine.MacroEngine
import java.util.Locale
import kotlin.math.roundToInt
import android.graphics.Color
import android.graphics.drawable.LayerDrawable

/** Disposable windows owned exclusively by MacroRuntimeService, never by the launcher Activity. */
class OverlayController(
    sourceContext: Context,
    private val engine: MacroEngine,
    private val onClose: () -> Unit,
) : MacroEngine.Listener {
    private enum class Orientation { VERTICAL, HORIZONTAL }

    private val context = FloatingUi.overlayThemed(sourceContext)
    private val manager = requireNotNull(context.getSystemService(WindowManager::class.java))
    private val displays = requireNotNull(context.getSystemService(DisplayManager::class.java))
    private val preferences = context.getSharedPreferences("floating_ui", Context.MODE_PRIVATE)
    private var orientation = if (preferences.getString("orientation", "VERTICAL") == "HORIZONTAL")
        Orientation.HORIZONTAL else Orientation.VERTICAL
    private var opacity = preferences.getInt("opacity_percent", 100).coerceIn(20, 100)
    private var xFraction = preferences.getFloat("x_fraction", 0.06f).coerceIn(0f, 1f)
    private var yFraction = preferences.getFloat("y_fraction", 0.16f).coerceIn(0f, 1f)
    private var root: ScrollView? = null
    private var content: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var shield: LinearLayout? = null
    private var shieldParams: WindowManager.LayoutParams? = null
    private var shieldMode = ""
    private var hud: LinearLayout? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var blockingSent = false
    private var batteryLabel: TextView? = null
    private var brightnessLabel: TextView? = null
    // 0 means BRIGHTNESS_OVERRIDE_NONE (system brightness); 1..100 is a window brightness override.
    private var brightnessPercent = preferences.getInt("screen_brightness_percent", 0).coerceIn(0, 100)
    private var name: TextView? = null
    private var idleStatus: TextView? = null
    private var timer: TextView? = null
    private var pause: Button? = null
    private var play: Button? = null
    private var record: Button? = null
    private var snapshot = engine.snapshot()
    private var renderedState: MacroEngine.State? = null
    private var destroyed = false
    private var displayListenerRegistered = false
    private var displayGeometryKey = ""
    private var lastCaptureBounds: Rect? = null
    private var shieldGeometryKey = ""
    // Playback keeps its shield only when the user enables it; the recording shield is mandatory.
    private var shieldEnabled = preferences.getBoolean("safety_overlay", false)
    private var dialog: FloatingDialog? = null
    private var dialogKind = ""
    private var errorText: TextView? = null
    private val errorMessages = linkedSetOf<String>()
    private var errorVersion = 0L
    private var touchX = 0f
    private var touchY = 0f
    private var dragX = 0
    private var dragY = 0
    private var dragging = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) { root?.post { this@OverlayController.onDisplayChanged() } }
        override fun onDisplayChanged(displayId: Int) { root?.post { this@OverlayController.onDisplayChanged() } }
    }

    init {
        engine.addListener(this)
    }

    fun show(): Boolean {
        if (destroyed || !Settings.canDrawOverlays(context)) return false
        if (root != null) {
            onDisplayChanged()
            return true
        }
        val panel = object : ScrollView(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                // Before a child can start/pause/stop an operation, tell capture this is a control gesture.
                if (event.actionMasked == MotionEvent.ACTION_DOWN) engine.controlTouchStarted(event.eventTime)
                return super.dispatchTouchEvent(event)
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maximum = (FloatingUi.safeDisplay(context).height() - dp(16)).coerceAtLeast(dp(80))
                val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maximum
                    else minOf(maximum, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = false
            background = FloatingUi.background(context)
            clipToOutline = true
            elevation = dp(8).toFloat()
        }
        val body = FloatingUi.column(context).apply { setPadding(dp(9), dp(10), dp(9), dp(12)) }
        panel.addView(body, FloatingUi.matchWrap())
        val layout = WindowManager.LayoutParams(
            dashboardWidth(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            alpha = dashboardAlpha()
            screenBrightness = brightnessValue()
            val safe = FloatingUi.safeDisplay(context)
            x = safe.left + dp(12)
            y = safe.top + dp(36)
        }
        root = panel
        content = body
        params = layout
        createShieldWindow() // Both windows are added before the panel, so the dashboard layers above them.
        createHudWindow()
        render(snapshot, force = true)
        return try {
            manager.addView(panel, layout)
            panel.viewTreeObserver.addOnGlobalLayoutListener {
                applyGeometry()
                updateCaptureBounds()
            }
            displays.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            displayListenerRegistered = true
            panel.post { applyGeometry(force = true); updateCaptureBounds() }
            true
        } catch (_: Exception) {
            runCatching { manager.removeViewImmediate(panel) }
            root = null
            content = null
            params = null
            removeShieldWindows()
            engine.updateOverlayBounds(0, 0, 0, 0)
            false
        }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        engine.removeListener(this)
        if (displayListenerRegistered) displays.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
        dismissDialog()
        savePosition()
        root?.let { runCatching { manager.removeViewImmediate(it) } }
        root = null
        content = null
        params = null
        removeShieldWindows()
        engine.updateOverlayBounds(0, 0, 0, 0)
    }

    /** Removes the shield and its bottom control bar. Both are separate windows, so both go. */
    private fun removeShieldWindows() {
        hud?.let { runCatching { manager.removeViewImmediate(it) } }
        hud = null
        hudParams = null
        batteryLabel = null
        brightnessLabel = null
        shield?.let { runCatching { manager.removeViewImmediate(it) } }
        shield = null
        shieldParams = null
        shieldMode = ""
        shieldGeometryKey = ""
        blockingSent = false
    }

    fun onDisplayChanged() {
        if (destroyed) return
        dialog?.fitWindow()
        params?.width = dashboardWidth()
        updatePanelLayout()
        root?.requestLayout()
        if (shieldMode.isNotEmpty()) { applyShieldGeometry(); applyHudGeometry() }
        root?.post { applyGeometry(force = true); updateCaptureBounds() }
    }

    override fun onEngineSnapshot(snapshot: MacroEngine.Snapshot) {
        if (destroyed) return
        // The service may stop/release during the same listener dispatch (e.g. binder death).
        // Do not let a stale, reentrant snapshot resurrect active controls after that stop.
        val current = engine.snapshot()
        this.snapshot = current
        if (current.state != MacroEngine.State.IDLE && dialogKind != "error" && dialog != null) dismissDialog()
        render(current)
    }

    override fun onEngineMessage(message: String, isError: Boolean) {
        if (isError || message.contains("partial", ignoreCase = true)) reportError(message)
    }

    fun reportError(message: String) {
        if (destroyed || root == null || message.isBlank()) return
        errorVersion++
        if (dialogKind == "error" && dialog?.isShowing == true) {
            if (errorMessages.size < 8) errorMessages.add(message)
            errorText?.text = errorMessages.joinToString("\n\n")
            return
        }
        val popup = newDialog("error", context.getString(R.string.macro_error_title))
        errorMessages.clear()
        errorMessages.add(message)
        errorText = popup.message(message)
        popup.action(context.getString(android.R.string.ok), prominent = true) { dismissDialog() }
        present(popup)
    }

    private fun render(current: MacroEngine.Snapshot, force: Boolean = false) {
        val body = content ?: return
        if (force || renderedState != current.state) {
            renderedState = current.state
            body.removeAllViews()
            name = null
            idleStatus = null
            timer = null
            pause = null
            play = null
            record = null
            if (current.state == MacroEngine.State.IDLE) buildIdle(body) else buildActive(body)
            params?.width = dashboardWidth()
            updatePanelLayout()
        }
        name?.text = current.selected?.name ?: context.getString(R.string.no_script_selected)
        idleStatus?.text = idleStatusText(current)
        val shellReady = current.shizukuAvailable && current.shizukuPermission && current.shellReady
        play?.isEnabled = shellReady
        record?.isEnabled = shellReady
        play?.alpha = if (shellReady) 1f else 0.5f
        record?.alpha = if (shellReady) 1f else 0.5f
        timer?.text = when {
            current.state == MacroEngine.State.RECORDING && current.capturing -> context.getString(R.string.starting_label)
            current.state == MacroEngine.State.RECORDING -> context.getString(R.string.record_timer_format, duration(current.elapsedMs))
            current.state == MacroEngine.State.PLAYING -> context.getString(R.string.play_timer_format, duration(current.elapsedMs),
                current.maxDurationMs?.let(::duration) ?: "∞")
            else -> ""
        }
        if (current.paused) {
            ((pause?.background as? LayerDrawable)?.getDrawable(0) as? LayerDrawable)?.setDrawable(1, context.getDrawable(R.drawable.ic_resume)!!)
        } else {
            ((pause?.background as? LayerDrawable)?.getDrawable(0) as? LayerDrawable)?.setDrawable(1, context.getDrawable(R.drawable.ic_pause)!!)
        }
        updateShield(current)
        updateBatteryLabels()
        root?.post { applyGeometry(); updateCaptureBounds() }
    }

    /** The recording shield is mandatory until capture begins; the playback shield is optional. */
    private fun updateShield(current: MacroEngine.Snapshot) {
        val mode = when {
            current.state == MacroEngine.State.RECORDING && current.capturing -> "record"
            current.state == MacroEngine.State.PLAYING && shieldEnabled -> "play"
            else -> ""
        }
        setShield(mode)
        syncPlaybackBlocking(mode == "play")
        if (shieldMode.isNotEmpty()) {
            applyShieldGeometry()
            // Synchronous: the shell must already know the shield's full-screen bounds when capture starts.
            updateCaptureBounds()
        }
    }

    private fun batteryPercent(): Int = runCatching {
        requireNotNull(context.getSystemService(BatteryManager::class.java))
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)

    private fun updateBatteryLabels() {
        val percent = batteryPercent()
        val text = if (percent < 0) "Battery —" else context.getString(R.string.battery_format, percent)
        batteryLabel?.text = text
        brightnessLabel?.text = if (brightnessPercent == 0) context.getString(R.string.brightness_system)
            else context.getString(R.string.brightness_format, brightnessPercent)
    }

    private fun brightnessValue(): Float = if (brightnessPercent == 0)
        WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else brightnessPercent / 100f

    /** Per-window override; both windows are set because the topmost window's value wins. */
    private fun applyBrightness() {
        val value = brightnessValue()
        shieldParams?.let { it.screenBrightness = value; shield?.let { view ->
            runCatching { manager.updateViewLayout(view, it) } } }
        hudParams?.let { it.screenBrightness = value; hud?.let { view ->
            runCatching { manager.updateViewLayout(view, it) } } }
        params?.let { it.screenBrightness = value; root?.let { view ->
            runCatching { manager.updateViewLayout(view, it) } } }
        updateBatteryLabels()
    }

    private fun idleStatusText(current: MacroEngine.Snapshot): String {
        val shellReady = current.shizukuAvailable && current.shizukuPermission && current.shellReady
        if (shellReady) return current.detail.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.shell_status_ready)
        val readiness = when {
            !current.shizukuAvailable -> context.getString(R.string.shell_status_waiting_for_shizuku)
            !current.shizukuPermission -> context.getString(R.string.shell_status_waiting_for_permission)
            else -> context.getString(R.string.shell_status_preparing)
        }
        return current.detail.takeIf { it.isNotBlank() }?.let {
            context.getString(R.string.shell_status_detail_format, it, readiness)
        } ?: readiness
    }

    private fun buildIdle(body: LinearLayout) {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, 0, dp(8))
            setOnTouchListener(::onHeaderTouch)
            contentDescription = context.getString(R.string.drag_dashboard)
        }
        val labels = FloatingUi.column(context).apply { setOnTouchListener(::onHeaderTouch) }
        labels.addView(FloatingUi.text(context, context.getString(R.string.app_name), 15f).apply {
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(4, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setOnTouchListener(::onHeaderTouch)
        }, FloatingUi.matchWrap())
        name = FloatingUi.text(context, "", 12f, FloatingUi.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnTouchListener(::onHeaderTouch)
        }.also { labels.addView(it, FloatingUi.matchWrap()) }
        header.addView(labels, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(FloatingUi.iconButton(context, R.drawable.ic_close, action = onClose).apply {
            textSize = 24f
            contentDescription = context.getString(R.string.close)
            tooltipText = context.getString(R.string.close)
        }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { leftMargin = dp(4) })
        body.addView(header, FloatingUi.matchWrap())
        idleStatus = FloatingUi.text(context, "", 11f, FloatingUi.MUTED).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), 0, dp(2), dp(6))
        }.also { body.addView(it, FloatingUi.matchWrap()) }
        val controls = controlRow(body)
        play = FloatingUi.iconButton(context, R.drawable.ic_play, true, Color.GREEN.toInt()) {
            if (engine.snapshot().selected == null) showScripts(context.getString(R.string.select_before_play))
            else runBoolean(context.getString(R.string.play_failed)) { engine.setTouchBlocking(shieldEnabled); engine.play() }
        }.also { addControl(controls, it, 0) }
        record = FloatingUi.iconButton(context, R.drawable.ic_circle, false, Color.RED.toInt()) { recordSelected() }
            .also { addControl(controls, it, 1) }
        addControl(controls, FloatingUi.iconButton(context, R.drawable.ic_code_xml) { showScripts() }, 2)
        addControl(controls, FloatingUi.iconButton(context, R.drawable.ic_settings) { showSettings() }, 3)
    }

    private fun buildActive(body: LinearLayout) {
        // No idle controls, settings, selection, or close cross while an operation is active.
        timer = FloatingUi.text(context, "", 19f,
            if (snapshot.state == MacroEngine.State.RECORDING) FloatingUi.DANGER else FloatingUi.ACCENT).apply {
            setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(5, 19, 1, TypedValue.COMPLEX_UNIT_SP)
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(12))
            setOnTouchListener(::onHeaderTouch)
            contentDescription = context.getString(R.string.drag_dashboard)
        }.also { body.addView(it, FloatingUi.matchWrap()) }
        val controls = controlRow(body)
        pause = FloatingUi.iconButton(context, R.drawable.ic_pause, prominent = true) {
            runCatching { engine.togglePause() }.onFailure { reportError(errorMessage(it)) }
        }.also { addControl(controls, it, 0) }
        addControl(controls, FloatingUi.iconButton(context, R.drawable.ic_stop, destructive = true) {
            runCatching {
                when (engine.snapshot().state) {
                    MacroEngine.State.RECORDING -> engine.stopRecording()
                    MacroEngine.State.PLAYING -> engine.stopPlayback()
                    MacroEngine.State.IDLE -> Unit
                }
            }.onFailure { reportError(errorMessage(it)) }
        }.apply {
            contentDescription = context.getString(if (snapshot.state == MacroEngine.State.RECORDING)
                R.string.stop_record else R.string.stop_playback)
        }, 1)
    }

    private fun controlRow(body: LinearLayout): LinearLayout = LinearLayout(context).apply {
        orientation = if (this@OverlayController.orientation == Orientation.VERTICAL) LinearLayout.VERTICAL
            else LinearLayout.HORIZONTAL
        body.addView(this, FloatingUi.matchWrap())
    }

    private fun addControl(row: LinearLayout, button: Button, index: Int) {
        val horizontal = orientation == Orientation.HORIZONTAL
        val height = if (horizontal && snapshot.state == MacroEngine.State.IDLE) dp(40) else dp(24)
        val layout = if (horizontal) LinearLayout.LayoutParams(0, height, 1f).apply {
            if (index > 0) leftMargin = dp(6)
        } else LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height).apply {
            if (index > 0) topMargin = dp(6)
        }
        row.addView(button, layout)
    }

    private fun recordSelected() {
        val selected = engine.snapshot().selected
        if (selected == null) {
            showScripts(context.getString(R.string.select_before_record))
            return
        }
        if (selected.eventCount == 0 && selected.durationNanos == 0L) {
            runBoolean(context.getString(R.string.record_failed)) { engine.startRecording() }
            return
        }
        val popup = newDialog("overwrite", context.getString(R.string.record_overwrite_title))
        popup.message(context.getString(R.string.record_overwrite_message, selected.name))
        popup.action(context.getString(R.string.overwrite_and_record), destructive = true) {
            dismissDialog()
            if (engine.snapshot().selected?.id != selected.id) reportError(context.getString(R.string.selection_changed))
            else runBoolean(context.getString(R.string.record_failed)) { engine.startRecording() }
        }
        popup.action(context.getString(android.R.string.cancel)) { dismissDialog() }
        present(popup)
    }

    private fun showScripts(hint: String = context.getString(R.string.script_selection_hint)) {
        if (engine.snapshot().state != MacroEngine.State.IDLE) return
        val popup = newDialog("scripts", context.getString(R.string.select_script))
        popup.message(hint)
        popup.action(context.getString(R.string.create_script), prominent = true) { showNameDialog(null, "") }
        val scripts = engine.scripts()
        if (scripts.isEmpty()) popup.message(context.getString(R.string.no_scripts))
        val selectedId = engine.snapshot().selected?.id
        scripts.forEach { script ->
            val row = FloatingUi.column(popup.context).apply {
                background = FloatingUi.background(context,
                    if (script.id == selectedId) 0xff263955.toInt() else FloatingUi.RAISED, 12)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.select_script_named, script.name)
                setOnClickListener {
                    val before = errorVersion
                    runCatching { engine.selectScript(script.id) }.onFailure { reportError(errorMessage(it)) }
                    if (errorVersion == before) {
                        if (engine.snapshot().selected?.id == script.id) dismissDialog()
                        else reportError(context.getString(R.string.script_missing))
                    }
                }
            }
            row.addView(FloatingUi.text(popup.context, script.name, 15f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, FloatingUi.matchWrap())
            row.addView(FloatingUi.text(popup.context,
                context.getString(R.string.script_details_format, script.eventCount,
                    duration(script.durationNanos / 1_000_000L),
                    if (script.partial) context.getString(R.string.partial_script_suffix) else ""),
                12f, FloatingUi.MUTED), FloatingUi.matchWrap())
            popup.add(row)
        }
        if (selectedId != null) {
            popup.action(context.getString(R.string.rename_selected)) {
                engine.snapshot().selected?.let { showNameDialog(it.id, it.name) }
            }
            popup.action(context.getString(R.string.delete_selected), destructive = true) {
                engine.snapshot().selected?.let { confirmDelete(it.id, it.name) }
            }
        }
        popup.action(context.getString(android.R.string.cancel)) { dismissDialog() }
        present(popup)
    }

    private fun showNameDialog(scriptId: String?, initialName: String) {
        val popup = newDialog("name", context.getString(if (scriptId == null) R.string.create_script else R.string.rename_selected))
        popup.message(context.getString(R.string.script_name_rules))
        val input = FloatingUi.input(popup.context, initialName).apply {
            hint = context.getString(R.string.script_name_hint)
            // Allow an extra character so validation, rather than silent truncation, explains the limit.
            filters = arrayOf(InputFilter.LengthFilter(81))
        }
        popup.add(input)
        popup.action(context.getString(if (scriptId == null) R.string.create else R.string.save), prominent = true) {
            val value = input.text.toString().trim()
            val validation = when {
                value.isBlank() -> R.string.script_name_empty
                value.length > 80 -> R.string.script_name_too_long
                value.any { it.isISOControl() } -> R.string.script_name_control_characters
                else -> null
            }
            if (validation != null) {
                input.error = context.getString(validation)
                input.requestFocus()
            } else {
                val collision = engine.scripts().firstOrNull { it.id != scriptId && it.name.equals(value, ignoreCase = true) }
                if (collision != null) showDuplicateDialog(scriptId, value, collision.id)
                else commitName(scriptId, value, null)
            }
        }
        popup.action(context.getString(android.R.string.cancel)) { dismissDialog() }
        present(popup, input)
    }

    private fun showDuplicateDialog(scriptId: String?, value: String, replaceId: String) {
        val popup = newDialog("duplicate", context.getString(R.string.duplicate_script_title))
        popup.message(context.getString(R.string.duplicate_script_message, value))
        popup.action(context.getString(R.string.replace), destructive = true) {
            val confirmation = newDialog("replace", context.getString(R.string.replace_script_title))
            confirmation.message(context.getString(R.string.replace_script_message, value))
            confirmation.action(context.getString(R.string.confirm_replace), destructive = true) {
                commitName(scriptId, value, replaceId)
            }
            confirmation.action(context.getString(android.R.string.cancel)) { dismissDialog() }
            present(confirmation)
        }
        popup.action(context.getString(R.string.choose_another), prominent = true) { showNameDialog(scriptId, value) }
        popup.action(context.getString(android.R.string.cancel)) { dismissDialog() }
        present(popup)
    }

    private fun commitName(scriptId: String?, value: String, replaceId: String?) {
        if (engine.snapshot().state != MacroEngine.State.IDLE) return
        if (scriptId != null && engine.scripts().none { it.id == scriptId }) {
            reportError(context.getString(R.string.script_missing))
            return
        }
        if (scriptId == null) {
            runCatching {
                val created = engine.createScript(value, replaceId)
                engine.selectScript(created.id)
            }.onSuccess { showScripts(context.getString(R.string.script_created_hint)) }
                .onFailure { reportError(errorMessage(it)) }
        } else if (runBoolean(context.getString(R.string.rename_failed)) { engine.renameScript(scriptId, value, replaceId) }) {
            showScripts()
        }
    }

    private fun confirmDelete(id: String, name: String) {
        val popup = newDialog("delete", context.getString(R.string.delete_selected))
        popup.message(context.getString(R.string.delete_confirm_format, name))
        popup.action(context.getString(R.string.delete), destructive = true) {
            if (runBoolean(context.getString(R.string.delete_failed)) { engine.deleteScript(id) }) {
                // Read the engine's new selection; never keep a cached reference to the deleted script.
                showScripts()
            }
        }
        popup.action(context.getString(android.R.string.cancel)) { dismissDialog() }
        present(popup)
    }

    private fun showSettings() {
        if (engine.snapshot().state != MacroEngine.State.IDLE) return
        val saved = engine.snapshot()
        val popup = newDialog("settings", context.getString(R.string.floating_ui_settings))
        popup.message(context.getString(R.string.orientation_title))
        val orientationGroup = RadioGroup(popup.context).apply { orientation = RadioGroup.HORIZONTAL }
        val vertical = radio(popup.context, context.getString(R.string.vertical))
        val horizontal = radio(popup.context, context.getString(R.string.horizontal))
        orientationGroup.addView(vertical)
        orientationGroup.addView(horizontal)
        orientationGroup.check(if (orientation == Orientation.VERTICAL) vertical.id else horizontal.id)
        popup.add(orientationGroup, 0)
        val shieldToggle = CheckBox(popup.context).apply {
            text = context.getString(R.string.safety_overlay)
            setTextColor(FloatingUi.TEXT)
            isChecked = shieldEnabled
        }
        popup.add(shieldToggle, 0)
        val opacityLabel = popup.message(context.getString(R.string.opacity_format, opacity))
        val opacitySlider = SeekBar(popup.context).apply {
            max = 80
            progress = opacity - 20
            progressTintList = ColorStateList.valueOf(FloatingUi.ACCENT)
            thumbTintList = ColorStateList.valueOf(FloatingUi.ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    opacityLabel.text = context.getString(R.string.opacity_format, progress + 20)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        popup.add(opacitySlider, 0)
        popup.message(context.getString(R.string.opacity_safety_hint))
        popup.message(context.getString(R.string.playback_options_title))
        val modeGroup = RadioGroup(popup.context)
        val modes = linkedMapOf<Int, LoopMode>()
        listOf(LoopMode.ONCE, LoopMode.INFINITE, LoopMode.COUNT, LoopMode.TIMER).forEach { mode ->
            val button = radio(popup.context, mode.label)
            modes[button.id] = mode
            modeGroup.addView(button)
            if (mode == saved.loopMode) modeGroup.check(button.id)
        }
        popup.add(modeGroup, 0)
        popup.message(context.getString(R.string.loop_count_hint))
        val count = FloatingUi.input(popup.context, saved.loopCount.coerceAtLeast(1).toString(), numeric = true)
        popup.add(count, 0)
        popup.message(context.getString(R.string.loop_timer_hint))
        val seconds = FloatingUi.input(popup.context, (saved.loopTimerMs / 1_000L).coerceAtLeast(1L).toString(), numeric = true)
        popup.add(seconds, 0)
        fun updateEnabledFields() {
            val mode = modes[modeGroup.checkedRadioButtonId] ?: LoopMode.ONCE
            count.isEnabled = mode == LoopMode.COUNT
            seconds.isEnabled = mode == LoopMode.TIMER
            count.alpha = if (count.isEnabled) 1f else 0.45f
            seconds.alpha = if (seconds.isEnabled) 1f else 0.45f
        }
        modeGroup.setOnCheckedChangeListener { _, _ -> updateEnabledFields() }
        updateEnabledFields()
        popup.action(context.getString(R.string.apply_settings), prominent = true) {
            val mode = modes[modeGroup.checkedRadioButtonId] ?: LoopMode.ONCE
            val parsedCount = count.text.toString().toIntOrNull()
            val parsedSeconds = seconds.text.toString().toLongOrNull()
            when {
                mode == LoopMode.COUNT && (parsedCount == null || parsedCount !in 1..10_000) -> {
                    count.error = context.getString(R.string.invalid_loop_count)
                    count.requestFocus()
                }
                mode == LoopMode.TIMER && (parsedSeconds == null || parsedSeconds !in 1L..604_800L) -> {
                    seconds.error = context.getString(R.string.invalid_loop_timer)
                    seconds.requestFocus()
                }
                else -> {
                    val before = errorVersion
                    runCatching {
                        engine.setPlaybackOptions(mode, parsedCount?.coerceIn(1, 10_000) ?: saved.loopCount.coerceAtLeast(1),
                            (parsedSeconds?.coerceIn(1L, 604_800L) ?: (saved.loopTimerMs / 1_000L).coerceAtLeast(1L)) * 1_000L)
                    }.onFailure { reportError(errorMessage(it)) }
                    if (errorVersion == before) {
                        savePosition()
                        orientation = if (orientationGroup.checkedRadioButtonId == vertical.id) Orientation.VERTICAL
                            else Orientation.HORIZONTAL
                        opacity = opacitySlider.progress + 20
                        shieldEnabled = shieldToggle.isChecked
                        preferences.edit().putString("orientation", orientation.name).putInt("opacity_percent", opacity)
                            .putBoolean("safety_overlay", shieldEnabled).apply()
                        dismissDialog()
                        render(engine.snapshot(), force = true)
                    }
                }
            }
        }
        popup.action(context.getString(android.R.string.cancel)) { dismissDialog() }
        present(popup)
    }

    private fun radio(context: Context, label: String): RadioButton = RadioButton(context).apply {
        id = View.generateViewId()
        text = label
        textSize = 14f
        setTextColor(FloatingUi.TEXT)
        buttonTintList = ColorStateList.valueOf(FloatingUi.ACCENT)
        setPadding(dp(2), dp(6), dp(8), dp(6))
    }

    private fun newDialog(kind: String, title: String): FloatingDialog {
        dismissDialog()
        dialogKind = kind
        return FloatingDialog(context, title, overlay = true,
            onControlTouch = engine::controlTouchStarted,
            onGeometryChanged = ::updateCaptureBounds,
            onDismissed = { dismissed ->
                if (dialog === dismissed) {
                    dialog = null
                    dialogKind = ""
                    errorText = null
                    updateWindowVisibility()
                    updateCaptureBounds()
                }
            }).also { dialog = it }
    }

    private fun present(popup: FloatingDialog, input: android.widget.EditText? = null) {
        try {
            // Hide the dashboard while a focusable dialog is up. The hidden window must be
            // alpha=0 AND not touchable so it cannot intercept or obscure the underlying app.
            updateWindowVisibility(dialogOpening = true)
            if (input == null) popup.show() else popup.showWithKeyboard(input)
            updateCaptureBounds()
        } catch (_: Exception) {
            dismissDialog()
            onClose() // Permission was revoked/window rejected: stop and release, never leak a session.
        }
    }

    private fun dismissDialog() {
        val old = dialog
        dialog = null
        dialogKind = ""
        errorText = null
        old?.dismiss()
        updateWindowVisibility()
        updateCaptureBounds()
    }

    private fun updateWindowVisibility(dialogOpening: Boolean = false) {
        val layout = params ?: return
        val hidden = dialogOpening || dialog?.isShowing == true
        val newAlpha = if (hidden) 0f else dashboardAlpha()
        val newFlags = if (hidden) layout.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else layout.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        root?.importantForAccessibility = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (layout.alpha != newAlpha || layout.flags != newFlags) {
            layout.alpha = newAlpha
            layout.flags = newFlags
            updatePanelLayout()
        }
    }

    private fun updateCaptureBounds() {
        if (destroyed) return
        val popup = dialog
        // While the record shield covers the screen, touches land on it, not on the dashboard; report
        // the shield's full-screen bounds so the shell discards any gesture the user makes on it.
        val bounds = if (shieldMode == "record") FloatingUi.physicalDisplay(context) else if (popup?.isShowing == true) popup.screenBounds() else root?.let { panel ->
            if (!panel.isAttachedToWindow || panel.width == 0) null else {
                val location = IntArray(2)
                panel.getLocationOnScreen(location)
                Rect(location[0], location[1], location[0] + panel.width, location[1] + panel.height)
            }
        }
        // A timer tick is not a geometry change; avoid needless privileged Binder calls while
        // recording. Controller caches the last bounds even before its shell is prepared.
        if (bounds == lastCaptureBounds) return
        lastCaptureBounds = bounds?.let(::Rect)
        if (bounds == null) engine.updateOverlayBounds(0, 0, 0, 0)
        else engine.updateOverlayBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    private fun shieldFlags(touchable: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            // Let the window reach the physical screen edges, behind the system bars and cutouts.
            // TYPE_APPLICATION_OVERLAY still draws below the status bar's own window, so the bars'
            // icons stay visible and only the area behind them takes the shield's color.
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return flags
    }

    /** Persistent shield window: created once so it layers below the dashboard; invisible and
     *  non-touchable between operations, blocking and opaque only while it is actually shown. */
    private fun createShieldWindow() {
        if (destroyed || shield != null || !Settings.canDrawOverlays(context)) return
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.INVISIBLE
        }
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            shieldFlags(touchable = false),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            screenBrightness = brightnessValue()
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        shield = panel
        shieldParams = layout
        try {
            manager.addView(panel, layout)
            applyShieldGeometry()
        } catch (_: Exception) {
            shield = null
            shieldParams = null
        }
    }

    /** The shield's bottom bar: battery level and screen brightness. It is its own small touchable
     *  window because the full-screen shield has to stay non-touchable — a touchable overlay above
     *  the target app swallows the macro's own injected touches, so nothing would ever play. */
    private fun createHudWindow() {
        if (destroyed || hud != null || !Settings.canDrawOverlays(context)) return
        val battery = FloatingUi.text(context, "", 12f, FloatingUi.TEXT)
        val brightness = FloatingUi.text(context, "", 11f, FloatingUi.MUTED)
        val slider = SeekBar(context).apply {
            max = 100
            progress = brightnessPercent
            progressTintList = ColorStateList.valueOf(FloatingUi.ACCENT)
            thumbTintList = ColorStateList.valueOf(FloatingUi.ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    brightnessPercent = progress
                    preferences.edit().putInt("screen_brightness_percent", progress).apply()
                    applyBrightness()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        val column = FloatingUi.column(context).apply {
            addView(brightness, FloatingUi.matchWrap())
            addView(slider, FloatingUi.matchWrap())
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(8), dp(6))
            background = FloatingUi.background(context, 0xE61A1E28.toInt(), 16)
            visibility = View.GONE
            addView(battery, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
            addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val layout = WindowManager.LayoutParams(
            0, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            hudFlags(touchable = false),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            screenBrightness = brightnessValue()
        }
        hud = card
        hudParams = layout
        batteryLabel = battery
        brightnessLabel = brightness
        try {
            manager.addView(card, layout)
            applyHudGeometry()
        } catch (_: Exception) {
            hud = null
            hudParams = null
            batteryLabel = null
            brightnessLabel = null
        }
        updateBatteryLabels()
    }

    /** Modes: "" hidden, "record" mandatory blocker until capture begins, "play" optional dim for playback. */
    private fun setShield(mode: String) {
        val panel = shield ?: return
        val layout = shieldParams ?: return
        if (mode == shieldMode) return
        shieldMode = mode
        when (mode) {
            "record" -> {
                panel.background = shieldBackground(0xCC000000.toInt())
                // Touchable: this is what blocks the user from using the screen before capture begins.
                layout.flags = shieldFlags(touchable = true)
            }
            "play" -> {
                panel.background = shieldBackground(0x59000000)
                // Visual only: a touchable full-screen overlay would swallow the macro's own injected
                // touches, so playback would never reach the app underneath.
                layout.flags = shieldFlags(touchable = false)
            }
            else -> layout.flags = shieldFlags(touchable = false)
        }
        panel.visibility = if (mode.isEmpty()) View.INVISIBLE else View.VISIBLE
        if (mode.isEmpty()) shieldGeometryKey = ""
        runCatching { manager.updateViewLayout(panel, layout) }
        showHud(mode == "play")
        updateBatteryLabels()
    }

    /** The shield's control bar is the only touchable piece of it; hidden means gone and untouchable. */
    private fun showHud(visible: Boolean) {
        val panel = hud ?: return
        val layout = hudParams ?: return
        panel.visibility = if (visible) View.VISIBLE else View.GONE
        layout.flags = hudFlags(touchable = visible)
        if (visible) applyHudGeometry()
        runCatching { manager.updateViewLayout(panel, layout) }
        if (visible) updateBatteryLabels()
    }

    private fun hudFlags(touchable: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return flags
    }

    /** Docks the control bar just above the navigation bar, inside the shield's border. */
    private fun applyHudGeometry() {
        val panel = hud ?: return
        val layout = hudParams ?: return
        val safe = FloatingUi.safeDisplay(context)
        layout.width = maxOf(dp(200), safe.width() - dp(24))
        layout.x = safe.left + dp(12)
        panel.measure(View.MeasureSpec.makeMeasureSpec(layout.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        layout.y = maxOf(0, safe.bottom - dp(12) - panel.measuredHeight)
        runCatching { manager.updateViewLayout(panel, layout) }
    }

    /** Physical fingers are dropped by the shell while the macro is injecting a gesture, so the
     *  shield protects the run without a touchable window that would eat the injections. */
    private fun syncPlaybackBlocking(wanted: Boolean) {
        if (wanted == blockingSent) return
        blockingSent = wanted
        runCatching { engine.setTouchBlocking(wanted) }
    }

    /** Opaque/translucent fill with a border on the physical screen edge. */
    private fun shieldBackground(color: Int) = FloatingUi.background(context, color, 0)
        .apply { setStroke(dp(3), FloatingUi.ACCENT) }

    /** Reinsets the shield window to hug the physical screen border, including after rotation. */
    private fun applyShieldGeometry() {
        val panel = shield ?: return
        val layout = shieldParams ?: return
        val insets = FloatingUi.physicalDisplay(context)
        val key = "${insets.left},${insets.top},${insets.right},${insets.bottom}"
        if (key == shieldGeometryKey) return
        shieldGeometryKey = key
        layout.x = insets.left
        layout.y = insets.top
        layout.width = insets.width()
        layout.height = insets.height()
        runCatching { manager.updateViewLayout(panel, layout) }
    }

    private fun onHeaderTouch(view: View, event: MotionEvent): Boolean {
        val layout = params ?: return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchX = event.rawX
                touchY = event.rawY
                dragX = layout.x
                dragY = layout.y
                dragging = false
                root?.requestDisallowInterceptTouchEvent(true)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - touchX).roundToInt()
                val dy = (event.rawY - touchY).roundToInt()
                if (dx.toLong() * dx + dy.toLong() * dy > touchSlop.toLong() * touchSlop) dragging = true
                if (dragging) {
                    layout.x = dragX + dx
                    layout.y = dragY + dy
                    clampPosition()
                    updatePanelLayout()
                    updateCaptureBounds()
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                savePosition()
                root?.requestDisallowInterceptTouchEvent(false)
                true
            }
            else -> true
        }
    }

    private fun applyGeometry(force: Boolean = false) {
        val panel = root ?: return
        val layout = params ?: return
        if (panel.width == 0 || panel.height == 0) return
        val safe = FloatingUi.safeDisplay(context)
        val key = safe.flattenToString()
        val oldX = layout.x
        val oldY = layout.y
        // Keep the header stationary when idle/active content changes size. Restore normalized
        // coordinates only for a new display geometry or explicit launcher/rotation placement.
        if (force || displayGeometryKey != key) {
            displayGeometryKey = key
            layout.x = safe.left + ((safe.width() - panel.width).coerceAtLeast(0) * xFraction).roundToInt()
            layout.y = safe.top + ((safe.height() - panel.height).coerceAtLeast(0) * yFraction).roundToInt()
        }
        clampPosition()
        if (layout.x != oldX || layout.y != oldY) updatePanelLayout()
    }

    private fun clampPosition() {
        val layout = params ?: return
        val panel = root ?: return
        val safe = FloatingUi.safeDisplay(context)
        layout.x = layout.x.coerceIn(safe.left, (safe.right - panel.width).coerceAtLeast(safe.left))
        layout.y = layout.y.coerceIn(safe.top, (safe.bottom - panel.height).coerceAtLeast(safe.top))
    }

    private fun savePosition() {
        val layout = params ?: return
        val panel = root ?: return
        if (panel.width == 0 || panel.height == 0) return
        val safe = FloatingUi.safeDisplay(context)
        val horizontal = safe.width() - panel.width
        val vertical = safe.height() - panel.height
        if (horizontal > 0) xFraction = ((layout.x - safe.left).toFloat() / horizontal).coerceIn(0f, 1f)
        if (vertical > 0) yFraction = ((layout.y - safe.top).toFloat() / vertical).coerceIn(0f, 1f)
        preferences.edit().putFloat("x_fraction", xFraction).putFloat("y_fraction", yFraction).apply()
    }

    private fun dashboardWidth(): Int {
        val requested = if (orientation == Orientation.VERTICAL) dp(120)
            else if (snapshot.state == MacroEngine.State.IDLE) dp(300) else dp(200)
        return minOf(requested, (FloatingUi.safeDisplay(context).width() - dp(16)).coerceAtLeast(dp(100)))
    }

    // Opacity is literal: 100% means alpha=1, not 100% of an arbitrary translucent ceiling.
    // The panel is bounded and touchable; outside it no overlay surface blocks the game.
    private fun dashboardAlpha(): Float = opacity / 100f

    private fun updatePanelLayout() {
        val panel = root ?: return
        val layout = params ?: return
        if (panel.isAttachedToWindow) runCatching { manager.updateViewLayout(panel, layout) }.onFailure {
            panel.post { if (!destroyed) onClose() }
        }
    }

    private fun runBoolean(fallback: String, action: () -> Boolean): Boolean {
        val before = errorVersion
        val result = runCatching(action).onFailure { reportError(errorMessage(it)) }.getOrDefault(false)
        if (!result && errorVersion == before) reportError(fallback)
        return result
    }

    private fun errorMessage(error: Throwable): String = error.message ?: context.getString(R.string.unexpected_error)
    private fun dp(value: Int): Int = FloatingUi.dp(context, value)

    private fun duration(milliseconds: Long): String {
        val seconds = milliseconds.coerceAtLeast(0L) / 1_000L
        val hours = seconds / 3_600L
        return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, (seconds / 60L) % 60L, seconds % 60L)
            else String.format(Locale.ROOT, "%02d:%02d", seconds / 60L, seconds % 60L)
    }
}
