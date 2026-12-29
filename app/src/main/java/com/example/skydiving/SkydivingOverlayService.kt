package com.example.skydiving

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.MainActivity
import com.example.R
import com.example.app.NovaApplication
import com.example.domain.model.AppThemeMode
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground Service hosting the persistent floating SKYDIVING MARK and connected
 * NOVA RESPONSE AREA drawn over other apps via WindowManager (`SYSTEM_ALERT_WINDOW`).
 *
 * Lifecycle & safety guarantees:
 * - Shows an ongoing notification with explicit Pause/Resume and Stop controls.
 * - Uses `FOREGROUND_SERVICE_TYPE_MICROPHONE` on API 30+ and safely degrades if denied.
 * - Never crashes if overlay permission is revoked; checks `Settings.canDrawOverlays`.
 * - Detaches WindowManager view and releases Lifecycle cleanly in `onDestroy()`.
 */
class SkydivingOverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var overlayView: ComposeView? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null
    private var sessionManager: SkydivingSessionManager? = null

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override val viewModelStore: ViewModelStore
        get() = store

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        sessionManager = (application as? NovaApplication)?.container?.skydivingSessionManager
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val manager = sessionManager

        when (action) {
            ACTION_STOP -> {
                manager?.stopSession()
                removeOverlay()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                manager?.pauseSession()
                updateNotification(paused = true)
                return START_STICKY
            }
            ACTION_RESUME -> {
                serviceScope.launch { manager?.resumeSession() }
                updateNotification(paused = false)
                return START_STICKY
            }
            else -> {
                val fgError = startForegroundSafely()
                if (fgError != null) {
                    manager?.reportOverlayUnavailable(fgError)
                    stopSelf()
                    return START_NOT_STICKY
                }
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
                if (canDrawOverlay(this)) {
                    attachOverlayIfNeeded()
                } else {
                    manager?.reportOverlayUnavailable(
                        "Display-over-other-apps permission is required to show the floating SKYDIVING mark over other apps."
                    )
                }
            }
        }
        return START_STICKY
    }

    private fun startForegroundSafely(): String? {
        val notification = buildNotification(
            paused = sessionManager?.uiState?.value?.sessionState == SkydivingSessionState.PAUSED
        )
        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (!hasMicPermission) {
                return "Microphone permission is required before starting the SKYDIVING foreground overlay."
            }
            runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
                null
            }.getOrElse { err ->
                "Unable to start SKYDIVING foreground service: ${err.message ?: err.javaClass.simpleName}"
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                if (hasMicPermission) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                null
            }.getOrElse {
                runCatching {
                    startForeground(NOTIFICATION_ID, notification)
                    null
                }.getOrElse { err ->
                    "Unable to start SKYDIVING foreground service: ${err.message ?: err.javaClass.simpleName}"
                }
            }
        } else {
            runCatching {
                startForeground(NOTIFICATION_ID, notification)
                null
            }.getOrElse { err ->
                "Unable to start SKYDIVING foreground service: ${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    private fun attachOverlayIfNeeded() {
        val wm = windowManager ?: return
        val manager = sessionManager ?: return
        if (overlayView != null) {
            manager.setOverlayShowing(true)
            return
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = DEFAULT_X_PX
            y = DEFAULT_Y_PX
        }

        val view = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setViewTreeLifecycleOwner(this@SkydivingOverlayService)
            setViewTreeSavedStateRegistryOwner(this@SkydivingOverlayService)
            setViewTreeViewModelStoreOwner(this@SkydivingOverlayService)

            setContent {
                val overlayState by manager.overlayState.collectAsStateWithLifecycle()
                NovaTheme(themeMode = AppThemeMode.OBSIDIAN_DARK) {
                    SkydivingFloatingIndicator(
                        state = overlayState,
                        onToggleResponse = { manager.toggleResponseAreaVisibility() },
                        onToggleExpanded = { manager.toggleResponseExpanded() },
                        onDismissResponse = { manager.dismissResponseArea() },
                        onToggleMicOrInterrupt = { manager.toggleListening() },
                        onTogglePauseResume = {
                            if (overlayState.sessionState == SkydivingSessionState.PAUSED) {
                                serviceScope.launch { manager.resumeSession() }
                                updateNotification(paused = false)
                            } else {
                                manager.pauseSession()
                                updateNotification(paused = true)
                            }
                        },
                        onStopSession = {
                            manager.stopSession()
                            stopSelf()
                        },
                        onApproveAuth = {
                            serviceScope.launch { manager.approvePendingAuthorization() }
                        },
                        onDenyAuth = { manager.denyPendingAuthorization() },
                        onDrag = { dx, dy ->
                            val lp = overlayLayoutParams ?: return@SkydivingFloatingIndicator
                            val metrics = resources.displayMetrics
                            lp.x = (lp.x + dx.toInt()).coerceIn(0, (metrics.widthPixels - 120).coerceAtLeast(0))
                            lp.y = (lp.y + dy.toInt()).coerceIn(48, (metrics.heightPixels - 180).coerceAtLeast(48))
                            runCatching { wm.updateViewLayout(this, lp) }
                        }
                    )
                }
            }
        }

        val added = runCatching {
            wm.addView(view, params)
            true
        }.getOrDefault(false)

        if (added) {
            overlayView = view
            overlayLayoutParams = params
            manager.setOverlayShowing(true)
        } else {
            manager.reportOverlayUnavailable(
                "Unable to attach the floating SKYDIVING window. Check Display-over-other-apps permission."
            )
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        runCatching { windowManager?.removeView(view) }
        overlayView = null
        overlayLayoutParams = null
        sessionManager?.setOverlayShowing(false)
    }

    private fun updateNotification(paused: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(paused)) }
    }

    private fun buildNotification(paused: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseResumeIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, SkydivingOverlayService::class.java).apply {
                action = if (paused) ACTION_RESUME else ACTION_PAUSE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, SkydivingOverlayService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (paused) "SKYDIVING is paused" else getString(R.string.skydiving_notification_title)
        val body = if (paused) {
            "Microphone paused. Tap Resume or Stop anytime."
        } else {
            "Listening only when active. Tap Stop to end immediately."
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                0,
                getString(if (paused) R.string.skydiving_action_resume else R.string.skydiving_action_pause),
                pauseResumeIntent
            )
            .addAction(
                0,
                getString(R.string.skydiving_action_stop),
                stopIntent
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.skydiving_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.skydiving_notification_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        removeOverlay()
        serviceScope.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "nova_skydiving_session"
        const val NOTIFICATION_ID = 4207
        const val ACTION_START = "com.example.skydiving.ACTION_START"
        const val ACTION_PAUSE = "com.example.skydiving.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.skydiving.ACTION_RESUME"
        const val ACTION_STOP = "com.example.skydiving.ACTION_STOP"
        private const val DEFAULT_X_PX = 36
        private const val DEFAULT_Y_PX = 220

        fun canDrawOverlay(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
            } else {
                true
            }

        fun start(context: Context) {
            val intent = Intent(context, SkydivingOverlayService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SkydivingOverlayService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.stopService(intent) }
        }
    }
}
