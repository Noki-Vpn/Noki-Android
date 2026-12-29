package com.noki.vpn.vpn

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.noki.vpn.AppErrorMapper
import com.noki.vpn.MainActivity
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DeviceTrafficMonitor
import java.util.Locale

internal class VpnNotificationFactory(
    private val context: Context,
    private val notificationId: Int,
) {
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    @Volatile var language = AppLanguage.fromLocale(Locale.getDefault())

    // A null value means no traffic-blocking claim is needed for this status.
    fun createStatus(reason: String, trafficBlocked: Boolean? = null, retrying: Boolean = false): Notification {
        val language = this.language
        val russian = language == AppLanguage.RU
        val title = AppErrorMapper.localizeConnectionReason(language, reason, failed = true)
        val text = when {
            trafficBlocked == false -> if (russian) "VPN не подключён. Не удалось подтвердить блокировку трафика."
                else "VPN is disconnected. Traffic blocking could not be verified."
            trafficBlocked == true && retrying -> if (russian) "Трафик VPN заблокирован. Восстанавливаем подключение."
                else "VPN traffic is blocked. Reconnecting…"
            trafficBlocked == true -> if (russian) "Трафик заблокирован. Подключитесь снова или отключите VPN."
                else "Traffic is blocked. Reconnect or turn off the VPN."
            retrying -> if (russian) "VPN не подключён. Noki пробует подключиться снова."
                else "VPN is disconnected. Noki is trying to reconnect."
            else -> AppErrorMapper.readableVpnError(language, reason)
        }
        return create(title, text, showActions = true)
    }

    fun createActive(serverLabel: String): Notification {
        val traffic = DeviceTrafficMonitor.snapshot.value
        val details = "$serverLabel   ↓ ${formatSpeed(traffic.downloadMbps)} / " +
            "↑ ${formatSpeed(traffic.uploadMbps)} Мбит/с"
        return create(title = "Соединен", text = details, showActions = true)
    }

    fun updateActive(serverLabel: String) {
        manager.notify(notificationId, createActive(serverLabel))
    }

    fun create(title: String, text: String, showActions: Boolean): Notification {
        VpnNotificationContract.ensureChannel(context)
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PENDING_INTENT_FLAGS,
        )
        val builder = NotificationCompat.Builder(context, VpnNotificationContract.CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_noki_notification)
            .setContentIntent(contentIntent)
            .setOngoing(VpnNotificationContract.ONGOING)
            .setAutoCancel(VpnNotificationContract.AUTO_CANCEL)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)

        if (showActions) {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                if (language == AppLanguage.RU) VpnNotificationContract.DISCONNECT_LABEL else "Disconnect",
                PendingIntent.getService(
                    context,
                    1,
                    VpnServiceCommands.stopIntent(context),
                    PENDING_INTENT_FLAGS,
                ),
            )
            builder.addAction(
                android.R.drawable.ic_popup_sync,
                if (language == AppLanguage.RU) VpnNotificationContract.RESTART_LABEL else "Restart",
                PendingIntent.getForegroundService(
                    context,
                    2,
                    VpnServiceCommands.restartIntent(context),
                    PENDING_INTENT_FLAGS,
                ),
            )
        }

        return builder.build().apply {
            flags = flags or
                Notification.FLAG_ONGOING_EVENT or
                Notification.FLAG_NO_CLEAR or
                Notification.FLAG_FOREGROUND_SERVICE
        }
    }

    private fun formatSpeed(value: Double?): String {
        val safeValue = value?.takeIf(Double::isFinite)?.coerceAtLeast(0.0) ?: 0.0
        val format = if (safeValue < 10.0) "%.2f" else "%.1f"
        return String.format(Locale.US, format, safeValue).trimEnd('0').trimEnd('.')
    }

    companion object {
        private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    }
}
