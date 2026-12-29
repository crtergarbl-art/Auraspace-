package com.auraspace.app.ai

import android.util.Log
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.Tool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject

const val GEMINI_TOOLS_LOG_TAG = "AuraGeminiTools"
const val MAX_TOOL_ROUNDS = 3

/**
 * Result returned by executing a real AuraSpace tool handler.
 * Sent back to Gemini inside `functionResponse.response`.
 */
data class ToolExecutionResult(
    val ok: Boolean,
    val status: String,
    val message: String,
    val uiChanged: Boolean = false,
    val afterUiSummary: String = "",
    val screenshotPath: String = ""
)

data class ToolCallTrace(
    val toolName: String,
    val callId: String?,
    val argsSummary: String,
    val handlerStatus: String,
    val modelReply: String = "",
    val usedNativeToolCall: Boolean = true
)

data class ToolTurnOutcome(
    val decision: AgentDecision,
    val executedViaTool: Boolean,
    val executionResult: ToolExecutionResult? = null,
    val modelFinalReply: String = "",
    val traces: List<ToolCallTrace> = emptyList()
)

data class ToolParamSpec(
    val name: String,
    val type: ParamType,
    val description: String,
    val required: Boolean = true,
    val enumValues: List<String> = emptyList()
)

enum class ParamType(val geminiRestType: String) {
    STRING("STRING"),
    NUMBER("NUMBER"),
    INTEGER("INTEGER")
}

data class AuraToolSpec(
    val name: String,
    val description: String,
    val params: List<ToolParamSpec>,
    val isMutatingScreenAction: Boolean = true
)

/**
 * Single source of truth for all AuraSpace Gemini tool declarations.
 * Produces strictly valid JSON Schema payloads for both:
 * 1. Gemini v1beta REST API (`tools[].functionDeclarations[]`)
 * 2. Firebase AI Logic Kotlin SDK (`Tool.functionDeclarations(...)`)
 */
object AuraToolCatalog {

    private val thoughtParam = ToolParamSpec(
        name = "thought",
        type = ParamType.STRING,
        description = "Brief reasoning about what is visible on screen and why this tool is called.",
        required = true
    )

    private val xParam = ToolParamSpec(
        name = "x",
        type = ParamType.NUMBER,
        description = "Normalized start X coordinate from 0 (left) to 1000 (right).",
        required = true
    )

    private val yParam = ToolParamSpec(
        name = "y",
        type = ParamType.NUMBER,
        description = "Normalized start Y coordinate from 0 (top) to 1000 (bottom).",
        required = true
    )

    private val x2Param = ToolParamSpec(
        name = "x2",
        type = ParamType.NUMBER,
        description = "Normalized end X coordinate from 0 (left) to 1000 (right).",
        required = true
    )

    private val y2Param = ToolParamSpec(
        name = "y2",
        type = ParamType.NUMBER,
        description = "Normalized end Y coordinate from 0 (top) to 1000 (bottom).",
        required = true
    )

    private val durationParam = ToolParamSpec(
        name = "durationMs",
        type = ParamType.INTEGER,
        description = "Duration in milliseconds (between 50 and 4000).",
        required = false
    )

