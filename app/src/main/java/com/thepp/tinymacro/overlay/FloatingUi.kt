package com.thepp.tinymacro.overlay

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.text.InputType
import android.util.DisplayMetrics
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.thepp.tinymacro.R
import kotlin.math.roundToInt
import android.graphics.drawable.LayerDrawable

/** Small native-view palette shared by launcher dialogs and the service's overlay windows. */
internal object FloatingUi {
    const val SURFACE = 0xFF000000.toInt()
    const val RAISED = 0xff232d3d.toInt()
    const val TEXT = 0xfff2f5fb.toInt()
    const val MUTED = 0xffa6b3c8.toInt()
    const val ACCENT = 0xffa6c2ff.toInt()
    const val DANGER = 0xffffb4b4.toInt()

    fun dp(context: Context, value: Int): Int = (context.resources.displayMetrics.density * value).roundToInt()

    fun themed(context: Context): Context = ContextThemeWrapper(context, R.style.Theme_TinyMacro_Dialog)

    fun overlayThemed(context: Context): Context {
        // A service has no visual/window Context. On Android 11+ use the overlay's actual display
        // and window type so density/configuration, ViewConfiguration and IME windows stay valid.
        val visual = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display == null) context else runCatching {
                context.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            }.getOrDefault(context)
        } else context
        return themed(visual)
    }

    private fun hasActivityContext(context: Context): Boolean {
        var current = context
        while (current is ContextWrapper) {
            if (current is Activity) return true
            val base = current.baseContext
            if (base === current) break
            current = base
        }
        return current is Activity
    }

    fun background(context: Context, color: Int = SURFACE, radius: Int = 10): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(context, radius).toFloat()
        }

    fun column(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    fun text(context: Context, value: String, size: Float = 14f, color: Int = TEXT): TextView =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            setLineSpacing(dp(context, 3).toFloat(), 1f)
        }

    fun button(
        context: Context,
        label: String,
        prominent: Boolean = false,
        destructive: Boolean = false,
        action: () -> Unit,
    ): Button = Button(context).apply {
        text = label
        textSize = 13f
        isAllCaps = false
        setTextColor(if (destructive) DANGER else if (prominent) ACCENT else TEXT)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        gravity = Gravity.CENTER
        setPadding(dp(context, 4), dp(context, 1), dp(context, 4), dp(context, 1))
        backgroundTintList = null
        background = RippleDrawable(
            ColorStateList.valueOf(0x337eabff),
            FloatingUi.background(context, if (prominent) 0xff263955.toInt() else RAISED, 12),
            null,
        )
        setOnClickListener { action() }
    }
    
    fun iconButton(
        context: Context,
        iconPath: Int,
        prominent: Boolean = false,
        iconColor: Int = TEXT,
        destructive: Boolean = false,
        action: () -> Unit,
    ): Button = Button(context).apply {
        var tint = if (destructive) DANGER else if (prominent && iconColor == TEXT) ACCENT else iconColor
        val icon = context.getDrawable(iconPath)!!.mutate().apply { setTint(tint) }
        val layers = LayerDrawable(arrayOf(
            FloatingUi.background(context, if (prominent) 0xff263955.toInt() else RAISED, 12),
            icon,
        )).apply{ setLayerGravity(1, Gravity.CENTER) ; setLayerSize(1, dp(context,18), dp(context,18) ) }
        minimumWidth = 0
        minimumHeight = 0
        gravity = Gravity.CENTER
        setPadding(dp(context, 4), dp(context, 1), dp(context, 4), dp(context, 1))
        background = RippleDrawable(
            ColorStateList.valueOf(0x337eabff),
            layers,
            null,
        )
        setOnClickListener { action() }
    }

    fun input(context: Context, initial: String, numeric: Boolean = false): EditText = EditText(context).apply {
        setText(initial)
        setTextColor(TEXT)
        setHintTextColor(MUTED)
        textSize = 15f
        inputType = if (numeric) InputType.TYPE_CLASS_NUMBER else
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        setSingleLine(true)
        setSelectAllOnFocus(!numeric)
        setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        backgroundTintList = null
        background = FloatingUi.background(context, RAISED, 12)
        setSelection(text.length)
    }

    /** Full physical display rectangle, including behind the system bars and cutouts. */
    fun physicalDisplay(context: Context): Rect {
        val manager = requireNotNull(context.getSystemService(WindowManager::class.java))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { return Rect(manager.maximumWindowMetrics.bounds) }
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getRealMetrics(metrics)
        return Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    /** Absolute screen coordinates, excluding bars and display cutouts, including after rotation. */
    fun safeDisplay(context: Context): Rect {
        val manager = requireNotNull(context.getSystemService(WindowManager::class.java))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                // Overlay WindowContexts must use display-sized metrics, not their panel's size.
                val metrics = if (hasActivityContext(context)) manager.currentWindowMetrics else manager.maximumWindowMetrics
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                return Rect(metrics.bounds).apply {
                    left += insets.left
                    top += insets.top
                    right -= insets.right
                    bottom -= insets.bottom
                }
            }
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getRealMetrics(metrics)
        fun systemDimension(name: String): Int {
            val id = context.resources.getIdentifier(name, "dimen", "android")
            return if (id == 0) 0 else context.resources.getDimensionPixelSize(id)
        }
        // Older versions have no WindowMetrics/insets API for a service context. Reserve both bars.
        val status = systemDimension("status_bar_height")
        val navigation = systemDimension("navigation_bar_height")
        val landscape = metrics.widthPixels > metrics.heightPixels
        return Rect(
            0,
            status,
            metrics.widthPixels - if (landscape) navigation else 0,
            metrics.heightPixels - if (landscape) 0 else navigation,
        )
    }

    fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    )
}

