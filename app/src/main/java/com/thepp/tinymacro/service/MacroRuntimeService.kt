package com.thepp.tinymacro.service

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import com.thepp.tinymacro.R
import com.thepp.tinymacro.TinyMacroApplication
import com.thepp.tinymacro.engine.MacroEngine
import com.thepp.tinymacro.overlay.OverlayController

/**
 * The explicitly opened dashboard owns this non-sticky foreground session, even while idle.
 * Closing it or using the notification's Stop action saves/stops, removes all windows, releases
 * Shizuku's UserService, and stops this service. The launcher never owns these resources.
 */
class MacroRuntimeService : Service(), MacroEngine.Listener {
    private val app: TinyMacroApplication get() = application as TinyMacroApplication
    private val engine: MacroEngine get() = app.engine
    private val setupCloser: () -> Unit = {
        reopenRequested = false
        closeSession()
    }
    private val notifications by lazy { requireNotNull(getSystemService(NotificationManager::class.java)) }
    private val appOps by lazy { requireNotNull(getSystemService(AppOpsManager::class.java)) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val warnings by lazy { getSharedPreferences("session_warnings", MODE_PRIVATE) }
    private val overlayPermissionWatcher = AppOpsManager.OnOpChangedListener { op, packageName ->
        if (op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW && (packageName == null || packageName == this.packageName)) {
            mainHandler.post {
                if (!closing && !Settings.canDrawOverlays(this)) closeSession()
            }
        }
    }
    private var overlay: OverlayController? = null
    private var closing = false
    private var closeCompletionScheduled = false
    private var finishedClosing = false
    private var reopenRequested = false
    private var lastStartId = 0
    private var closeStartId = 0
    private var runtimeSessionRegistered = false
    private var overlayPermissionWatching = false
    private var pendingOpen = false
    private var foregroundStarted = false
    private var lastNotificationText = ""
    private var lastAvailable = false
    private var lastPermission = false
    private var lastShellReady = false
    private var handlingDisconnect = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_OPEN_DASHBOARD -> handleOpenRequest(startId)
            ACTION_STOP -> {
                reopenRequested = false // A later explicit Stop wins over a queued launcher open.
                if (finishedClosing || (!runtimeSessionRegistered && !closing)) stopForStart(startId)
                else requestClose(startId)
            }
            // No sticky restart, boot entry, or action-less engine invocation can reopen the UI.
            else -> {
                reopenRequested = false
                if (finishedClosing || (!runtimeSessionRegistered && !closing)) stopForStart(startId)
                else requestClose(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleOpenRequest(startId: Int) {
        if (finishedClosing) resetFinishedSession()
        else registerRuntimeSession()
        if (!ensureForeground()) {
            requestClose(startId)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            // This was an actual explicit foreground start, so satisfy its foreground deadline,
            // then drain it without creating a dashboard after permission was revoked.
            requestClose(startId)
            return
        }
        if (closing) {
            // A fresh explicit launcher request may wait for the previous pipe to drain. Never
            // bind/reopen in the middle of that recording's save/release.
            reopenRequested = true
            scheduleCloseCompletion(engine.snapshot())
        } else {
            val current = engine.snapshot()
            if (overlay == null && (current.state != MacroEngine.State.IDLE || current.shellReady)) {
                // onDestroy can happen after stopActive was requested but before an asynchronous
                // recording save or shell release finishes. Do not expose stale state or a stale
                // shell as a new session; wait for both to settle, then open this request.
                pendingOpen = true
                updateNotification(getString(R.string.notification_closing))
                finishEngineSession()
            } else {
                if (overlay == null) lastShellReady = false
                openDashboardNow()
            }
        }
    }

    private fun registerRuntimeSession() {
        if (runtimeSessionRegistered) return
        runtimeSessionRegistered = true
        app.runtimeSessionCloser = setupCloser
        runCatching {
            appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, overlayPermissionWatcher)
            overlayPermissionWatching = true
        }
        engine.addListener(this)
        val current = engine.snapshot()
        lastAvailable = current.shizukuAvailable
        lastPermission = current.shizukuPermission
        lastShellReady = current.shellReady
    }

    private fun resetFinishedSession() {
        // stopSelfResult() can race a start that is delivered before onDestroy. Reuse this
        // instance only for that explicit action; all resources are rebuilt before any bind.
        finishedClosing = false
        closing = false
        closeCompletionScheduled = false
        reopenRequested = false
        pendingOpen = false
        closeStartId = 0
        registerRuntimeSession()
        // The previous session explicitly released its shell. Treat any delayed release
        // callback as expected until this new dashboard prepares it again.
        lastShellReady = false
    }

    private fun ensureForeground(): Boolean {
        if (foregroundStarted) return true
        val text = getString(R.string.notification_idle)
        val result = runCatching {
            val initial = notification(text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, initial)
            }
            foregroundStarted = true
            lastNotificationText = text
        }
        result.exceptionOrNull()?.let {
            rememberWarning(getString(R.string.foreground_start_failed, it.message ?: it.javaClass.simpleName))
        }
        return result.isSuccess
    }

    private fun stopForStart(startId: Int) {
        // A false result means Android has a newer start request; leave its lifecycle intact so
        // that the later explicit action can be handled instead of being turned into a restart.
        stopSelfResult(startId)
    }

    private fun requestClose(startId: Int) {
        closeStartId = startId
        pendingOpen = false
        closeSession()
    }

    private fun openDashboardNow() {
        if (closing || finishedClosing || !Settings.canDrawOverlays(this)) {
            closeSession()
            return
        }
        val newDashboard = overlay == null
        val dashboard = overlay ?: OverlayController(this, engine, ::closeSession).also { overlay = it }
        if (!dashboard.show()) {
            closeSession()
            return
        }
        // A warning during Close/OS destruction cannot keep a closed overlay alive.
        // Surface it on the next explicit launcher session instead of losing it.
        warnings.getStringSet("pending", emptySet()).orEmpty().toList().forEach(dashboard::reportError)
        if (!closing) warnings.edit().remove("pending").apply()
        val current = engine.snapshot()
        if (newDashboard && !closing && current.state == MacroEngine.State.IDLE) current.selected?.takeIf { it.partial }?.let {
            dashboard.reportError(getString(R.string.partial_script_warning, it.name))
        }
        // Idempotent binding, only for an explicitly opened, service-owned dashboard.
        if (!closing) runCatching { engine.prepareShell() }.onFailure {
            dashboard.reportError(it.message ?: getString(R.string.unexpected_error))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onDisplayChanged()
    }

    override fun onEngineSnapshot(snapshot: MacroEngine.Snapshot) {
        if (finishedClosing) return
        // Engine dispatch is main-safe but queued snapshots can predate a stop/release/reopen.
        val actual = engine.snapshot()
        if (closing) {
            scheduleCloseCompletion(actual)
            return
        }
        if (pendingOpen) {
            if (!Settings.canDrawOverlays(this)) {
                pendingOpen = false
                closeSession()
            } else if (actual.state == MacroEngine.State.IDLE && !actual.shellReady) {
                pendingOpen = false
                lastAvailable = actual.shizukuAvailable
                lastPermission = actual.shizukuPermission
                lastShellReady = false
                updateNotification(getString(R.string.notification_idle))
                openDashboardNow()
            }
            return
        }
        if (overlay != null && !Settings.canDrawOverlays(this)) {
            closeSession()
            return
        }
        val disconnected = (lastAvailable && !actual.shizukuAvailable) ||
            (lastPermission && !actual.shizukuPermission) ||
            (lastShellReady && !actual.shellReady)
        // Set these first: stopActive/releaseShell may publish another snapshot.
        lastAvailable = actual.shizukuAvailable
        lastPermission = actual.shizukuPermission
        lastShellReady = actual.shellReady
        if (disconnected && !handlingDisconnect) {
            handlingDisconnect = true
            try {
                engine.stopActive()
                engine.releaseShell()
                overlay?.reportError(getString(R.string.shizuku_connection_lost))
            } finally {
                handlingDisconnect = false
            }
        }
        val current = if (disconnected) engine.snapshot() else actual
        val text = when (current.state) {
            MacroEngine.State.IDLE -> getString(R.string.notification_idle)
            MacroEngine.State.RECORDING -> getString(if (current.paused) R.string.notification_recording_paused
                else R.string.notification_recording)
            MacroEngine.State.PLAYING -> getString(if (current.paused) R.string.notification_playback_paused
                else R.string.notification_playback)
        }
        updateNotification(text)
    }

    private fun updateNotification(text: String) {
        if (foregroundStarted && text != lastNotificationText) {
            lastNotificationText = text
            notifications.notify(NOTIFICATION_ID, notification(text))
        }
    }

    override fun onEngineMessage(message: String, isError: Boolean) {
        // Live errors are rendered by OverlayController; closing warnings survive for the next open.
        if ((closing || pendingOpen) && (isError || message.contains("partial", ignoreCase = true))) {
            rememberWarning(message)
        }
    }

    private fun rememberWarning(message: String) {
        val pending = warnings.getStringSet("pending", emptySet()).orEmpty().toMutableSet()
        if (pending.size < 8) pending.add(message.take(2_000))
        warnings.edit().putStringSet("pending", pending).apply()
    }

    private fun finishEngineSession() {
        runCatching { engine.stopActive() }.onFailure {
            rememberWarning(getString(R.string.session_stop_failed, it.message ?: it.javaClass.simpleName))
        }
        // Release is attempted even if stopping/saving threw; teardown must not leak privilege.
        runCatching { engine.releaseShell() }.onFailure {
            rememberWarning(getString(R.string.shell_release_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private fun removeDashboard() {
        val owned = overlay
        overlay = null
        runCatching { owned?.destroy() }.onFailure {
            rememberWarning(getString(R.string.overlay_cleanup_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private fun closeSession() {
        if (finishedClosing) return
        pendingOpen = false
        if (closing) {
            scheduleCloseCompletion(engine.snapshot())
            return
        }
        if (closeStartId == 0) closeStartId = lastStartId
        closing = true
        updateNotification(getString(R.string.notification_closing))
        // stopActive and releaseShell request an asynchronous drain/save. Keep the listener and
        // foreground service until IDLE; releaseShell defers unbinding until that save completes.
        finishEngineSession()
        removeDashboard()
        scheduleCloseCompletion(engine.snapshot())
    }

    private fun scheduleCloseCompletion(current: MacroEngine.Snapshot) {
        if (!closing || finishedClosing || closeCompletionScheduled || current.state != MacroEngine.State.IDLE) return
        closeCompletionScheduled = true
        // Finish after already-queued save/error messages so closing warnings are not dropped.
        mainHandler.post {
            closeCompletionScheduled = false
            if (!closing || finishedClosing) return@post
            if (engine.snapshot().state != MacroEngine.State.IDLE) return@post
            runCatching { engine.releaseShell() }.onFailure {
                rememberWarning(getString(R.string.shell_release_failed, it.message ?: it.javaClass.simpleName))
            }
            if (reopenRequested && Settings.canDrawOverlays(this)) {
                // This is fulfillment of a new, explicit launcher action, not an automatic restart.
                if (engine.snapshot().shellReady) return@post
                reopenRequested = false
                val ready = engine.snapshot()
                lastAvailable = ready.shizukuAvailable
                lastPermission = ready.shizukuPermission
                lastShellReady = false
                closeStartId = 0
                closing = false
                updateNotification(getString(R.string.notification_idle))
                openDashboardNow()
            } else {
                finishClosedSession()
            }
        }
    }

    private fun finishClosedSession() {
        // Do not mark the session finished until Android confirms that this is still the newest
        // start. A queued explicit OPEN therefore keeps this instance/listener alive, and its
        // onStartCommand can either set reopenRequested or reinitialize after teardown.
        if (!stopSelfResult(closeStartId)) return
        finishedClosing = true
        reopenRequested = false
        pendingOpen = false
        unregisterRuntimeSession()
        if (foregroundStarted) stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
    }

    private fun unregisterRuntimeSession() {
        if (app.runtimeSessionCloser === setupCloser) app.runtimeSessionCloser = null
        if (overlayPermissionWatching) {
            runCatching { appOps.stopWatchingMode(overlayPermissionWatcher) }
            overlayPermissionWatching = false
        }
        if (runtimeSessionRegistered) engine.removeListener(this)
        runtimeSessionRegistered = false
    }

    override fun onDestroy() {
        // Includes OS-initiated destruction, not only the dashboard/notification close paths.
        val hadSession = runtimeSessionRegistered || overlay != null || foregroundStarted
        closing = true
        finishedClosing = true
        reopenRequested = false
        pendingOpen = false
        if (app.runtimeSessionCloser === setupCloser) app.runtimeSessionCloser = null
        mainHandler.removeCallbacksAndMessages(null)
        try {
            if (hadSession) finishEngineSession()
        } finally {
            removeDashboard()
            unregisterRuntimeSession()
            if (foregroundStarted) stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            super.onDestroy()
        }
    }

    private fun createChannel() {
        // A new ID avoids inheriting the old prototype channel's user/device sound settings.
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.notification_channel_description)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        notifications.createNotificationChannel(channel)
    }

    private fun notification(text: String): Notification {
        // Status/Stop only: a notification tap must not become a second dashboard-opening path.
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MacroRuntimeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tinymacro)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stop),
                getString(R.string.stop_session), stop).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            // Public platform equivalent of NotificationCompat.setSilent, with no new dependency.
            .setGroup("tinymacro_silent_session")
            .setGroupSummary(false)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            .setPriority(Notification.PRIORITY_LOW)
            .setSound(null)
            .setVibrate(null)
            .setDefaults(0)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setShowWhen(false)
            .build()
    }

    companion object {
        const val ACTION_OPEN_DASHBOARD = "com.thepp.tinymacro.action.OPEN_DASHBOARD"
        const val ACTION_STOP = "com.thepp.tinymacro.action.STOP_SESSION"
        private const val CHANNEL_ID = "macro_session_silent_v2"
        private const val NOTIFICATION_ID = 42
    }
}