    val specs: List<AuraToolSpec> = listOf(
        AuraToolSpec(
            name = "tap",
            description = "Tap once at normalized screen coordinates (x, y) to open buttons, links, tabs, or dialogs.",
            params = listOf(xParam, yParam, thoughtParam)
        ),
        AuraToolSpec(
            name = "double_tap",
            description = "Double-tap at normalized screen coordinates (x, y).",
            params = listOf(xParam, yParam, thoughtParam)
        ),
        AuraToolSpec(
            name = "long_press",
            description = "Press and hold at normalized coordinates (x, y) to open context menus or drag handles.",
            params = listOf(xParam, yParam, durationParam, thoughtParam)
        ),
        AuraToolSpec(
            name = "long_press_drag",
            description = "Press and hold at (x, y) then drag smoothly to (x2, y2).",
            params = listOf(xParam, yParam, x2Param, y2Param, thoughtParam)
        ),
        AuraToolSpec(
            name = "swipe",
            description = "Perform a natural curved swipe or scroll from (x, y) to (x2, y2).",
            params = listOf(xParam, yParam, x2Param, y2Param, durationParam, thoughtParam)
        ),
        AuraToolSpec(
            name = "fling",
            description = "Perform a fast fling gesture from (x, y) to (x2, y2) to scroll long lists quickly.",
            params = listOf(xParam, yParam, x2Param, y2Param, thoughtParam)
        ),
        AuraToolSpec(
            name = "pinch_in",
            description = "Zoom out around normalized center coordinates (x, y).",
            params = listOf(xParam, yParam, thoughtParam)
        ),
        AuraToolSpec(
            name = "pinch_out",
            description = "Zoom in around normalized center coordinates (x, y).",
            params = listOf(xParam, yParam, thoughtParam)
        ),
        AuraToolSpec(
            name = "type_text",
            description = "Tap an editable field at (x, y) and enter the specified text.",
            params = listOf(
                xParam,
                yParam,
                ToolParamSpec(
                    name = "text",
                    type = ParamType.STRING,
                    description = "Exact text string to type into the input field.",
                    required = true
                ),
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "press_back",
            description = "Navigate back or dismiss the active dialog, keyboard, or overlay.",
            params = listOf(thoughtParam)
        ),
        AuraToolSpec(
            name = "press_home",
            description = "Press the Android Home button to return to the launcher.",
            params = listOf(thoughtParam)
        ),
        AuraToolSpec(
            name = "capture_moment",
            description = "Request a fresh screenshot of the next frame to inspect a visual transition.",
            params = listOf(thoughtParam),
            isMutatingScreenAction = false
        ),
        AuraToolSpec(
            name = "wait",
            description = "Pause briefly to allow animations, network requests, or loading screens to finish.",
            params = listOf(
                ToolParamSpec(
                    name = "durationMs",
                    type = ParamType.INTEGER,
                    description = "Wait duration in milliseconds (250 to 2500).",
                    required = true
                ),
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "report_bug",
            description = "Log a structured QA bug finding with severity and concise defect summary.",
            params = listOf(
                ToolParamSpec(
                    name = "bugSeverity",
                    type = ParamType.STRING,
                    description = "Severity level of the defect.",
                    required = true,
                    enumValues = listOf("low", "medium", "high", "critical")
                ),
                ToolParamSpec(
                    name = "bugSummary",
                    type = ParamType.STRING,
                    description = "Clear one-sentence summary of the visual or functional bug.",
                    required = true
                ),
                thoughtParam
            ),
            isMutatingScreenAction = false
        ),
        AuraToolSpec(
            name = "done",
            description = "Mark the task or QA session complete once the goal has been achieved.",
            params = listOf(thoughtParam),
            isMutatingScreenAction = false
        )
    )

    private val specsByName: Map<String, AuraToolSpec> = specs.associateBy { it.name }

    val toolNames: List<String> = specs.map { it.name }

    fun isMutatingAction(toolName: String): Boolean {
        val normalized = toolName.trim().lowercase()
        val mapped = AgentActionType.fromRaw(normalized)
        return when (mapped) {
            AgentActionType.CAPTURE_MOMENT,
            AgentActionType.REPORT_BUG,
            AgentActionType.DONE -> false
            else -> specsByName[normalized]?.isMutatingScreenAction ?: true
        }
    }

    /**
     * Strictly valid Gemini v1beta REST `tools` array.
     * Uses uppercase Schema types (`OBJECT`, `NUMBER`, `INTEGER`, `STRING`), exact `properties`,
     * exact `required` arrays, and zero unsupported fields (no `$schema`, `additionalProperties`, `default`).
     */
    fun buildGeminiRestToolsPayload(): JSONArray {
        val declarations = JSONArray()
        for (spec in specs) {
            val propertiesObj = JSONObject()
            val requiredArr = JSONArray()
            for (param in spec.params) {
                val propSchema = JSONObject()
                    .put("type", param.type.geminiRestType)
                    .put("description", param.description)
                if (param.enumValues.isNotEmpty() && param.type == ParamType.STRING) {
                    val enumArr = JSONArray()
                    param.enumValues.forEach { enumArr.put(it) }
                    propSchema.put("enum", enumArr)
                }
                propertiesObj.put(param.name, propSchema)
                if (param.required) {
                    requiredArr.put(param.name)
                }
            }
            val parametersObj = JSONObject()
                .put("type", "OBJECT")
                .put("properties", propertiesObj)
                .put("required", requiredArr)

            declarations.put(
                JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                    .put("parameters", parametersObj)
            )
        }
        return JSONArray().put(JSONObject().put("functionDeclarations", declarations))
    }

    /**
     * Strictly valid OpenAI Chat Completions `tools` array.
     * Used across OpenRouter (`openrouter/free`), Groq, Cloudflare Workers AI, GitHub Models,
     * Hugging Face Router, Cerebras, Ollama, and OpenAI.
     */
    fun buildOpenAiToolsPayload(): JSONArray {
        val tools = JSONArray()
        for (spec in specs) {
            val propertiesObj = JSONObject()
            val requiredArr = JSONArray()
            for (param in spec.params) {
                val propSchema = JSONObject()
                    .put("type", param.type.geminiRestType.lowercase())
                    .put("description", param.description)
                if (param.enumValues.isNotEmpty() && param.type == ParamType.STRING) {
                    val enumArr = JSONArray()
                    param.enumValues.forEach { enumArr.put(it) }
                    propSchema.put("enum", enumArr)
                }
                propertiesObj.put(param.name, propSchema)
                if (param.required) {
                    requiredArr.put(param.name)
                }
            }
            val parametersObj = JSONObject()
                .put("type", "object")
                .put("properties", propertiesObj)
                .put("required", requiredArr)

            tools.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", spec.name)
                            .put("description", spec.description)
                            .put("parameters", parametersObj)
                    )
            )
        }
        return tools
    }

