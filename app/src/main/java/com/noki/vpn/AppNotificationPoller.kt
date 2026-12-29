package com.noki.vpn

import android.os.SystemClock
import android.content.Context
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.AppNotificationHistoryStore
import com.noki.vpn.data.SettingsRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// UI and service hand off the same retry. The server does not replay
// previous broadcasts over HTTP, so only restore missing FCM registration.
internal class NotificationPollThrottle(private val intervalMillis: Long = 30_000L) {
    private var lastKey: Pair<String, String>? = null
    private var lastSuccessAt = 0L

    fun canPoll(key: Pair<String, String>, nowMillis: Long): Boolean =
        lastKey != key || nowMillis - lastSuccessAt !in 0L until intervalMillis

    fun onSuccess(key: Pair<String, String>, nowMillis: Long) {
        lastKey = key
        lastSuccessAt = nowMillis
    }
}

object AppNotificationPoller {
    private val pollMutex = Mutex()
    private val throttle = NotificationPollThrottle()

    suspend fun retryRegistrationIfNeeded(
        context: Context,
        repository: SettingsRepository,
        backendApi: BackendApiClient,
        shouldPoll: () -> Boolean = { true },
    ) {
        pollMutex.withLock {
            if (!shouldPoll()) return
            val session = repository.load()
            if (!AppNotificationHistoryStore.canPersistForSession(
                    isAuthenticated = session.isAuthenticated,
                    accessToken = session.backendAccessToken,
                    userId = session.userProfile.backendUserId,
                    deviceId = session.backendDeviceId,
                )
            ) {
                return
            }
            if (repository.isFcmPushRegistered(session.backendDeviceId)) return
            val key = session.userProfile.backendUserId to session.backendDeviceId
            if (!throttle.canPoll(key, SystemClock.elapsedRealtime())) return
            FcmTokenRegistrar.syncCurrentTokenIfAvailable(context, repository, backendApi)
            throttle.onSuccess(key, SystemClock.elapsedRealtime())
        }
    }
}
