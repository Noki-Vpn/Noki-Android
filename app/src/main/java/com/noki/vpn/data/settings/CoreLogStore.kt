package com.noki.vpn.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

internal class CoreLogStore private constructor(private val journal: AtomicFile) {
    internal class Capture(val owner: String?, val onLevelChanged: (String) -> Unit, val onConsentChanged: () -> Unit)
    internal data class Batch(val attachments: List<AppLogAttachment>, val generation: Long, val lastSequence: Long)

    private data class Consent(val owner: String?, val level: String) {
        val enabled: Boolean get() = owner != null && level != "off"
    }

    private data class Entry(val sequence: Long, val line: String) {
        val bytes = line.toByteArray(Charsets.UTF_8).size + 1
    }

    private data class JournalSnapshot(
        val generation: Long, val revision: Long, val owner: String, val uploadedThrough: Long, val entries: List<Entry>,
    )

    val uploadLock = Mutex()
    private val worker = CoroutineScope(Dispatchers.IO)
    private val diskLock = Any()
    private val entries = ArrayDeque<Entry>()
    private var bytes = 0
    private var nextSequence = 0L
    private var uploadedThrough = 0L
    @Volatile private var generation = 0L
    @Volatile private var journalRevision = 0L
    private var capture: Capture? = null
    private var consent: Consent? = null
    private var writePending = false

    @Synchronized
    fun invalidate() {
        consent = null
        generation++
        entries.clear()
        bytes = 0
        nextSequence = 0
        uploadedThrough = 0
        synchronized(diskLock) { journal.delete() }
        capture?.let {
            it.onConsentChanged()
            it.onLevelChanged("off")
        }
        capture = null
    }

    @Synchronized
    fun applySettings(settings: StoredSettings) {
        val next = Consent(owner(settings), when {
            settings.advancedSettings.connectionLogsEnabled -> "info"
            settings.advancedSettings.errorLogsEnabled -> "error"
            else -> "off"
        })
        val previous = consent
        if (previous == next) return
        generation++
        consent = next
        if (!next.enabled || previous?.owner != next.owner) {
            entries.clear()
            bytes = 0
            nextSequence = 0
            uploadedThrough = 0
            synchronized(diskLock) {
                if (previous == null && next.enabled) restore(checkNotNull(next.owner))
                else journal.delete()
            }
        }
        if (next.enabled && entries.isNotEmpty()) scheduleWrite()
        capture?.let { active ->
            active.onConsentChanged()
            worker.launch {
                synchronized(this@CoreLogStore) {
                    if (consent == next && capture === active) {
                        active.onLevelChanged(next.level.takeIf { active.owner == next.owner && next.enabled } ?: "off")
                    }
                }
            }
        }
    }

    @Synchronized
    fun attach(settings: StoredSettings, onLevelChanged: (String) -> Unit, onConsentChanged: () -> Unit): Capture {
        applySettings(settings)
        return Capture(owner(settings), onLevelChanged, onConsentChanged).also { attached ->
            capture = attached
            val current = checkNotNull(consent)
            onLevelChanged(current.level.takeIf { current.enabled } ?: "off")
        }
    }

    @Synchronized
    fun detach(owner: Capture?) {
        if (capture === owner) capture = null
    }

    @Synchronized
    fun withConsent(owner: Capture?, action: (Long) -> Unit) {
        val current = consent ?: return
        if (owner == null || owner !== capture || owner.owner != current.owner || !current.enabled) return
        action(generation)
    }

    @Synchronized
    fun isCurrentConsent(expectedGeneration: Long): Boolean =
        generation == expectedGeneration && consent?.enabled == true

    @Synchronized
    fun append(owner: Capture?, raw: String) {
        withConsent(owner) {
            val line = summarize(raw, checkNotNull(consent).level) ?: return@withConsent
            val now = System.currentTimeMillis()
            nextSequence = maxOf(nextSequence + 1, now * 1000)
            add(Entry(nextSequence, "${Instant.ofEpochMilli(now)} $line"))
            scheduleWrite()
        }
    }