    /**
     * Strictly valid Firebase AI Logic `Tool` list using `FunctionDeclaration` and `Schema`.
     */
    fun buildFirebaseTools(): List<Tool> {
        val declarations = specs.map { spec ->
            val paramSchemas = mutableMapOf<String, Schema>()
            val optionalNames = mutableListOf<String>()
            for (param in spec.params) {
                paramSchemas[param.name] = when {
                    param.enumValues.isNotEmpty() -> Schema.enumeration(
                        values = param.enumValues,
                        description = param.description
                    )
                    param.type == ParamType.NUMBER -> Schema.double(description = param.description)
                    param.type == ParamType.INTEGER -> Schema.integer(description = param.description)
                    else -> Schema.string(description = param.description)
                }
                if (!param.required) {
                    optionalNames.add(param.name)
                }
            }
            FunctionDeclaration(
                name = spec.name,
                description = spec.description,
                parameters = paramSchemas,
                optionalParameters = optionalNames
            )
        }
        return listOf(Tool.functionDeclarations(declarations))
    }

    /**
     * System instruction listing all available AuraSpace tools and guiding exact tool-call behavior.
     */
    fun buildToolSystemPrompt(persona: String?): String {
        val cleanPersona = persona?.trim().orEmpty()
        val toolSummary = specs.joinToString("\n") { "- ${it.name}: ${it.description}" }
        return buildString {
            appendLine("You are AuraSpace AI, an autonomous Android app and web QA/automation agent operating apps like a human user.")
            if (cleanPersona.isNotEmpty()) {
                appendLine("Persona: $cleanPersona")
            }
            appendLine()
            appendLine("Available AuraSpace Tools (invoke using native function calls, never fake JSON in plain text):")
            appendLine(toolSummary)
            appendLine()
            appendLine("Rules:")
            appendLine("- All screen coordinates (x, y, x2, y2) MUST be normalized between 0 and 1000, where (0,0) is top-left and (1000,1000) is bottom-right.")
            appendLine("- On every turn, call the single best AuraSpace tool to inspect, interact with, or control the active app/webview (including popups, permission dialogs, and sheets).")
            appendLine("- For text entry, always call type_text with the target field's (x, y) and the exact text string.")
            appendLine("- Use capture_moment only when you specifically need a fresh screenshot of a visual transition.")
            appendLine("- Use report_bug when you observe a visual or functional defect, providing bugSeverity and bugSummary.")
            appendLine("- Call done when the user's goal is accomplished.")
            appendLine("- After receiving a functionResponse confirming that a screen action ran, reply briefly with a clear status summary (do NOT repeat the same screen action in the same turn). Only call report_bug or done immediately if warranted by the result.")
        }.trim()
    }

