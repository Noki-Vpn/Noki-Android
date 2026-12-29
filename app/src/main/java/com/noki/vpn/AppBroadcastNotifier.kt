package com.noki.vpn

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.noki.vpn.data.BackendAppNotification
import com.noki.vpn.data.AppNotificationHistoryStore
import com.noki.vpn.data.SettingsRepository

object AppBroadcastNotifier {
    private const val CHANNEL_ID = "noki_app_broadcasts_high_v1"
    private const val NOTIFICATION_ID = 52_000
    private const val TAG_PREFIX = "noki:inbox:"
    private data class VisibleSupportChat(val owner: Any, val userId: String)
    @Volatile private var visibleSupportChat: VisibleSupportChat? = null

    @Synchronized
    fun setSupportChatVisibility(owner: Any, userId: String, visible: Boolean) {
        if (visible && userId.isNotBlank()) visibleSupportChat = VisibleSupportChat(owner, userId)
        else if (visibleSupportChat?.owner === owner) visibleSupportChat = null
    }

    // FCM invokes this inside SettingsRepository.acceptAppNotification,
    // which serializes session validation, persistence and delivery across instances.
    internal fun showIfUnseen(
        context: Context,
        repository: SettingsRepository,
        notification: BackendAppNotification,
        userId: String,
        deviceId: String,
    ) {
        val owner = AppNotificationHistoryStore.ownerKey(userId, deviceId) ?: return
        val id = notification.id.trim()
        if (id.isBlank() || id in repository.loadSeenAppNotificationIds(owner)) return
        if (show(context, notification, userId, deviceId)) {
            repository.markAppNotificationsSeen(owner, listOf(id))
        }
    }

    internal fun cancelForSession(context: Context, userId: String, deviceId: String) {
        val prefix = AppNotificationHistoryStore.ownerKey(userId, deviceId)?.let { "$TAG_PREFIX$it:" }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        for (item in manager.activeNotifications) {
            if (item.id != NOTIFICATION_ID) continue
            val tag = item.tag ?: continue
            // Before scoped tags the tag was the plain message ID.
            if (!tag.startsWith(TAG_PREFIX) || (prefix != null && tag.startsWith(prefix))) {
                manager.cancel(tag, NOTIFICATION_ID)
            }
        }
    }

    fun show(
        context: Context,
        notification: BackendAppNotification,
        userId: String? = null,
        deviceId: String? = null,
    ): Boolean {
        if (notification.action == MainActivity.APP_NOTIFICATION_ACTION_OPEN_SUPPORT_CHAT &&
            !userId.isNullOrBlank() && visibleSupportChat?.userId == userId) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) return false
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Noki messages",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Important Noki messages"
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
        // Channel creation does not override a user-blocked channel.
        val currentChannel = manager.getNotificationChannel(CHANNEL_ID) ?: return false
        if (currentChannel.importance == NotificationManager.IMPORTANCE_NONE || !manager.areNotificationsEnabled()) return false

        val owner = AppNotificationHistoryStore.ownerKey(userId, deviceId)
        val tag = if (owner == null) notification.id else "$TAG_PREFIX$owner:${notification.id}"
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                data = Uri.Builder()
                    .scheme("noki")
                    .authority("app-notification")
                    .appendPath(tag)
                    .build()
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                val action = AppNotificationAction.parse(notification.action)
                putExtra(MainActivity.EXTRA_APP_NOTIFICATION_ACTION, action?.wireValue)
                putExtra(
                    MainActivity.EXTRA_APP_NOTIFICATION_ACTION_NONCE,
                    action?.let { AppNotificationActionNonceStore.issue(context, action = it, userId = userId, deviceId = deviceId) },
                )
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = notification.title.trim().ifBlank { "Noki" }
        val message = notification.message.trim()
        if (message.isBlank()) return false

        val androidNotification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_noki_notification)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .build()

        manager.notify(tag, NOTIFICATION_ID, androidNotification)
        return true
    }
}
