package com.noki.vpn.vpn

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnReleaseDiagnosticLoggingContractTest {
    private val vpn = File("src/main/java/com/noki/vpn/vpn")
    private val source = vpn.resolve("VpnReadinessProbes.kt").readText()
    private val service = vpn.resolve("AppVpnService.kt").readText()

    @Test
    fun `readiness diagnostics use the user logging policy in release builds`() {
        val readiness = source
            .substringAfter("suspend fun measureRuntimeReadiness", "")
            .substringBefore("private fun readinessDiagnosticDetails")
        val recorder = service
            .substringAfter("private fun recordDiagnostic(", "")
            .substringBefore("\n    }")

        assertTrue(service.substringAfter("VpnReadinessProbes(", "").substringBefore("diagnostic = ::recordDiagnostic")
            .contains("SettingsRepository(this)"))
        assertTrue(service.contains("diagnostic = ::recordDiagnostic"))
        assertTrue(readiness.contains("readinessDiagnosticDetails("))
        assertTrue(recorder.contains("repository.recordAppLog("))
        assertFalse(readiness.contains("if (BuildConfig.DIAGNOSTIC_LOGGING)"))
        assertFalse(recorder.contains("if (!BuildConfig.DIAGNOSTIC_LOGGING) return"))
    }

    @Test
    fun `readiness logs only the diagnostic view of the underlying network`() {
        val diagnostic = source.substringAfter("private fun readinessDiagnosticDetails(", "")
            .substringBefore("\n    }")
        assertTrue(diagnostic.contains("currentSnapshot()?.details"))
        assertFalse(diagnostic.contains("dnsSignature"))
        assertFalse(diagnostic.contains("hostAddress"))
        assertFalse(diagnostic.contains("privateDnsServerName"))
    }

    @Test
    fun `readiness uses one native operation with the complete target budget`() {
        val readiness = source.substringAfter("private suspend fun measureReadinessInSlot(", "")
            .substringBefore("private fun readinessDiagnosticDetails")
        val timed = source.substringAfter("private suspend fun runTimedProbe(", "")
            .substringBefore("private suspend fun measureReadinessInSlot(")
        val prepare = "prepareReadinessCandidates(connectedTargets.map { it.url }, budgetMs, watchdog)"
        assertTrue(readiness.contains(prepare))
        assertTrue(readiness.substringAfter(prepare).contains("runTimedProbe(probe, budgetMs)"))
        assertTrue(readiness.split("prepareReadinessCandidates(").size == 2)
        assertTrue(timed.contains("withTimeoutOrNull(budgetMs)"))
        assertTrue(timed.split("awaitNativeProbe(").size == 2)
        assertTrue(timed.contains("probe.measure()"))
        assertTrue(timed.contains("cancel = probe.cancel"))
        assertFalse(readiness.contains("remainingMillis /"))
        val loader = javaClass.classLoader
        val server = Class.forName("io.nekohasekai.libbox.CommandServer", false, loader)
        for (method in listOf("prepareReadinessCandidates", "prepareWatchdogCandidates")) {
            server.getMethod(method, String::class.java,
                Class.forName("io.nekohasekai.libbox.StringIterator", false, loader), Long::class.javaPrimitiveType)
        }
        val measurement = Class.forName("io.nekohasekai.libbox.Measurement", false, loader)
        measurement.getMethod("run")
        measurement.getMethod("cancel")
    }
}
