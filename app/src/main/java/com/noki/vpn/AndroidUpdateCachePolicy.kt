package com.noki.vpn

import java.io.File
import java.security.MessageDigest
import java.util.Locale

internal object AndroidUpdateCachePolicy {
    private val cacheName = Regex("""Noki-([0-9]+)-[A-Za-z0-9._-]+-[a-f0-9]{64}\.apk""")

    fun clearInstalledApks(context: android.content.Context) {
        File(context.cacheDir, "android_updates").listFiles()
            ?.filter { shouldDeleteCachedApk(it) }
            ?.forEach { it.delete() }
    }

    fun offerDigest(update: AndroidUpdateInfo, deviceId: String): String {
        val identity = listOf(update.versionCode.toString(), update.versionName, update.architecture,
            update.apkUrl, update.apkSha256.orEmpty().trim().lowercase(Locale.ROOT),
            update.apkSizeBytes?.toString().orEmpty(), deviceId)
            .joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun fileName(update: AndroidUpdateInfo): String {
        val abi = update.architecture.replace(Regex("[^A-Za-z0-9._-]"), "_").take(32).ifEmpty { "universal" }
        return "Noki-${update.versionCode}-$abi-${offerDigest(update, deviceId = "")}.apk"
    }

    fun cachedVersionName(fileName: String): String? {
        val payload = fileName
            .removePrefix("Noki Vpn-")
            .takeIf { it != fileName }
            ?.removeSuffix(".apk")
            ?: return null
        val architectureSuffixes = listOf(
            "-arm64-v8a",
            "-armeabi-v7a",
            "-x86_64",
            "-universal",
        )
        return architectureSuffixes.firstNotNullOfOrNull { suffix ->
            payload.takeIf { it.endsWith(suffix) }?.removeSuffix(suffix)
        }
    }

    private fun shouldDeleteCachedApk(file: File): Boolean {
        val name = file.name.removeSuffix(".part")
        if (!file.isFile || !name.endsWith(".apk", ignoreCase = true)) return false
        // A running worker can only download a versionCode newer than this installation.
        val code = cacheName.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()
        if (code != null) return code <= BuildConfig.VERSION_CODE.toLong()
        val legacyName = cachedVersionName(name) ?: return false
        return compareVersionNames(legacyName, BuildConfig.VERSION_NAME) <= 0
    }

    fun compareVersionNames(left: String, right: String): Int {
        val leftParts = left.split('.', '-', '_')
        val rightParts = right.split('.', '-', '_')
        val maxSize = maxOf(leftParts.size, rightParts.size)
        for (index in 0 until maxSize) {
            val leftPart = leftParts.getOrNull(index).orEmpty()
            val rightPart = rightParts.getOrNull(index).orEmpty()
            val leftNumber = leftPart.toIntOrNull()
            val rightNumber = rightPart.toIntOrNull()
            val comparison = when {
                leftNumber != null && rightNumber != null -> leftNumber.compareTo(rightNumber)
                else -> leftPart.compareTo(rightPart)
            }
            if (comparison != 0) return comparison
        }
        return 0
    }
}
