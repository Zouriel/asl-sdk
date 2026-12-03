package com.zouriel.asl.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Foreground lifetime service, with all presentation supplied by the host config. */
class AslKeepAliveService : Service() {
    companion object {
        private const val extraCount = "count"
        private const val keyWake = "wake"
        private const val actionUpdateSuffix = ".asl.keepalive.UPDATE"
        private const val actionWakeSuffix = ".asl.keepalive.WAKE"

        fun update(context: Context, config: AslConfig, count: Int) {
            val intent = Intent(context, AslKeepAliveService::class.java)
            if (count <= 0) {
                context.stopService(intent)
                return
            }
            intent.action = config.hostPackageName + actionUpdateSuffix
            intent.putExtra(extraCount, count)
            context.startForegroundService(intent)
        }

        private fun actionUpdate(config: AslConfig) = config.hostPackageName + actionUpdateSuffix
        private fun actionWake(config: AslConfig) = config.hostPackageName + actionWakeSuffix
    }

    private var count = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private val config get() = checkNotNull(AslRuntimeRegistry.config)
    private val preferences get() = getSharedPreferences(config.keepAlivePrefsName, Context.MODE_PRIVATE)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (AslRuntimeRegistry.config == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            actionUpdate(config) -> count = intent.getIntExtra(extraCount, count)
            actionWake(config) -> preferences.edit().putBoolean(keyWake, !preferences.getBoolean(keyWake, false)).apply()
        }
        val notification = notification()
        if (Build.VERSION.SDK_INT >= 34) startForeground(config.notification.notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(config.notification.notificationId, notification)
        if (count <= 0) { stopSelf(); return START_NOT_STICKY }
        applyWake()
        return START_NOT_STICKY
    }

    private fun applyWake() {
        val awake = preferences.getBoolean(keyWake, false)
        if (awake && wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${config.hostPackageName}:asl-keepalive").apply {
                setReferenceCounted(false); acquire()
            }
        } else if (!awake) { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null }
    }

    private fun notification(): Notification {
        val n = config.notification
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(n.channelId) == null) manager.createNotificationChannel(
            NotificationChannel(n.channelId, n.channelName, NotificationManager.IMPORTANCE_LOW).apply {
                description = n.channelDescription; setShowBadge(false)
            },
        )
        val awake = preferences.getBoolean(keyWake, false)
        val open = PendingIntent.getActivity(this, 0, n.launchIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val toggle = PendingIntent.getService(this, 1, Intent(this, AslKeepAliveService::class.java).setAction(actionWake(config)), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, n.channelId).setSmallIcon(n.smallIconResId).setContentTitle(n.title(count))
            .setContentText(n.text(awake)).setOngoing(true).setShowWhen(false).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, n.wakeActionLabel(awake), toggle).build()).build()
    }

    override fun onDestroy() { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null; super.onDestroy() }
}

/** Process-wide host configuration used by the service and Flutter binding. */
object AslRuntimeRegistry {
    @Volatile var config: AslConfig? = null
        private set
    @Synchronized
    fun register(config: AslConfig) {
        val previous = this.config
        check(previous == null || previous === config) {
            "conflicting ASL configuration; register once from Application.onCreate"
        }
        this.config = config
    }
}
