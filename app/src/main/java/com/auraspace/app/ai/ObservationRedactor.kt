package com.auraspace.app.ai

import com.auraspace.app.model.UiNodeSummary

/**
 * Redacts credentials, session cookies, tokens, passwords, and configured API keys
 * before any DOM, Accessibility tree, page text, or error snippet reaches an AI model or log.
 */
object ObservationRedactor {

    private const val MASK = "[REDACTED_CREDENTIAL]"

    private val bearerRegex = Regex("""(?i)\b(Bearer|Basic|Token)\s+[A-Za-z0-9._~+/=-]{10,}""")
    private val headerSecretRegex = Regex("""(?im)^((?:authorization|x-api-key|x-goog-api-key|set-cookie|cookie)\s*:\s*).+$""")
    private val jwtRegex = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{6,}\b""")
    private val providerKeyRegex = Regex(
        """\b(sk-(?:proj-|ant-|or-v1-)?[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|gsk_[A-Za-z0-9]{16,}|gh[pous]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|hf_[A-Za-z0-9]{16,}|xox[baprs]-[A-Za-z0-9-]{12,}|AKIA[0-9A-Z]{16})\b"""
    )
    private val urlUserInfoRegex = Regex("""(https?://)[^/\s:@]+:[^/\s@]+@""", RegexOption.IGNORE_CASE)
    private val kvSecretRegex = Regex(
        """(?i)\b(api_key|apikey|access_token|refresh_token|id_token|client_secret|password|passwd|secret_key|session_token|csrf_token)\b\s*[:=]\s*["']?[A-Za-z0-9._~+/=-]{6,}["']?"""
    )

    private val sensitiveFieldKeywords = listOf(
        "password", "passwd", "passcode", "pin_code", "pincode", "cvv", "cvc",
        "secret", "api_key", "apikey", "auth_token", "access_token", "private_key",
        "one-time-code", "otp_input", "credit-card", "cc-number", "cc-csc"
    )

    fun isSensitiveFieldHint(vararg hints: String): Boolean {
        val combined = hints.joinToString(" ").lowercase()
        if (combined.isBlank()) return false
        return sensitiveFieldKeywords.any { it in combined }
    }

    fun redact(raw: String, activeSecrets: Collection<String> = emptyList()): String {
        if (raw.isEmpty()) return raw
        var out = raw
        for (secret in activeSecrets) {
            val clean = secret.trim()
            if (clean.length >= 8 && clean in out) {
                out = out.replace(clean, MASK)
            }
        }
        out = urlUserInfoRegex.replace(out, "$1$MASK@")
        out = headerSecretRegex.replace(out, "$1$MASK")
        out = bearerRegex.replace(out) { m -> "${m.groupValues[1]} $MASK" }
        out = jwtRegex.replace(out, MASK)
        out = providerKeyRegex.replace(out, MASK)
        out = kvSecretRegex.replace(out) { m -> "${m.groupValues[1]}=$MASK" }
        return out
    }

    fun sanitizeUiNodes(
        nodes: List<UiNodeSummary>,
        activeSecrets: Collection<String> = emptyList()
    ): List<UiNodeSummary> {
        return nodes.map { node ->
            val sensitive = isSensitiveFieldHint(node.resourceId, node.selector, node.kind)
            val safeLabel = if (sensitive && node.editable) {
                "[REDACTED_SECRET_FIELD]"
            } else {
                redact(node.label, activeSecrets)
            }
            val safeHref = if (node.href.isNotBlank()) redact(node.href, activeSecrets) else ""
            node.copy(label = safeLabel, href = safeHref)
        }
    }

    fun redactTextForToolLog(
        toolName: String,
        argsSummary: String,
        activeSecrets: Collection<String> = emptyList()
    ): String {
        val cleanTool = toolName.trim().lowercase()
        var out = redact(argsSummary, activeSecrets)
        if ((cleanTool == "type_text" || cleanTool == "fill_field" || cleanTool == "fill") &&
            isSensitiveFieldHint(out)
        ) {
            out = out.replace(Regex("""("text"\s*:\s*)"[^"]*""""), """$1"$MASK"""")
        }
        return out
    }
}
