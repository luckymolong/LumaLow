package com.lumalow.brightness

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors

class BrightnessHoldService : Service() {
    companion object {
        const val ACTION_APPLY = "com.lumalow.brightness.APPLY"
        const val ACTION_STOP = "com.lumalow.brightness.STOP"
        const val CHANNEL_ID = "brightness_hold"
        const val PREFS = "brightness_state"
        const val KEY_BACKEND = "backend"
        const val KEY_ID = "id"
        const val KEY_LABEL = "label"
        const val KEY_MAX = "max"
        const val KEY_CURRENT = "current"
        const val KEY_TARGET = "target"
        const val KEY_BASELINE = "baseline"
        const val KEY_HOLD = "holding"
        const val KEY_LOCK_REFRESH = "lock_refresh_rate"
        const val KEY_REFRESH_LOCKED = "refresh_locked"

        fun state(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun targetFromState(context: Context): BrightnessTarget? {
            val prefs = state(context)
            val backend = runCatching { Backend.valueOf(prefs.getString(KEY_BACKEND, "")!!) }.getOrNull()
                ?: return null
            val id = prefs.getString(KEY_ID, null)?.takeIf { it.isNotBlank() } ?: return null
            val max = prefs.getInt(KEY_MAX, 0)
            if (max <= 0) return null
            return BrightnessTarget(
                backend, id, prefs.getString(KEY_LABEL, id).orEmpty(), max,
                prefs.getInt(KEY_CURRENT, 0), id.takeIf { backend != Backend.ACCESSIBILITY },
                backend != Backend.ACCESSIBILITY
            )
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    @Volatile private var lockRefresh = true
    @Volatile private var lockedRefreshBackend: Backend? = null
    @Volatile private var lockedRefreshFps: Int? = null
    private var currentTarget: BrightnessTarget? = null
    private var target = -1
    private var tickCount = 0

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON || !running) return
            val selected = currentTarget ?: return
            val desired = target
            if (desired !in 0..selected.max) return
            executor.execute {
                if (!running) return@execute
                if (lockRefresh && RefreshRateLock.supports(selected.backend)) {
                    val locked = RefreshRateLock.lock(selected.backend)
                    if (locked.ok) {
                        lockedRefreshBackend = selected.backend
                        lockedRefreshFps = locked.value
                        state(this@BrightnessHoldService).edit().putBoolean(KEY_REFRESH_LOCKED, true).apply()
                        handler.post { if (running) updateNotification() }
                    }
                }
                BrightnessEngine.write(this@BrightnessHoldService, selected, desired)
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            executor.execute {
                try {
                    val selected = currentTarget
                    if (running && selected != null && state(this@BrightnessHoldService).getBoolean(KEY_HOLD, true)) {
                        // Accessibility slider mode only corrects while the system display page is visible.
                        if (selected.backend == Backend.ACCESSIBILITY &&
                            !AccessibilityBacklight.canWriteSettings(this@BrightnessHoldService) &&
                            AccessibilityBacklight.service?.findBrightnessSlider() == null
                        ) {
                            // Do not pull the user out of another app.
                        } else {
                            val current = BrightnessEngine.read(this@BrightnessHoldService, selected)
                            val value = current.value
                            if (current.ok && value != null && value != target) {
                                BrightnessEngine.write(this@BrightnessHoldService, selected, target)
                            }
                        }
                    }
                } finally {
                    tickCount++
                    if (running) {
                        // Correct aggressively while OEM services are most likely to overwrite the value,
                        // then fall back to a quieter interval for long-term holding.
                        handler.postDelayed(this, if (tickCount <= 10) 1_000L else 2_000L)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenOnReceiver, IntentFilter(Intent.ACTION_SCREEN_ON), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenOnReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stop()
            return START_NOT_STICKY
        }
        val prefs = state(this)
        if (intent?.action == ACTION_APPLY) {
            val backend = runCatching { Backend.valueOf(intent.getStringExtra(KEY_BACKEND)!!) }.getOrNull()
            val id = intent.getStringExtra(KEY_ID)
            val max = intent.getIntExtra(KEY_MAX, 0)
            val value = intent.getIntExtra(KEY_TARGET, -1)
            if (backend == null || id.isNullOrBlank() || max <= 0 || value !in 0..max) {
                stop()
                return START_NOT_STICKY
            }
            lockRefresh = intent.getBooleanExtra(KEY_LOCK_REFRESH, prefs.getBoolean(KEY_LOCK_REFRESH, true))
            currentTarget = BrightnessTarget(
                backend, id, intent.getStringExtra(KEY_LABEL).orEmpty(), max,
                intent.getIntExtra(KEY_CURRENT, 0), id.takeIf { backend != Backend.ACCESSIBILITY },
                backend != Backend.ACCESSIBILITY
            )
            target = value
            prefs.edit()
                .putString(KEY_BACKEND, backend.name)
                .putString(KEY_ID, id)
                .putString(KEY_LABEL, currentTarget!!.label)
                .putInt(KEY_MAX, max)
                .putInt(KEY_CURRENT, currentTarget!!.current)
                .putInt(KEY_TARGET, value)
                .putInt(KEY_BASELINE, intent.getIntExtra(KEY_BASELINE, -1))
                .putBoolean(KEY_HOLD, true)
                .putBoolean(KEY_LOCK_REFRESH, lockRefresh)
                .apply()
        } else {
            currentTarget = targetFromState(this)
            target = prefs.getInt(KEY_TARGET, -1)
            lockRefresh = prefs.getBoolean(KEY_LOCK_REFRESH, true)
        }
        val selected = currentTarget
        if (selected == null || target !in 0..selected.max) {
            stop()
            return START_NOT_STICKY
        }
        startChannel()
        running = true
        tickCount = 0
        syncRefreshRateLock(selected)
        handler.removeCallbacks(tick)
        handler.post(tick)
        updateNotification()
        return START_STICKY
    }

    private fun syncRefreshRateLock(selected: BrightnessTarget) {
        executor.execute {
            if (!running) return@execute
            if (lockRefresh && RefreshRateLock.supports(selected.backend)) {
                val locked = RefreshRateLock.lock(selected.backend)
                if (locked.ok) {
                    lockedRefreshBackend = selected.backend
                    lockedRefreshFps = locked.value
                    state(this).edit().putBoolean(KEY_REFRESH_LOCKED, true).apply()
                    handler.post { if (running) updateNotification() }
                }
            } else {
                val prev = lockedRefreshBackend ?: selected.backend.takeIf {
                    state(this).getBoolean(KEY_REFRESH_LOCKED, false)
                }
                lockedRefreshBackend = null
                lockedRefreshFps = null
                state(this).edit().putBoolean(KEY_REFRESH_LOCKED, false).apply()
                if (prev != null && RefreshRateLock.supports(prev)) {
                    RefreshRateLock.unlock(prev)
                }
                handler.post { if (running) updateNotification() }
            }
        }
    }

    private fun releaseRefreshLockAsync() {
        val prefs = state(this)
        val backend = lockedRefreshBackend ?: currentTarget?.backend?.takeIf {
            prefs.getBoolean(KEY_REFRESH_LOCKED, false)
        }
        lockedRefreshBackend = null
        lockedRefreshFps = null
        prefs.edit().putBoolean(KEY_REFRESH_LOCKED, false).apply()
        if (backend != null && RefreshRateLock.supports(backend)) {
            Thread { runCatching { RefreshRateLock.unlock(backend) } }.start()
        }
    }

    private fun startChannel() {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, buildNotification())
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID, "亮度保持服务", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持你选择的亮度"
                setShowBadge(false)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun actionIntent(action: String): PendingIntent {
        val intent = Intent(this, BrightnessActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(this, action.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val selected = currentTarget
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val mode = if (selected?.backend == Backend.ACCESSIBILITY &&
            !AccessibilityBacklight.canWriteSettings(this)) " · 仅显示设置页" else ""
        val fpsSuffix = lockedRefreshFps?.let { " · 锁 ${it}Hz" }.orEmpty()
        return builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("微光 · ${selected?.backend?.label ?: "亮度"}保持中")
            .setContentText("目标 $target / ${selected?.max ?: 0}$fpsSuffix$mode")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(0, "恢复默认", actionIntent(BrightnessActionReceiver.ACTION_RESTORE))
            .addAction(0, "停止保持", actionIntent(ACTION_STOP))
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(1, buildNotification())
    }

    private fun stop() {
        running = false
        handler.removeCallbacks(tick)
        state(this).edit().putBoolean(KEY_HOLD, false).apply()
        releaseRefreshLockAsync()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacks(tick)
        runCatching { unregisterReceiver(screenOnReceiver) }
        releaseRefreshLockAsync()
        executor.shutdownNow()
        super.onDestroy()
    }
}
