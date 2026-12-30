package com.auraspace.app.ai

import com.auraspace.app.model.UiNodeSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObservationRedactorTest {

    @Test
    fun `redact masks bearer tokens headers jwts api keys and url credentials`() {
        val raw = buildString {
            appendLine("Authorization: Bearer super_secret_token_value_123456")
            appendLine("Cookie: sessionid=abcdef1234567890")
            appendLine("jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.abc123signature")
            appendLine("openai=sk-proj-abcdefghijklmnopqrstuvwxyz1234")
            appendLine("gemini=AIzaSyDummyKeyValue12345678901234567890")
            appendLine("groq=gsk_1234567890abcdefghijklmnop")
            appendLine("github=ghp_1234567890abcdefghijklmnopqr")
            appendLine("url=https://alice:mySecretPass@example.com/path")
            appendLine("password=MyPassword99")
        }

        val redacted = ObservationRedactor.redact(raw, listOf("custom_secret_key_987654"))

        assertFalse(redacted.contains("super_secret_token_value_123456"))
        assertFalse(redacted.contains("sessionid=abcdef1234567890"))
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(redacted.contains("sk-proj-"))
        assertFalse(redacted.contains("AIzaSy"))
        assertFalse(redacted.contains("gsk_123456"))
        assertFalse(redacted.contains("ghp_123456"))
        assertFalse(redacted.contains("alice:mySecretPass"))
        assertFalse(redacted.contains("MyPassword99"))
        assertTrue(redacted.contains("[REDACTED_CREDENTIAL]"))
    }

    @Test
    fun `redact masks active configured secret values verbatim`() {
        val raw = "Error calling endpoint with key my_live_custom_token_42 in payload"
        val redacted = ObservationRedactor.redact(raw, listOf("my_live_custom_token_42"))
        assertFalse(redacted.contains("my_live_custom_token_42"))
        assertTrue(redacted.contains("[REDACTED_CREDENTIAL]"))
    }

    @Test
    fun `sanitizeUiNodes masks editable password fields and credentials inside node labels`() {
        val nodes = listOf(
            UiNodeSummary(
                label = "hunter2secret",
                kind = "password",
                x = 500,
                y = 400,
                bounds = "[10,10,200,50]",
                resourceId = "login_password",
                editable = true
            ),
            UiNodeSummary(
                label = "Token sk-ant-abcdefghijklmnopqrstuv",
                kind = "text",
                x = 500,
                y = 600,
                bounds = "[10,60,200,100]",
                href = "https://user:pass123@portal.example.com/auth",
                editable = false
            )
        )

        val sanitized = ObservationRedactor.sanitizeUiNodes(nodes)
        assertEquals("[REDACTED_SECRET_FIELD]", sanitized[0].label)
        assertFalse(sanitized[1].label.contains("sk-ant-"))
        assertFalse(sanitized[1].href.contains("pass123"))
    }

    @Test
    fun `redactTextForToolLog masks password arguments on fill_field`() {
        val summary = """{"selector":"#password","text":"TopSecretPass123"}"""
        val redacted = ObservationRedactor.redactTextForToolLog("fill_field", summary)
        assertFalse(redacted.contains("TopSecretPass123"))
        assertTrue(redacted.contains("[REDACTED_CREDENTIAL]"))
    }
}