    @Synchronized
    fun snapshot(settings: StoredSettings, token: String, deviceId: String?, manual: Boolean): Batch? {
        val current = consent ?: return null
        if (!current.enabled || current.owner != owner(settings) || settings.backendDeviceId != deviceId ||
            settings.backendAccessToken != token ||
            !AppDiagnosticLogPolicy.shouldStoreAppLog(settings.advancedSettings, diagnosticBuild = false) ||
            (!manual && !AppDiagnosticLogPolicy.shouldUploadAutomatically(settings.advancedSettings))) return null
        val cutoff = (System.currentTimeMillis() - TimeUnit.DAYS.toMillis(AppLogStore.RETENTION_DAYS)) * 1000
        val selected = entries.asReversed().takeWhile { it.sequence >= cutoff }
            .filter { manual || it.sequence > uploadedThrough }
        if (selected.isEmpty()) return null
        val files = mutableListOf<AppLogAttachment>()
        var index = 0
        for (name in listOf("core.log", "core.log.1")) {
            val start = index
            var size = 0
            while (index < selected.size && size + selected[index].bytes <= MAX_ATTACHMENT_BYTES) {
                size += selected[index++].bytes
            }
            if (index > start) files += AppLogAttachment(name,
                selected.subList(start, index).asReversed().joinToString("\n", postfix = "\n") { it.line })
        }
        return files.takeIf { it.isNotEmpty() }?.let { Batch(it, generation, selected.first().sequence) }
    }

    @Synchronized
    fun markUploaded(batch: Batch) {
        if (batch.generation != generation || batch.lastSequence <= uploadedThrough) return
        uploadedThrough = batch.lastSequence
        scheduleWrite()
    }

    private fun add(entry: Entry) {
        val cutoff = (System.currentTimeMillis() - TimeUnit.DAYS.toMillis(AppLogStore.RETENTION_DAYS)) * 1000
        if (entry.sequence < cutoff || entry.bytes > MAX_ATTACHMENT_BYTES) return
        while (entries.isNotEmpty() && (bytes + entry.bytes > MAX_ATTACHMENT_BYTES * 2 ||
                entries.first().sequence < cutoff || entries.size >= MAX_LINES)) {
            bytes -= entries.removeFirst().bytes
        }
        entries.addLast(entry)
        bytes += entry.bytes
        nextSequence = maxOf(entry.sequence, nextSequence)
    }

    private fun restore(expectedOwner: String) {
        val restored = runCatching {
            journal.openRead().use { input ->
                val data = ByteArray(MAX_ATTACHMENT_BYTES * 2 + MAX_LINES * 24)
                var size = 0
                while (size < data.size) {
                    val read = input.read(data, size, data.size - size)
                    if (read < 0) break
                    size += read
                }
                String(data, 0, size, Charsets.UTF_8).lineSequence().toList()
            }
        }.getOrNull()
        if (restored == null || restored.firstOrNull() != expectedOwner) {
            journal.delete()
            return
        }
        uploadedThrough = restored.getOrNull(1)?.toLongOrNull() ?: 0L
        for (row in restored.drop(2)) {
            val sequence = row.substringBefore('\t').toLongOrNull() ?: continue
            val line = row.substringAfter('\t', "")
            if (line.isNotEmpty()) add(Entry(sequence, line))
        }
    }

