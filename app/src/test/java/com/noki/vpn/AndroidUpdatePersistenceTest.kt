package com.noki.vpn

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.SettingsRepository
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidUpdatePersistenceTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test fun expiredUpdateTokenReachesTheAuthOwnerAndIsRetried() = runBlocking {
        val tokens = mutableListOf<String?>()
        val api = BackendApiClient(OkHttpClient.Builder().addInterceptor { chain ->
            val token = chain.request().header("Authorization")
            tokens += token
            val expired = token == "Bearer expired"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (expired) 401 else 200).message("test")
                .body((if (expired) "{\"detail\":\"expired\"}" else "{\"update_available\":false}").toResponseBody()).build()
        }.build(), "https://updates.example")
        val coordinator = AndroidUpdateCoordinator(app, SettingsRepository(app), api,
            object : AuthenticatedCallRunner {
                override suspend fun <T> run(block: suspend (String) -> T): T = try {
                    block("expired")
                } catch (error: BackendException) {
                    assertEquals(401, error.statusCode)
                    block("renewed")
                }
            }, {})
        val state = coordinator.loadState(AndroidUpdateUiState(), AppLanguage.RU)
        assertEquals(listOf("Bearer expired", "Bearer renewed"), tokens)
        assertNull(state.error)
    }

    @Before fun initializeWorkManager() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app,
            Configuration.Builder().setExecutor { it.run() }.build())
    }

    @Test fun onlySuccessfulAndCompleteChecksCanWithdrawMandatory() = runBlocking {
        val old = AndroidUpdateUiState(isRequired = true, update = update().copy(isForced = true))
        suspend fun checkPolicy(response: String, status: Int = 200): AndroidUpdateUiState {
            val api = BackendApiClient(OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("test").body(response.toResponseBody()).build()
            }.build(), "https://updates.example")
            return coordinator(api).loadState(old, AppLanguage.RU)
        }
        val optional = """{"update_available":true,"version_code":${update().versionCode},"is_forced":false,
            "architecture":"arm64-v8a","apk_url":"/v1/app/android-releases/test.apk"}"""
        val current = checkPolicy(optional)
        assertNotNull(current.update)
        assertFalse(current.requiresUpdate)
        assertFalse(checkPolicy("""{"update_available":false}""").requiresUpdate)
        assertTrue(checkPolicy("""{"detail":"unavailable"}""", 503).requiresUpdate)
        assertTrue(checkPolicy("""{}""").requiresUpdate)
        assertTrue(checkPolicy("""{"update_available":true,"is_forced":false}""").requiresUpdate)
        assertTrue(checkPolicy("""{"update_available":false,"is_forced":true}""").requiresUpdate)
    }

    @Test fun unavailablePackageManagerDoesNotRequestAnOlderMandatoryApk() {
        val repository = SettingsRepository(object : ContextWrapper(app) {
            override fun getPackageManager(): PackageManager = error("package manager unavailable")
        })
        assertEquals(BuildConfig.VERSION_CODE.toLong(), repository.currentAppVersionCode())
        assertEquals(BuildConfig.VERSION_NAME, repository.currentAppVersionName())
    }

    @Test fun closingTheUiObserverKeepsOnePersistentDownloadQueued() = runBlocking {
        val manager = WorkManager.getInstance(app)
        val update = update()
        AndroidUpdateWorker.enqueue(app, update, "device")
        val before = manager.getWorkInfosForUniqueWork(AndroidUpdateWorker.WORK_NAME).get(5, TimeUnit.SECONDS).single()
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        uiScope.launch { manager.getWorkInfosForUniqueWorkFlow(AndroidUpdateWorker.WORK_NAME).collect() }
        uiScope.cancel()
        AndroidUpdateWorker.enqueue(app, update, "device")
        val restored = manager.getWorkInfosForUniqueWork(AndroidUpdateWorker.WORK_NAME).get(5, TimeUnit.SECONDS).single()
        assertEquals(before.id, restored.id)
        assertEquals(WorkInfo.State.ENQUEUED, restored.state)
        manager.cancelUniqueWork(AndroidUpdateWorker.WORK_NAME).result.get(5, TimeUnit.SECONDS)
        Unit
    }

    @Test fun newerOfferReplacesOlderQueuedWorkAndNeverInheritsItsState() = runBlocking {
        val manager = WorkManager.getInstance(app)
        val older = update()
        val newer = older.copy(versionCode = older.versionCode + 1, versionName = "9999.1")
        AndroidUpdateWorker.enqueue(app, older, "device")
        val oldItems = manager.getWorkInfosForUniqueWork(AndroidUpdateWorker.WORK_NAME).get(5, TimeUnit.SECONDS)
        val oldWork = checkNotNull(AndroidUpdateWorker.matchingWork(oldItems, older, "device"))
        assertEquals(WorkInfo.State.ENQUEUED, oldWork.state)
        assertNull(AndroidUpdateWorker.matchingWork(oldItems, newer, "device"))
        assertNull(AndroidUpdateWorker.matchingWork(oldItems, older.copy(architecture = "universal"), "device"))
        assertNull(AndroidUpdateWorker.matchingWork(oldItems, older, "another-device"))
        AndroidUpdateWorker.enqueue(app, newer, "device")
        val items = manager.getWorkInfosForUniqueWork(AndroidUpdateWorker.WORK_NAME).get(5, TimeUnit.SECONDS)
        val work = checkNotNull(AndroidUpdateWorker.matchingWork(items, newer, "device"))
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertNotEquals(oldWork.id, work.id)
        assertTrue(items.none { it.id == oldWork.id && !it.state.isFinished })
        assertNull(AndroidUpdateWorker.matchingWork(listOf(oldWork), newer, "device"))
        manager.cancelUniqueWork(AndroidUpdateWorker.WORK_NAME).result.get(5, TimeUnit.SECONDS)
        Unit
    }

    @Test fun downloadCompletesWithoutOpeningInstallerAndRemainsReadyAcrossCoordinatorRecreation() = runBlocking {
        val bytes = "verified apk payload".toByteArray()
        val api = BackendApiClient(OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody()).build()
        }.build(), "https://updates.example")
        val coordinator = coordinator(api)
        val offered = update().copy(apkSizeBytes = bytes.size.toLong())
        val file = coordinator.download(offered) {}
        assertArrayEquals(bytes, file.readBytes())
        assertNull(Shadows.shadowOf(app).nextStartedActivity)
        val work = WorkInfo(java.util.UUID.randomUUID(), WorkInfo.State.SUCCEEDED, emptySet(),
            outputData = androidx.work.workDataOf("version_code" to update().versionCode, "filename" to file.name))
        assertEquals(file, coordinator(api).readyFile(work, offered))
        assertTrue(file.delete())
    }

    @Test fun anOlderCachedDownloadCannotSatisfyTheCurrentMandatoryUpdate() {
        val directory = File(app.cacheDir, "android_updates").apply { mkdirs() }
        val downloaded = update().copy(apkSha256 = "a".repeat(64))
        val file = File(directory, AndroidUpdateCachePolicy.fileName(downloaded)).apply { writeText("old APK") }
        try {
            val work = WorkInfo(java.util.UUID.randomUUID(), WorkInfo.State.SUCCEEDED, emptySet(),
                outputData = androidx.work.workDataOf(
                    "version_code" to downloaded.versionCode,
                    "filename" to file.name,
                    "sha256" to "a".repeat(64),
                ))
            val coordinator = coordinator(BackendApiClient())
            assertEquals(file, coordinator.readyFile(work, downloaded))
            assertNull(coordinator.readyFile(work,
                downloaded.copy(versionCode = downloaded.versionCode + 1, versionName = "9999.1", isForced = true)))
            assertNull(coordinator.readyFile(work, downloaded.copy(architecture = "universal")))
            assertNull(coordinator.readyFile(work, downloaded.copy(apkSha256 = "b".repeat(64))))
        } finally {
            file.delete()
        }
    }

    @Test fun cleanupUsesVersionCodeAndKeepsHotfixWithInstalledVersionNameAndItsPart() {
        val directory = File(app.cacheDir, "android_updates").apply { mkdirs() }
        val current = update().copy(versionName = BuildConfig.VERSION_NAME, versionCode = BuildConfig.VERSION_CODE.toLong())
        val next = current.copy(versionCode = current.versionCode + 1, apkSha256 = "a".repeat(64))
        val names = listOf(current, next, next.copy(versionCode = next.versionCode + 1),
            next.copy(architecture = "universal"), next.copy(apkSha256 = "b".repeat(64)),
            next.copy(apkUrl = "/another.apk")).map(AndroidUpdateCachePolicy::fileName)
        assertEquals(names.size, names.distinct().size)
        assertEquals(names[1], AndroidUpdateCachePolicy.fileName(next.copy(apkSha256 = "A".repeat(64), isForced = true)))
        val files = names.flatMap { name ->
            listOf(File(directory, name), File(directory, "$name.part"))
        }.onEach { it.writeText("payload") }
        try {
            coordinator(BackendApiClient()).clearSameOrOlderCachedApks()
            AndroidUpdateInstalledReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertTrue(files.take(2).none { it.exists() })
            assertTrue(files.drop(2).all { it.readText() == "payload" })
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test fun packageReplacementDeletesInstalledApksAndPartsButKeepsANewerDownload() {
        val directory = File(app.cacheDir, "android_updates").apply { mkdirs() }
        val installed = File(directory, "Noki Vpn-${BuildConfig.VERSION_NAME}-arm64-v8a.apk").apply { writeText("apk") }
        val partial = File(directory, "Noki Vpn-0.1-arm64-v8a.apk.part").apply { writeText("part") }
        val newer = File(directory, "Noki Vpn-9999.0-arm64-v8a.apk.part").apply { writeText("new") }
        AndroidUpdateInstalledReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFalse(installed.exists())
        assertFalse(partial.exists())
        assertTrue(newer.exists())
        assertTrue(newer.delete())
    }

    private fun coordinator(api: BackendApiClient) = AndroidUpdateCoordinator(app, SettingsRepository(app), api,
        object : AuthenticatedCallRunner {
            override suspend fun <T> run(block: suspend (String) -> T): T = block("test-token")
        }, {})

    private fun update() = AndroidUpdateInfo(BuildConfig.VERSION_CODE.toLong() + 1, "9999.0",
        architecture = "arm64-v8a", apkUrl = "/v1/app/android-releases/test.apk")
}
