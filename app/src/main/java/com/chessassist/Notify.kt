package com.chessassist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon

object Notify {
    private const val CHANNEL_ID = "chessassist"
    const val NOTIF_ID = 42
    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    fun serviceNotification(context: Context): Notification {
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "ChessPilot", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), FLAGS,
        )
        val stop = PendingIntent.getService(
            context, 1, Intent(context, AssistService::class.java).setAction(AssistService.ACTION_STOP), FLAGS,
        )
        val stopIcon = Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel)
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("ChessPilot 正在运行")
            .setContentText("点按查看棋盘、推荐着法和引擎状态")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(stopIcon, "停止服务", stop).build())
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }
}
