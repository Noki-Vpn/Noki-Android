package com.noki.vpn

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.*
import com.noki.vpn.data.AuthTokenRefresher
import com.noki.vpn.data.BackendException
import kotlinx.coroutines.flow.first
import java.io.IOException
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.BackendAndroidUpdate
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.sha256Hex
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

internal data class AndroidUpdateLogEvent(
    val message: String,
    val details: String? = null,
    val errorType: String? = null,
)

internal fun interface AndroidUpdateStateLoader {
    suspend fun loadStateWithToken(
        token: String,
        fallbackState: AndroidUpdateUiState,
        language: AppLanguage,
    ): AndroidUpdateUiState
}

class AndroidUpdateWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val repository = SettingsRepository(applicationContext)
        val generation = repository.appLogGeneration()
        val settings = try {
            repository.load()
        } catch (error: SettingsUnavailableException) {
            return if (error.reason == SettingsUnavailableException.Reason.UNAVAILABLE) Result.retry() else Result.failure()
        }
        val versionCode = inputData.getLong("version_code", 0)
        if (versionCode <= repository.currentAppVersionCode()) {
            AndroidUpdateCachePolicy.clearInstalledApks(applicationContext)
            return Result.success()
        }
        if (!settings.isAuthenticated || settings.backendDeviceId != inputData.getString("device_id")) {
            return Result.failure()
        }
        val api = BackendApiClient()
        val auth = AuthSessionCoordinator(repository, AuthTokenRefresher(repository, api)).apply { restore(settings) }
        val coordinator = AndroidUpdateCoordinator(applicationContext as Application, repository, api, auth) { event ->
            repository.recordAppLog(category = "android_update", message = event.message,
                details = event.details, errorType = event.errorType, expectedGeneration = generation)
        }
        val russian = settings.personalizationSettings.language == AppLanguage.RU
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Обновление Noki", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_noki_notification)
            .setContentTitle("Noki — ${inputData.getString("version_name")}")
            .setContentText(if (russian) "Скачивание обновления" else "Downloading update")
            .setOngoing(true).setProgress(0, 0, true)
            .setContentIntent(PendingIntent.getActivity(applicationContext, 234,
                Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
        return try {
            setForeground(if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(DOWNLOAD_NOTIFICATION, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(DOWNLOAD_NOTIFICATION, notification))
            val update = AndroidUpdateInfo(versionCode, requireNotNull(inputData.getString("version_name")),
                architecture = requireNotNull(inputData.getString("architecture")),
                apkUrl = requireNotNull(inputData.getString("url")), apkSha256 = inputData.getString("sha256"),
                apkSizeBytes = inputData.getLong("size", 0).takeIf { it > 0 })
            val file = serializeDownload {
                coordinator.download(update) {
                    val latest = repository.load()
                    check(latest.isAuthenticated && latest.backendDeviceId == settings.backendDeviceId) { "auth_required" }
                }
            }
            // Replacement or logout may have cancelled this worker while the download was finishing.
            currentCoroutineContext().ensureActive()
            val action = AppNotificationAction.OpenSecurityUpdate
            val installIntent = PendingIntent.getActivity(applicationContext, 235,
                Intent(applicationContext, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_APP_NOTIFICATION_ACTION, action.wireValue)
                    putExtra(MainActivity.EXTRA_APP_NOTIFICATION_ACTION_NONCE,
                        AppNotificationActionNonceStore.issue(applicationContext, action = action))
                }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            currentCoroutineContext().ensureActive()
            if (Build.VERSION.SDK_INT < 33 || androidx.core.content.ContextCompat.checkSelfPermission(
                    applicationContext, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                manager.notify(READY_NOTIFICATION, NotificationCompat.Builder(applicationContext, CHANNEL)
                .setSmallIcon(R.drawable.ic_noki_notification)
                .setContentTitle(if (russian) "Обновление Noki скачано" else "Noki update downloaded")
                .setContentText(if (russian) "Нажмите, чтобы установить ${update.versionName}" else "Tap to install ${update.versionName}")
                    .setContentIntent(installIntent).setAutoCancel(true).build())
            }
            Result.success(workDataOf("version_code" to versionCode, "filename" to file.name, "sha256" to update.apkSha256))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error is SettingsUnavailableException && error.reason == SettingsUnavailableException.Reason.UNAVAILABLE) {
                Result.retry()
            } else if (runAttemptCount < 5 && (error is IOException || error is BackendException && error.statusCode in 500..599)) {
                Result.retry()
            } else {
                Result.failure(workDataOf("version_code" to versionCode,
                    "error" to coordinator.readableInstallError(settings.personalizationSettings.language, error)))
            }
        }
    }

    companion object {
        internal const val WORK_NAME = "user_requested_android_update"
        private const val CHANNEL = "noki_android_update"
        private const val DOWNLOAD_NOTIFICATION = 52_101
        internal const val READY_NOTIFICATION = 52_102

        private val enqueueMutex = Mutex()
        private val downloadMutex = Mutex()

        internal fun workTag(update: AndroidUpdateInfo, deviceId: String): String =
            "android_update:" + AndroidUpdateCachePolicy.offerDigest(update, deviceId)

        internal fun matchingWork(items: List<WorkInfo>, update: AndroidUpdateInfo?, deviceId: String): WorkInfo? {
            if (update == null || deviceId.isBlank()) return null
            val tag = workTag(update, deviceId)
            val matching = items.filter { tag in it.tags }
            return matching.firstOrNull { !it.state.isFinished } ?: matching.firstOrNull()
        }

        internal suspend fun enqueue(
            context: Context, update: AndroidUpdateInfo, deviceId: String, isCurrent: () -> Boolean = { true },
        ): Boolean = enqueueMutex.withLock {
            if (deviceId.isBlank() || !isCurrent()) return@withLock false
            val manager = WorkManager.getInstance(context)
            val items = manager.getWorkInfosForUniqueWorkFlow(WORK_NAME).first()
            if (!isCurrent()) return@withLock false
            if (matchingWork(items, update, deviceId)?.state?.isFinished == false) return@withLock true
            val request = OneTimeWorkRequestBuilder<AndroidUpdateWorker>()
                .addTag(workTag(update, deviceId))
                .setInputData(workDataOf("version_code" to update.versionCode, "version_name" to update.versionName,
                    "architecture" to update.architecture, "url" to update.apkUrl, "sha256" to update.apkSha256,
                    "size" to (update.apkSizeBytes ?: 0), "device_id" to deviceId))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            // The one active download belongs to the exact offer and device; replace stale work.
            manager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request).await()
            true
        }

        internal suspend fun <T> serializeDownload(block: suspend () -> T): T = downloadMutex.withLock { block() }
    }
}

class AndroidUpdateInstalledReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        AndroidUpdateCachePolicy.clearInstalledApks(context)
        context.getSystemService(NotificationManager::class.java).cancel(AndroidUpdateWorker.READY_NOTIFICATION)
    }
}

internal class AndroidUpdateCoordinator(
    private val app: Application,
    private val repository: SettingsRepository,
    private val backendApi: BackendApiClient,
    private val authRunner: AuthenticatedCallRunner,
    private val logEvent: (AndroidUpdateLogEvent) -> Unit,
) : AndroidUpdateStateLoader {
    fun unauthenticatedState(): AndroidUpdateUiState {
        repository.clearAndroidUpdateAvailable()
        return AndroidUpdateUiState(currentVersionName = repository.currentAppVersionName())
    }

    suspend fun loadState(
        fallbackState: AndroidUpdateUiState,
        language: AppLanguage,
    ): AndroidUpdateUiState {
        return try {
            authRunner.run { token -> loadStateWithToken(token, fallbackState, language) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            fallbackState.copy(
                isChecking = false,
                currentVersionName = repository.currentAppVersionName(),
                error = AppErrorMapper.readableNetworkError(language, error),
            )
        }
    }

    fun requestInstallPermissionIfNeeded(language: AppLanguage): String? {
        if (app.packageManager.canRequestPackageInstalls()) {
            return null
        }
        runCatching {
            app.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${app.packageName}".toUri(),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        return tr(
            language,
            "Разрешите установку из этого источника и нажмите обновление ещё раз",
            "Allow installs from this source and tap update again",
        )
    }

    suspend fun download(
        update: AndroidUpdateInfo,
        ensureDownloadCurrent: () -> Unit,
    ): File {
        val targetFile = androidUpdateFile(update)
        clearSameOrOlderCachedApks()
        targetFile.delete()
        targetFile.parentFile?.mkdirs()

        logEvent(
            AndroidUpdateLogEvent(
                message = "download_start",
                details = "version=${update.versionName}, architecture=${update.architecture}, size=${update.apkSizeBytes ?: 0}",
            ),
        )

        try {
            authRunner.run { token ->
                backendApi.downloadAndroidUpdateApk(
                    token = token,
                    apkUrl = update.apkUrl,
                    expectedSha256 = update.apkSha256,
                    expectedSizeBytes = update.apkSizeBytes,
                    destination = targetFile,
                )
            }
            if (targetFile.length() <= 0L) {
                throw IllegalStateException("Downloaded APK is empty")
            }
            logEvent(
                AndroidUpdateLogEvent(
                    message = "download_complete",
                    details = "version=${update.versionName}, architecture=${update.architecture}, bytes=${targetFile.length()}",
                ),
            )
            currentCoroutineContext().ensureActive()
            ensureDownloadCurrent()
            return targetFile
        } catch (cancelled: CancellationException) {
            targetFile.delete()
            clearSameOrOlderCachedApks()
            throw cancelled
        } catch (error: Throwable) {
            targetFile.delete()
            clearSameOrOlderCachedApks()
            logEvent(
                AndroidUpdateLogEvent(
                    message = "download_failed",
                    details = "version=${update.versionName}, architecture=${update.architecture}",
                    errorType = error::class.java.simpleName,
                ),
            )
            throw error
        }
    }

    fun readableInstallError(
        language: AppLanguage,
        error: Throwable,
    ): String {
        val causedByMissingInstaller = generateSequence(error as Throwable?) { it.cause }
            .any { it is ActivityNotFoundException }
        return when {
            causedByMissingInstaller ->
                tr(language, "Не удалось открыть установщик APK", "Failed to open APK installer")

            error is IllegalStateException && error.message == "Downloaded APK is empty" ->
                tr(language, "Скачанный APK пустой", "Downloaded APK is empty")

            error is IllegalStateException && error.message?.contains("APK installer", ignoreCase = true) == true ->
                tr(language, "Не удалось открыть установщик APK", "Failed to open APK installer")

            else -> AppErrorMapper.readableNetworkError(language, error)
        }
    }

    fun clearSameOrOlderCachedApks() {
        AndroidUpdateCachePolicy.clearInstalledApks(app)
    }

    override suspend fun loadStateWithToken(
        token: String,
        fallbackState: AndroidUpdateUiState,
        language: AppLanguage,
    ): AndroidUpdateUiState {
        val currentVersionCode = repository.currentAppVersionCode()
        val currentVersionName = repository.currentAppVersionName()
        val uiUpdate = try {
            backendApi.androidUpdate(
                token = token,
                versionCode = currentVersionCode,
                abis = Build.SUPPORTED_ABIS.toList(),
            ).toAndroidUpdateInfoOrNull(currentVersionCode)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (error is BackendException && error.statusCode == 401) throw error
            return fallbackState.copy(
                isChecking = false,
                currentVersionName = currentVersionName,
                error = if (fallbackState.update == null) {
                    AppErrorMapper.readableNetworkError(language, error)
                } else {
                    fallbackState.error
                },
            )
        }

        currentCoroutineContext().ensureActive()
        if (uiUpdate == null) {
            repository.clearAndroidUpdateAvailable()
        } else {
            repository.markAndroidUpdateAvailable()
        }
        val download = matchingDownload(observeDownloads().first(), uiUpdate)
        return AndroidUpdateUiState(
            currentVersionName = currentVersionName,
            update = uiUpdate,
            isDownloading = download != null && !download.state.isFinished,
            isReadyToInstall = readyFile(download, uiUpdate) != null,
            error = download?.takeIf { it.state == WorkInfo.State.FAILED }?.outputData?.getString("error"),
        )
    }

    private fun BackendAndroidUpdate.toAndroidUpdateInfoOrNull(currentVersionCode: Long): AndroidUpdateInfo? {
        if (!updateAvailable) return null
        val code = requireNotNull(versionCode?.takeIf { it > currentVersionCode })
        val url = requireNotNull(apkUrl?.takeIf { it.isNotBlank() })
        return AndroidUpdateInfo(
            versionCode = code,
            versionName = versionName?.takeIf { it.isNotBlank() } ?: code.toString(),
            releaseNotes = releaseNotes,
            isForced = isForced,
            architecture = architecture?.takeIf { it.isNotBlank() } ?: "universal",
            apkUrl = url,
            apkSha256 = apkSha256,
            apkSizeBytes = apkSizeBytes,
        )
    }

    internal fun observeDownloads() = WorkManager.getInstance(app)
        .getWorkInfosForUniqueWorkFlow(AndroidUpdateWorker.WORK_NAME)

    internal suspend fun matchingDownload(items: List<WorkInfo>, update: AndroidUpdateInfo?): WorkInfo? {
        if (update == null || items.isEmpty()) return null
        val device = try { withContext(Dispatchers.IO) { repository.load().backendDeviceId } }
        catch (_: SettingsUnavailableException) { return null } // Never launch work for an unverified session.
        return AndroidUpdateWorker.matchingWork(items, update, device)
    }

    internal fun readyFile(work: WorkInfo?, update: AndroidUpdateInfo?): File? {
        if (update == null || update.versionCode <= repository.currentAppVersionCode()) return null
        if (work?.state != WorkInfo.State.SUCCEEDED) return null
        if (work.outputData.getLong("version_code", 0) != update.versionCode) return null
        val file = androidUpdateFile(update)
        if (work.outputData.getString("filename") != file.name) return null
        val expected = update.apkSha256?.trim()?.takeIf(String::isNotEmpty)
        if (expected != null && !expected.equals(work.outputData.getString("sha256")?.trim(), ignoreCase = true)) return null
        return file.takeIf { it.isFile && it.length() > 0 && (update.apkSizeBytes == null || it.length() == update.apkSizeBytes) }
    }

    internal enum class LaunchResult { Unavailable, Skipped, Launched, Failed }

    internal suspend fun launchReadyUpdate(
        work: WorkInfo?,
        update: AndroidUpdateInfo,
        explicit: Boolean,
        isCurrent: () -> Boolean,
    ): LaunchResult {
        val file = readyFile(work, update) ?: return LaunchResult.Unavailable
        val workId = checkNotNull(work).id.toString()
        val preferences = app.getSharedPreferences("android_update_install", Context.MODE_PRIVATE)
        if (!explicit && preferences.getString("launched", null) == workId) return LaunchResult.Skipped
        if (!app.packageManager.canRequestPackageInstalls()) return LaunchResult.Skipped
        update.apkSha256?.trim()?.takeIf(String::isNotEmpty)?.let { expected ->
            val verified = withContext(Dispatchers.IO) {
                runCatching { expected.equals(sha256Hex(file), ignoreCase = true) }.getOrDefault(false)
            }
            if (!verified) return LaunchResult.Unavailable
        }
        if (!isCurrent()) return LaunchResult.Skipped
        if (!explicit && preferences.getString("launched", null) == workId) return LaunchResult.Skipped
        try {
            launchInstaller(file)
            preferences.edit().putString("launched", workId).apply()
            return LaunchResult.Launched
        } catch (error: Exception) {
            logEvent(AndroidUpdateLogEvent("installer_launch_failed", errorType = error.javaClass.simpleName))
            return LaunchResult.Failed
        }
    }

    private fun androidUpdateFile(update: AndroidUpdateInfo): File {
        return File(androidUpdateDirectory(), AndroidUpdateCachePolicy.fileName(update))
    }

    private fun androidUpdateDirectory(): File {
        return File(app.cacheDir, "android_updates")
    }

    internal fun launchInstaller(file: File) {
        val uri = FileProvider.getUriForFile(
            app,
            "${app.packageName}.fileprovider",
            file,
        )
        val intent = buildInstallerIntent(uri)
        try {
            logEvent(
                AndroidUpdateLogEvent(
                    message = "installer_launch",
                    details = "bytes=${file.length()}",
                ),
            )
            app.startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            throw IllegalStateException("APK installer is not available", error)
        }
    }

    internal fun buildInstallerIntent(uri: Uri): Intent {
        val candidates = listOf(
            Intent(Intent.ACTION_INSTALL_PACKAGE),
            Intent(Intent.ACTION_VIEW),
        ).map { intent ->
            intent.setClipData(ClipData.newUri(app.contentResolver, "Noki Android update", uri))
            intent
                .setDataAndType(uri, APK_MIME_TYPE)
                .addCategory(Intent.CATEGORY_DEFAULT)
                .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return candidates.firstOrNull { intent ->
            app.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
        } ?: candidates.first()
    }

    private fun tr(
        language: AppLanguage,
        russian: String,
        english: String,
    ): String {
        return if (language == AppLanguage.RU) russian else english
    }
}