/**
 * A bounded, dark, scrollable dialog. Service dialogs set TYPE_APPLICATION_OVERLAY *before* show;
 * input windows remain focusable and do not rely on an Activity token. Only the dialog's rectangle
 * intercepts touches, and no full-screen dim surface blocks the underlying app.
 */
internal class FloatingDialog(
    sourceContext: Context,
    title: String,
    private val overlay: Boolean,
    private val onControlTouch: (Long) -> Unit = {},
    private val onGeometryChanged: () -> Unit = {},
    private val onDismissed: (FloatingDialog) -> Unit = {},
) : Dialog(FloatingUi.themed(sourceContext)) {
    private val content = FloatingUi.column(context)
    private val scroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maximum = (FloatingUi.safeDisplay(context).height() * 0.84f).roundToInt()
                .coerceAtLeast(FloatingUi.dp(context, 120))
            val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maximum
                else minOf(maximum, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
        }
    }
    private var inputView: EditText? = null

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCancelable(true)
        setCanceledOnTouchOutside(true)
        content.setPadding(dp(10), dp(10), dp(10), dp(10))
        content.addView(FloatingUi.text(context, title, 19f).apply {
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        }, FloatingUi.matchWrap())
        scroll.isFillViewport = false
        scroll.clipToOutline = true
        scroll.background = FloatingUi.background(context)
        scroll.addView(content, FloatingUi.matchWrap())
        setContentView(scroll)
        window?.apply {
            if (overlay) setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        scroll.viewTreeObserver.addOnGlobalLayoutListener { onGeometryChanged() }
        setOnDismissListener {
            currentFocus?.windowToken?.let { token ->
                context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
            }
            inputView = null
            onDismissed(this)
            onGeometryChanged()
        }
    }

    fun add(view: View, topMargin: Int = 10) {
        content.addView(view, FloatingUi.matchWrap().apply { this.topMargin = dp(topMargin) })
    }

    fun message(value: String): TextView = FloatingUi.text(context, value, 14f, FloatingUi.MUTED).also { add(it) }

    fun action(label: String, prominent: Boolean = false, destructive: Boolean = false, callback: () -> Unit) {
        content.addView(FloatingUi.button(context, label, prominent, destructive, callback),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(8) })
    }

    fun showWithKeyboard(input: EditText) {
        inputView = input
        show()
        input.requestFocus()
        input.post {
            if (isShowing) context.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun show() {
        // Keep this before super.show(): a service Context has no Activity window token.
        if (overlay) window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        super.show()
        fitWindow()
        scroll.post { onGeometryChanged() }
    }

    fun fitWindow() {
        val safe = FloatingUi.safeDisplay(context)
        window?.apply {
            val width = minOf(dp(365), (safe.width() - dp(24)).coerceAtLeast(dp(120)))
            setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
            attributes = attributes.apply {
                gravity = Gravity.CENTER
                // This bounded window consumes touches inside its rectangle; no touch-through
                // surface covers the game. Full opacity is therefore safe outside the rectangle.
                if (overlay) alpha = 1f
                dimAmount = 0f
            }
        }
        scroll.requestLayout()
    }

    fun screenBounds(): Rect? {
        if (!isShowing || !scroll.isShown || scroll.width == 0) return null
        val location = IntArray(2)
        scroll.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + scroll.width, location[1] + scroll.height)
    }

    override fun dismiss() {
        // Hide the IME before the edit window loses its token (onDismiss may run afterwards).
        (inputView?.windowToken ?: currentFocus?.windowToken)?.let { token ->
            context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
        }
        inputView?.clearFocus()
        super.dismiss()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (overlay && event.actionMasked == MotionEvent.ACTION_DOWN) onControlTouch(event.eventTime)
        return super.dispatchTouchEvent(event)
    }

    private fun dp(value: Int): Int = FloatingUi.dp(context, value)
}
