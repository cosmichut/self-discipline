package io.github.cosmichut

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat

/**
 * 限额守护前台服务：只保活，不做任何检测。
 *
 * 为什么需要它：应用限额的前台时长计时器跑在无障碍服务里，
 * 而无障碍服务与 App 同进程。行走检测开启时 WalkingService（FGS）
 * 会把整个进程永久保活，计时正常；用户关闭行走检测后，荣耀等 ROM
 * 会杀掉后台进程——刷微博这类长时间不切换窗口的场景没有无障碍事件
 * 派发，服务不会被重新拉起，期间的使用时长全部丢失（显示 0 分钟）。
 *
 * 只要存在任一应用限额，本服务就以 FGS 身份常驻（无传感器、无唤醒锁，
 * 耗电可忽略），保证计时器与限额悬浮层可用。
 */
class GuardianService : Service() {

    companion object {
        private const val CHANNEL_ID = "limit_guard"
        private const val NOTIFICATION_ID = 1003

        /** 心跳：供看门狗判断服务是否存活 */
        private const val HEARTBEAT_INTERVAL_MS = 60_000L

        fun start(ctx: Context) {
            val intent = Intent(ctx, GuardianService::class.java)
            androidx.core.content.ContextCompat.startForegroundService(ctx, intent)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, GuardianService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val heartbeat = object : Runnable {
        override fun run() {
            LockManager.touchGuardianHeartbeat(this@GuardianService)
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 必须先 startForeground（startForegroundService 后 5 秒内未调用会崩溃），
        // 然后再判断限额是否已被全部移除：是则立即退出
        createNotificationChannel()
        startForegroundWithNotification()
        if (!LockManager.hasAppLimits(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        LockManager.touchGuardianHeartbeat(this)
        handler.removeCallbacks(heartbeat)
        handler.post(heartbeat)
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                LockManager.localized(this).getString(R.string.guardian_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification() {
        val l10n = LockManager.localized(this)
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(l10n.getString(R.string.app_name))
            .setContentText(l10n.getString(R.string.guardian_notification_text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(heartbeat)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
