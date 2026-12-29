package com.noki.vpn.data

object AppDiagnosticRedactor {
    private const val SECRET_KEY =
        "access_?token|refresh_?token|token|password|private_?key|secret|uuid|device_?(?:key|nonce|signature)|vpn_?secret"
    private val authorizationBearerPattern =
        Regex("""(?i)(Authorization\s*:\s*Bearer\s+)([^;\s,]+)""")
    private val jsonSecretPattern =
        Regex(
            "\"(?i:($SECRET_KEY))\"\\s*:\\s*\"(?:\\\\.|[^\"\\\\])*+\"",
        )
    private val keyValueSecretPattern =
        Regex(
            """(?i)\b($SECRET_KEY)\b\s*[:=]\s*([^;\s,]+)""",
        )
    private val jwtPattern = Regex("""(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]*(?![A-Za-z0-9_-])""")
    private val uuidPattern =
        Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""")

    fun redact(value: String): String {
        if (value.isBlank()) return value
        return value
            .replace(authorizationBearerPattern) { match ->
                "${match.groupValues[1]}<redacted>"
            }
            .replace(jsonSecretPattern) { match ->
                "\"${match.groupValues[1]}\":\"<redacted>\""
            }
            .replace(keyValueSecretPattern) { match ->
                "${match.groupValues[1]}=<redacted>"
            }
            .replace(jwtPattern, "<redacted>")
            .replace(uuidPattern, "<redacted>")
    }

    fun redactNullable(value: String?): String? =
        value?.let(::redact)
}
