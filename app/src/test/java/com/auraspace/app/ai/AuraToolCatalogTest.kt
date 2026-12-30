package com.auraspace.app.ai

import com.auraspace.app.model.AgentActionType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AuraToolCatalogTest {

    @Test
    fun `all tool declaration builders emit valid schemas with required autonomous tools`() {
        val requiredNames = setOf(
            "read_page", "extract_links", "click_element", "fill_field",
            "open_link", "switch_app", "return_to_previous_app", "navigate",
            "manage_tabs_or_dialog", "wait_for_content", "verify_state",
            "record_task_note", "tap", "swipe", "report_bug", "done"
        )

        val geminiTools = AuraToolCatalog.buildGeminiRestToolsPayload()
        assertEquals(1, geminiTools.length())
        val geminiDecls = geminiTools.getJSONObject(0).getJSONArray("functionDeclarations")
        val geminiNames = (0 until geminiDecls.length()).map { i ->
            val decl = geminiDecls.getJSONObject(i)
            val params = decl.getJSONObject("parameters")
            assertEquals("OBJECT", params.getString("type"))
            assertTrue(params.has("properties"))
            assertTrue(params.has("required"))
            decl.getString("name")
        }.toSet()
        assertTrue(geminiNames.containsAll(requiredNames))

        val openAiTools = AuraToolCatalog.buildOpenAiToolsPayload()
        val openAiNames = (0 until openAiTools.length()).map { i ->
            val item = openAiTools.getJSONObject(i)
            assertEquals("function", item.getString("type"))
            val fn = item.getJSONObject("function")
            val params = fn.getJSONObject("parameters")
            assertEquals("object", params.getString("type"))
            fn.getString("name")
        }.toSet()
        assertTrue(openAiNames.containsAll(requiredNames))

        val anthropicTools = AuraToolCatalog.buildAnthropicToolsPayload()
        val anthropicNames = (0 until anthropicTools.length()).map { i ->
            val item = anthropicTools.getJSONObject(i)
            assertEquals("object", item.getJSONObject("input_schema").getString("type"))
            item.getString("name")
        }.toSet()
        assertTrue(anthropicNames.containsAll(requiredNames))

        val mcpTools = AuraToolCatalog.buildMcpToolsPayload()
        val mcpNames = (0 until mcpTools.length()).map { i ->
            val item = mcpTools.getJSONObject(i)
            assertEquals("object", item.getJSONObject("inputSchema").getString("type"))
            item.getString("name")
        }.toSet()
        assertTrue(mcpNames.containsAll(requiredNames))
    }

    @Test
    fun `parseDecisionFromToolArgs handles autonomous actions and coerces string types safely`() {
        val fillArgs = JSONObject()
            .put("index", "3")
            .put("selector", "#email")
            .put("label", "Email")
            .put("text", "qa@example.com")
            .put("submit", "true")
            .put("thought", "Entering email")
        val fillDecision = AuraToolCatalog.parseDecisionFromToolArgs("fill_field", fillArgs)
        assertEquals(AgentActionType.FILL_FIELD, fillDecision.action)
        assertEquals(3, fillDecision.elementIndex)
        assertEquals("#email", fillDecision.selector)
        assertEquals("qa@example.com", fillDecision.text)
        assertTrue(fillDecision.submit)

        val switchArgs = JSONObject()
            .put("target", "com.example.wallet")
            .put("thought", "Switch to wallet")
        val switchDecision = AuraToolCatalog.parseDecisionFromToolArgs("switch_app", switchArgs)
        assertEquals(AgentActionType.SWITCH_APP, switchDecision.action)
        assertEquals("com.example.wallet", switchDecision.targetUrlOrApp)

        val noteArgs = JSONObject()
            .put("key", "invoice_id")
            .put("value", "INV-9001")
            .put("thought", "Save ID")
        val noteDecision = AuraToolCatalog.parseDecisionFromToolArgs("record_task_note", noteArgs)
        assertEquals(AgentActionType.RECORD_TASK_NOTE, noteDecision.action)
        assertEquals("invoice_id", noteDecision.noteKey)
        assertEquals("INV-9001", noteDecision.text)
    }

    @Test
    fun `isMutatingAction separates read and verification tools from screen mutations`() {
        assertFalse(AuraToolCatalog.isMutatingAction("read_page"))
        assertFalse(AuraToolCatalog.isMutatingAction("extract_links"))
        assertFalse(AuraToolCatalog.isMutatingAction("verify_state"))
        assertFalse(AuraToolCatalog.isMutatingAction("record_task_note"))
        assertFalse(AuraToolCatalog.isMutatingAction("done"))

        assertTrue(AuraToolCatalog.isMutatingAction("click_element"))
        assertTrue(AuraToolCatalog.isMutatingAction("fill_field"))
        assertTrue(AuraToolCatalog.isMutatingAction("open_link"))
        assertTrue(AuraToolCatalog.isMutatingAction("switch_app"))
    }
}
