// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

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
 * 虚拟机保活：客机在后台继续跑。
 *
 * 手机上跑 PC，最大的失望是切到微信再回来，客机已经被系统冻住、要等几分钟才回过神来。
 * 这里用一个 specialUse 前台服务把进程提到前台，再挂一把 PARTIAL_WAKE_LOCK，屏幕关掉时
 * TCG 的翻译线程也不会被 CPU 挂起打断。视频播放这类持续占 CPU 的行为，正是这个类型允许的。
 */
class QemuSessionService : Service() {

    companion object {
        const val CHANNEL = "youguest-session"
        const val ACTION_START = "com.ortui.vm.SESSION_START"
        const val ACTION_STOP = "com.ortui.vm.SESSION_STOP"
        const val EXTRA_TITLE = "title"

        fun start(context: Context, title: String) {
            val intent = Intent(context, QemuSessionService::class.java)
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
            runCatching { context.startService(Intent(context, QemuSessionService::class.java).setAction(ACTION_STOP)) }
            runCatching { context.stopService(Intent(context, QemuSessionService::class.java)) }
        }
    }

    private var wake: PowerManager.WakeLock? = null
    private var title: String = "PC 系统"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        title = intent?.getStringExtra(EXTRA_TITLE) ?: title
        startForeground(NOTIFICATION_ID, notification(title))
        if (wake == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wake = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "youguest:session")?.apply {
                setReferenceCounted(false)
                runCatching { acquire(12 * 60 * 60 * 1000L) }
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
            val channel = NotificationChannel(
                CHANNEL,
                "虚拟机运行",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "客机在后台继续运行时的状态通知"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, QemuVncActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, QemuSessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(text)
            .setContentText("客机在后台继续运行，点开会回到画面")
            .setSmallIcon(android.R.drawable.ic_menu_crop)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .build()
    }

    private val NOTIFICATION_ID = 0x5947
}
