// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * 客机会话保活。
 *
 * 命令行跑的可能是编译、可能是 nginx，切到微信回来发现进程被系统杀了最气人。这里用
 * specialUse 前台服务把进程提到前台，再挂一把 PARTIAL_WAKE_LOCK，屏幕关掉时 shell
 * 里正在跑的编译不会因为 CPU 停机被拖成龟速。
 */
class GuestSessionService : Service() {

    companion object {
        const val CHANNEL = "youguest-shell"
        const val ACTION_START = "com.ortui.vm.SHELL_START"
        const val ACTION_STOP = "com.ortui.vm.SHELL_STOP"
        const val EXTRA_TITLE = "title"

        fun start(context: Context, title: String) {
            val intent = Intent(context, GuestSessionService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TITLE, title)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, GuestSessionService::class.java).setAction(ACTION_STOP))
            }
            runCatching { context.stopService(Intent(context, GuestSessionService::class.java)) }
        }
    }

    private var wake: PowerManager.WakeLock? = null
    private var title: String = "Linux 用户空间"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        title = intent?.getStringExtra(EXTRA_TITLE) ?: title
        val n = notification(title)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14 起必须显式给类型，否则 startForeground 直接抛。
            runCatching {
                startForeground(
                    ID, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            }.onFailure { runCatching { startForeground(ID, n) } }
        } else {
            startForeground(ID, n)
        }
        if (wake == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wake = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "youguest:shell")?.apply {
                setReferenceCounted(false)
                runCatching { acquire(8 * 60 * 60 * 1000L) }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { wake?.release() }
        wake = null
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "用户空间运行", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Linux 用户空间在后台继续运行时的状态通知"
                    setShowBadge(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent().setClassName(packageName, "com.ortui.ui.MainActivity"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, GuestSessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(text)
            .setContentText("Linux 用户空间在后台继续运行")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private val ID = 0x5948
}