    private fun scheduleWrite() {
        if (writePending) return
        writePending = true
        worker.launch {
            delay(1_000)
            val snapshot = synchronized(this@CoreLogStore) {
                writePending = false
                val current = consent?.takeIf(Consent::enabled) ?: return@synchronized null
                JournalSnapshot(generation, ++journalRevision, checkNotNull(current.owner), uploadedThrough, entries.toList())
            } ?: return@launch
            val payload = buildString {
                appendLine(snapshot.owner)
                appendLine(snapshot.uploadedThrough)
                for (entry in snapshot.entries) append(entry.sequence).append('\t').appendLine(entry.line)
            }
            synchronized(diskLock) {
                if (generation != snapshot.generation || journalRevision != snapshot.revision) return@synchronized
                runCatching {
                    val output = journal.startWrite()
                    try {
                        output.write(payload.toByteArray(Charsets.UTF_8))
                        journal.finishWrite(output)
                    } catch (error: Exception) {
                        journal.failWrite(output)
                        throw error
                    }
                }
            }
        }
    }

    companion object {
        const val PREFIX = "noki_core_log_v1 "
        const val MAX_ATTACHMENT_BYTES = 192 * 1024
        private const val MAX_LINES = 4096
        private var shared: Pair<File, CoreLogStore>? = null

        @Synchronized
        fun forContext(context: Context): CoreLogStore {
            val file = File(context.noBackupFilesDir, "core-logs/tail")
            return shared?.takeIf { it.first == file }?.second
                ?: CoreLogStore(AtomicFile(file)).also { shared = file to it }
        }

        private fun owner(settings: StoredSettings): String? {
            val userId = settings.userProfile.backendUserId
            val deviceId = settings.backendDeviceId
            if (!settings.isAuthenticated || settings.backendAccessToken.isNullOrBlank() ||
                userId.isBlank() || deviceId.isBlank()) return null
            return MessageDigest.getInstance("SHA-256").digest("$userId\u0000$deviceId".toByteArray())
                .joinToString("") { "%02x".format(it) }
        }

        private val ansiColor = Regex("\u001b\\[[0-9;]{1,16}m")
        private val eventHeader = Regex(
            """^(?:[a-z]+(?:\[-?\d{1,10}\])? )?(?:\[\d{1,10} (\d{1,3}ms|\d{1,2}\.\d{1,2}s|\d{1,6}m\d{1,2}s)\] )?""" +
                """((?:inbound|outbound|endpoint)/(?:tun|direct|vless|hysteria2|nokinv|naive|wireguard)|dns(?:/transport/(?:local|tcp|udp))?|router|network)(?:\[([a-z0-9_-]{1,64})\])?:"""
        )
        private val allowedTags = setOf("proxy", "bootstrap", "youtube-ru")
        private val markers = listOf("missing ipv6 local address", "missing ipv4 local address", "outbound not found",
            "no available network interface", "network is unreachable", "no route to host", "cannot assign requested address",
            "connection reset", "connection refused", "deadline exceeded", "network unreachable",
            "context canceled", "broken pipe", "handshake", "timed out", "timeout", "lookup failed",
            "exchange failed", "connection to", "connection from", "network changed", "updated default interface")

        // Persist recognized technical metadata from native messages, never arbitrary text or targets.
        internal fun summarize(raw: String, permittedLevel: String): String? {
            if (!raw.startsWith(PREFIX)) return null
            val event = raw.removePrefix(PREFIX)
            val level = event.substringBefore(' ')
            if (level !in setOf("error", "warn", "info") || permittedLevel == "off" ||
                (permittedLevel == "error" && level != "error")) return null
            val safe = AppDiagnosticRedactor.redact(event.substringAfter(' ', "").take(2048))
                .replace(ansiColor, "").lowercase()
            val header = eventHeader.find(safe)?.groupValues
            val source = header?.get(2) ?: "core"
            val tag = header?.get(3)?.takeIf(allowedTags::contains)
            val elapsed = header?.get(1)?.takeIf(String::isNotEmpty)
            val marker = markers.firstOrNull(safe::contains) ?: return null
            return buildString {
                append(level).append(' ').append(source)
                if (tag != null) append('[').append(tag).append(']')
                if (elapsed != null) append(' ').append(elapsed)
                append(' ').append(marker)
            }
        }
    }
}