    /**
     * Safely parses a tool call's JSON arguments into an `AgentDecision`, tolerating missing
     * optional arguments or numeric values serialized as strings.
     */
    fun parseDecisionFromToolArgs(toolName: String, args: JSONObject?): AgentDecision {
        val safeArgs = args ?: JSONObject()
        val action = AgentActionType.fromRaw(toolName)
        return AgentDecision(
            thought = safeArgs.optString("thought", "").trim(),
            action = action,
            x = safeArgs.optFloatSafe("x", 500f).coerceIn(0f, 1000f),
            y = safeArgs.optFloatSafe("y", 500f).coerceIn(0f, 1000f),
            x2 = safeArgs.optFloatSafe("x2", 500f).coerceIn(0f, 1000f),
            y2 = safeArgs.optFloatSafe("y2", 250f).coerceIn(0f, 1000f),
            text = safeArgs.optString("text", ""),
            durationMs = safeArgs.optLongSafe("durationMs", if (action == AgentActionType.WAIT) 800L else 350L)
                .coerceIn(50L, 4000L),
            bugSeverity = safeArgs.optString("bugSeverity", "medium").ifBlank { "medium" },
            bugSummary = safeArgs.optString("bugSummary", "").trim()
        )
    }

    fun parseDecisionFromFirebaseArgs(toolName: String, args: Map<String, JsonElement>): AgentDecision {
        val jsonObj = JSONObject()
        for ((key, value) in args) {
            runCatching {
                when (value) {
                    is JsonNull -> Unit
                    is JsonPrimitive -> {
                        if (value.isString) {
                            jsonObj.put(key, value.content)
                        } else {
                            value.content.toDoubleOrNull()?.let { jsonObj.put(key, it) }
                                ?: jsonObj.put(key, value.content)
                        }
                    }
                    is JsonObject, is JsonArray -> jsonObj.put(key, value.toString())
                }
            }
        }
        return parseDecisionFromToolArgs(toolName, jsonObj)
    }

    fun toRestResponseObject(result: ToolExecutionResult): JSONObject = JSONObject().apply {
        put("ok", result.ok)
        put("status", result.status)
        put("uiChanged", result.uiChanged)
        put("message", result.message)
        if (result.afterUiSummary.isNotBlank()) {
            put("afterScreen", result.afterUiSummary.take(800))
        }
    }

    fun toFirebaseResponseObject(result: ToolExecutionResult): JsonObject = buildJsonObject {
        put("ok", result.ok)
        put("status", result.status)
        put("uiChanged", result.uiChanged)
        put("message", result.message)
        if (result.afterUiSummary.isNotBlank()) {
            put("afterScreen", result.afterUiSummary.take(800))
        }
    }

    fun summarizeArgs(args: JSONObject?): String {
        if (args == null || args.length() == 0) return "{}"
        val compact = args.toString()
        return if (compact.length > 220) compact.take(217) + "..." else compact
    }

    fun logChunked(level: Int, label: String, payload: String) {
        val maxChunk = 3200
        if (payload.length <= maxChunk) {
            Log.println(level, GEMINI_TOOLS_LOG_TAG, "$label: $payload")
            return
        }
        var offset = 0
        var part = 1
        while (offset < payload.length) {
            val end = (offset + maxChunk).coerceAtMost(payload.length)
            Log.println(level, GEMINI_TOOLS_LOG_TAG, "$label [part $part]: ${payload.substring(offset, end)}")
            offset = end
            part++
        }
    }

    private fun JSONObject.optFloatSafe(key: String, default: Float): Float {
        if (!has(key) || isNull(key)) return default
        val raw = opt(key)
        return when (raw) {
            is Number -> raw.toFloat()
            is String -> raw.trim().toFloatOrNull() ?: default
            else -> default
        }
    }

    private fun JSONObject.optLongSafe(key: String, default: Long): Long {
        if (!has(key) || isNull(key)) return default
        val raw = opt(key)
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toDoubleOrNull()?.toLong() ?: default
            else -> default
        }
    }
}
