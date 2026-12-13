package com.thepp.tinymacro

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.TextView
import com.thepp.tinymacro.engine.MacroEngine
import com.thepp.tinymacro.overlay.FloatingDialog
import com.thepp.tinymacro.service.MacroRuntimeService
import rikka.shizuku.Shizuku

/** Transparent launcher: only onboarding dialogs, never an app home screen or overlay owner. */
class MainActivity : Activity(), MacroEngine.Listener {
    private val app: TinyMacroApplication get() = application as TinyMacroApplication
    private val engine: MacroEngine get() = app.engine
    private val preferences by lazy { getSharedPreferences("onboarding", MODE_PRIVATE) }
    private var dialog: FloatingDialog? = null
    private var dialogKey = ""
    private var status: TextView? = null
    private var resumed = false
    private var changingDialog = false
    private var handingOff = false
    private var waitingForNotification = false
    private var prerequisiteStopRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The manifest's translucent theme supplies the empty window; do not set a home content view.
        // A recreated Activity must not wait forever for a lost permission callback. The persisted
        // attempted flag prevents another system request and resumes at the honest explanation.
        engine.addListener(this)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        advanceOnboarding()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (resumed) advanceOnboarding()
    }

    override fun onDestroy() {
        resumed = false
        engine.removeListener(this)
        dismissDialog()
        // The foreground service owns the dashboard and privileged connection, not this Activity.
        super.onDestroy()
    }

    override fun onEngineSnapshot(snapshot: MacroEngine.Snapshot) {
        if (resumed) advanceOnboarding()
    }

    override fun onEngineMessage(message: String, isError: Boolean) {
        if (isError && !isFinishing && !handingOff) status?.text = message
        if (resumed && !isError) advanceOnboarding()
    }

    private fun advanceOnboarding() {
        if (!resumed || isFinishing || handingOff || waitingForNotification) return
        // Query the actual binder on return from Shizuku/settings rather than trusting cached UI state.
        val available = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val supported = available && runCatching { !Shizuku.isPreV11() }.getOrDefault(false)
        val permission = supported && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val overlayAllowed = Settings.canDrawOverlays(this)
        if ((!available || !permission || !overlayAllowed) && !prerequisiteStopRequested) {
            prerequisiteStopRequested = true
            // Do not leave a service-owned error panel covering the launcher's setup dialog.
            // This calls the existing owner; it cannot create a premature foreground session.
            app.runtimeSessionCloser?.invoke()
        }
        when {
            !available || !permission -> showShizukuDialog(available, supported)
            !overlayAllowed -> showOverlayPermissionDialog()
            // Reopening a live dashboard must not interrupt capture with optional settings sheets.
            app.runtimeSessionCloser != null -> openDashboard()
            !batteryExempt() && !preferences.getBoolean(BATTERY_ACK, false) -> showBatteryDialog()
            !notificationGranted() && !preferences.getBoolean(NOTIFICATION_ACK, false) -> showNotificationDialog()
            else -> openDashboard()
        }
    }

    private fun showShizukuDialog(available: Boolean, supported: Boolean) {
        val key = "shizuku:$available:$supported"
        // Preserve a permission-denied/backend explanation until the prerequisite changes.
        if (dialogKey == key && dialog?.isShowing == true) return
        val popup = newDialog(key, getString(R.string.setup_shizuku_title))
        popup.message(getString(R.string.shizuku_fidelity_explanation))
        popup.message(getString(R.string.shizuku_setup_steps))
        status = popup.message(getString(when {
            !available -> R.string.shizuku_not_running
            !supported -> R.string.shizuku_version_unsupported
            else -> R.string.shizuku_permission_needed
        }))
        // Both actions remain present even if Shizuku is absent, stopped, or awaiting permission.
        popup.action(getString(R.string.open_shizuku_play)) { openShizukuPlayPage() }
        popup.action(getString(R.string.launch_shizuku)) { launchShizuku() }
        if (available && supported) {
            popup.action(getString(R.string.grant_shizuku_permission), prominent = true) {
                runCatching { engine.requestShizukuPermission() }.onFailure { showLaunchError(it) }
            }
        }
        popup.action(getString(R.string.check_again), prominent = !available) { advanceOnboarding() }
        popup.action(getString(R.string.not_now)) { finish() }
        popup.show()
    }

    private fun showOverlayPermissionDialog() {
        if (dialogKey == "overlay" && dialog?.isShowing == true) return
        val popup = newDialog("overlay", getString(R.string.overlay_permission_title))
        popup.message(getString(R.string.overlay_permission_explanation))
        status = popup.message(getString(R.string.overlay_permission_required))
        popup.action(getString(R.string.open_overlay_settings), prominent = true) {
            openSettings(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            )
        }
        popup.action(getString(R.string.check_again)) { advanceOnboarding() }
        popup.action(getString(R.string.not_now)) { finish() }
        popup.show()
    }

    private fun showBatteryDialog() {
        if (dialogKey == "battery" && dialog?.isShowing == true) return
        val popup = newDialog("battery", getString(R.string.battery_title))
        status = popup.message(getString(R.string.battery_explanation))
        popup.action(getString(R.string.open_battery_settings), prominent = true) {
            openSettings(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
        }
        popup.action(getString(R.string.continue_without_exemption)) {
            preferences.edit().putBoolean(BATTERY_ACK, true).apply()
            advanceOnboarding()
        }
        popup.action(getString(R.string.not_now)) { finish() }
        popup.show()
    }

    private fun showNotificationDialog() {
        val attempted = preferences.getBoolean(NOTIFICATION_ATTEMPTED, false)
        val key = "notifications:$attempted"
        if (dialogKey == key && dialog?.isShowing == true) return
        val popup = newDialog(key, getString(R.string.notification_permission_title))
        status = popup.message(getString(if (attempted) R.string.notification_denied_explanation
            else R.string.notification_permission_explanation))
        if (!attempted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            popup.action(getString(R.string.allow_notifications), prominent = true) {
                // Persist before opening the system sheet; denied requests never auto-repeat.
                preferences.edit().putBoolean(NOTIFICATION_ATTEMPTED, true).apply()
                waitingForNotification = true
                dismissDialog()
                runCatching { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST) }
                    .onFailure {
                        waitingForNotification = false
                        showLaunchError(it)
                    }
            }
        } else {
            popup.action(getString(R.string.open_notification_settings)) {
                openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
        }
        popup.action(getString(R.string.continue_without_notifications)) {
            preferences.edit().putBoolean(NOTIFICATION_ACK, true).apply()
            advanceOnboarding()
        }
        popup.action(getString(R.string.not_now)) { finish() }
        popup.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != NOTIFICATION_REQUEST) return
        waitingForNotification = false
        // Denial leads to an explanation/Continue dialog, not another system permission request.
        if (notificationGranted()) preferences.edit().putBoolean(NOTIFICATION_ACK, true).apply()
        advanceOnboarding()
    }

    private fun openDashboard() {
        if (!resumed || handingOff) return
        handingOff = true
        dismissDialog()
        try {
            // Called only from this visible launcher. The service stays alive while its dashboard is open.
            startForegroundService(Intent(this, MacroRuntimeService::class.java)
                .setAction(MacroRuntimeService.ACTION_OPEN_DASHBOARD))
            finish()
        } catch (error: Exception) {
            handingOff = false
            val popup = newDialog("start-error", getString(R.string.dashboard_start_failed))
            status = popup.message(error.message ?: getString(R.string.try_again))
            popup.action(getString(R.string.try_again), prominent = true) {
                dismissDialog()
                advanceOnboarding()
            }
            popup.action(getString(R.string.not_now)) { finish() }
            popup.show()
        }
    }

    private fun newDialog(key: String, title: String): FloatingDialog {
        dismissDialog()
        dialogKey = key
        return FloatingDialog(this, title, overlay = false, onDismissed = { dismissed ->
            if (dialog === dismissed) {
                dialog = null
                dialogKey = ""
                status = null
                if (!changingDialog && !handingOff && !isFinishing) finish()
            }
        }).also { dialog = it }
    }

    private fun dismissDialog() {
        changingDialog = true
        dialog?.dismiss()
        dialog = null
        dialogKey = ""
        status = null
        changingDialog = false
    }

    private fun openShizukuPlayPage() {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$SHIZUKU_PACKAGE"))
            .setPackage("com.android.vending")
        val website = Intent(Intent.ACTION_VIEW,
            Uri.parse("https://play.google.com/store/apps/details?id=$SHIZUKU_PACKAGE"))
        openSettings(market, website)
    }

    private fun launchShizuku() {
        val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        if (launch == null) status?.text = getString(R.string.shizuku_app_missing)
        else openSettings(launch)
    }

    private fun openSettings(primary: Intent, fallback: Intent? = null) {
        runCatching { startActivity(primary) }.onFailure { first ->
            if (fallback == null) showLaunchError(first)
            else runCatching { startActivity(fallback) }.onFailure { showLaunchError(it) }
        }
    }

    private fun showLaunchError(error: Throwable) {
        val message = getString(R.string.settings_open_failed, error.message ?: error.javaClass.simpleName)
        if (status != null) status?.text = message
        else {
            val popup = newDialog("settings-error", getString(R.string.setup_error_title))
            popup.message(message)
            popup.action(getString(R.string.try_again), prominent = true) {
                dismissDialog()
                advanceOnboarding()
            }
            popup.action(getString(R.string.not_now)) { finish() }
            popup.show()
        }
    }

    private fun batteryExempt(): Boolean = getSystemService(PowerManager::class.java)
        ?.isIgnoringBatteryOptimizations(packageName) == true

    private fun notificationGranted(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val NOTIFICATION_REQUEST = 7101
        private const val BATTERY_ACK = "battery_explanation_acknowledged"
        private const val NOTIFICATION_ATTEMPTED = "notification_prompt_attempted"
        private const val NOTIFICATION_ACK = "notification_explanation_acknowledged"
    }
}
