package com.noki.vpn

import java.util.Locale

object InviteCodeFormatter {
    fun format(value: String): String {
        val compact = value
            .uppercase(Locale.ROOT)
            .filter { it in 'A'..'Z' || it in '0'..'9' }
            .take(10)
        return compact.chunked(5).joinToString("-")
    }
}

internal object DevicePairingLink {
    private const val WEB_PREFIX = "https://noki.ykino.tech/pair#"
    private const val APP_PREFIX = "noki://pair/"
    private val idPattern = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}", RegexOption.IGNORE_CASE)

    fun payload(pairingId: String): String {
        require(idPattern.matches(pairingId))
        return WEB_PREFIX + pairingId
    }

    fun parse(value: String): String? {
        val id = when {
            value.startsWith(WEB_PREFIX) -> value.removePrefix(WEB_PREFIX)
            value.startsWith(APP_PREFIX) -> value.removePrefix(APP_PREFIX)
            else -> return null
        }
        return id.takeIf(idPattern::matches)?.lowercase(Locale.ROOT)
    }
}
