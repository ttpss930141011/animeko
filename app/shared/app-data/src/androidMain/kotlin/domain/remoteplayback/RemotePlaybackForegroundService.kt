/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 投放期间保活 app 进程与 LAN media server, 使投放会话不因系统回收后台进程而中断.
 */
class RemotePlaybackForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    // startForeground() 必须在 onCreate() 里无条件调用: Service 一旦被 startForegroundService() 创建,
    // 系统就要求在超时窗口内看到 startForeground(), 否则抛 ForegroundServiceDidNotStartInTimeException 杀 app.
    // 放在 onCreate() 而非 onStartCommand() 可以保证"只要 Service 被创建就立刻履约", 与 onStartCommand()
    // 的 intent 处理时机(以及会不会被跳过/延后)彻底解耦.
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Remote playback", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Casting to device")
            .setSmallIcon(applicationInfo.icon)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val CHANNEL_ID = "remote_playback"
        private const val NOTIFICATION_ID = 0x0827

        fun start(context: Context) =
            context.startForegroundService(Intent(context, RemotePlaybackForegroundService::class.java))

        fun stop(context: Context) =
            context.stopService(Intent(context, RemotePlaybackForegroundService::class.java))
    }
}
