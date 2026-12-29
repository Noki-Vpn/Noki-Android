package com.noki.vpn.data

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest
import java.time.Instant

internal data class StoredAppNotificationHistory(
    val notifications: List<BackendAppNotification> = emptyList(),
    val hasUnread: Boolean = false,
    val deletedIds: List<String> = emptyList(),
)

internal object AppNotificationHistoryStore {
    const val MAX_ENTRIES = 50
    private const val MAX_DELETED = 200

    fun ownerKey(userId: String?, deviceId: String?): String? {
        val account = userId?.trim()?.takeIf(String::isNotBlank) ?: return null
        val device = deviceId?.trim()?.takeIf(String::isNotBlank) ?: return null
        return MessageDigest.getInstance("SHA-256")
            .digest("$account\u0000$device".toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    fun canPersistForSession(
        isAuthenticated: Boolean,
        accessToken: String?,
        userId: String,
        deviceId: String,
    ): Boolean = isAuthenticated &&
        !accessToken.isNullOrBlank() &&
        userId.isNotBlank() &&
        deviceId.isNotBlank()

    fun mergeState(
        current: StoredAppNotificationHistory,
        notification: BackendAppNotification,
    ): StoredAppNotificationHistory {
        val normalized = normalize(notification)
            ?: return current.copy(notifications = prune(current.notifications))
        if (isDeleted(current, normalized.id)) return current
        val isNewNotification = current.notifications.none { it.id == normalized.id }
        return current.copy(
            notifications = prune(
                current.notifications.filterNot { it.id == normalized.id } + normalized,
            ),
            hasUnread = current.hasUnread || isNewNotification,
        )
    }

    fun isDeleted(current: StoredAppNotificationHistory, id: String): Boolean =
        id.trim().take(128) in current.deletedIds

    fun markRead(current: StoredAppNotificationHistory): StoredAppNotificationHistory =
        current.copy(
            notifications = prune(current.notifications),
            hasUnread = false,
        )

    fun remove(
        current: StoredAppNotificationHistory,
        notificationId: String,
    ): StoredAppNotificationHistory {
        val cleanId = notificationId.trim()
        if (cleanId.isBlank()) return current.copy(notifications = prune(current.notifications))
        val remaining = prune(current.notifications.filterNot { it.id == cleanId })
        // A daily campaign deliberately reuses its history ID for a new server claim.
        val deleted = current.notifications.any { it.id == cleanId && it.campaignId == null }
        return current.copy(
            notifications = remaining,
            hasUnread = current.hasUnread && remaining.isNotEmpty(),
            deletedIds = if (deleted) (current.deletedIds + cleanId).takeLast(MAX_DELETED) else current.deletedIds,
        )
    }

    fun decodeState(raw: String?): StoredAppNotificationHistory {
        if (raw.isNullOrBlank()) return StoredAppNotificationHistory()
        return runCatching {
            when (val root = JSONTokener(raw).nextValue()) {
                is JSONArray -> StoredAppNotificationHistory(
                    notifications = decodeNotifications(root),
                    hasUnread = false,
                )
                is JSONObject -> StoredAppNotificationHistory(
                    notifications = decodeNotifications(
                        root.optJSONArray("notifications") ?: JSONArray(),
                    ),
                    hasUnread = root.optBoolean("hasUnread", false),
                    deletedIds = root.optJSONArray("deletedIds")?.let { ids ->
                        ((ids.length() - MAX_DELETED).coerceAtLeast(0) until ids.length())
                            .mapNotNull { ids.opt(it) as? String }.distinct()
                    }.orEmpty(),
                )
                else -> StoredAppNotificationHistory()
            }
        }.getOrDefault(StoredAppNotificationHistory())
    }

    fun encodeState(state: StoredAppNotificationHistory): String = JSONObject()
        .put("hasUnread", state.hasUnread)
        .put("deletedIds", JSONArray(state.deletedIds.takeLast(MAX_DELETED)))
        .put(
            "notifications",
            JSONArray().apply {
                prune(state.notifications).forEach { notification ->
                    put(
                        JSONObject()
                            .put("id", notification.id)
                            .put("title", notification.title)
                            .put("message", notification.message)
                            .put("createdAt", notification.createdAt)
                            .put("action", notification.action.orEmpty()),
                    )
                }
            },
        )
        .toString()

    private fun decodeNotifications(array: JSONArray): List<BackendAppNotification> =
        buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                normalize(
                    BackendAppNotification(
                        id = json.optString("id"),
                        title = json.optString("title"),
                        message = json.optString("message"),
                        createdAt = json.optString("createdAt"),
                        action = json.optString("action").takeIf(String::isNotBlank),
                    ),
                )?.let(::add)
            }
        }.let(::prune)

    private fun prune(notifications: List<BackendAppNotification>): List<BackendAppNotification> =
        notifications
            .mapNotNull(::normalize)
            .distinctBy(BackendAppNotification::id)
            .sortedByDescending(BackendAppNotification::createdAt)
            .take(MAX_ENTRIES)

    private fun normalize(notification: BackendAppNotification): BackendAppNotification? {
        val id = notification.id.trim().take(128)
        val message = notification.message.trim().take(4_000)
        if (id.isBlank() || message.isBlank()) return null
        return notification.copy(
            id = id,
            title = notification.title.trim().ifBlank { "Noki" }.take(256),
            message = message,
            createdAt = runCatching { Instant.parse(notification.createdAt.trim()) }
                .getOrDefault(Instant.EPOCH)
                .toString(),
            action = notification.action?.trim()?.takeIf(String::isNotBlank)?.take(128),
        )
    }
}
