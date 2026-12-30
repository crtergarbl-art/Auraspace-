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
const val MAX_TOOL_ROUNDS = 5

/**
 * Result returned by executing a real AuraSpace tool handler.
 * Sent back to the model inside `functionResponse.response` / `tool_result` / `role="tool"`.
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
    INTEGER("INTEGER"),
    BOOLEAN("BOOLEAN")
}

data class AuraToolSpec(
    val name: String,
    val description: String,
    val params: List<ToolParamSpec>,
    val isMutatingScreenAction: Boolean = true
)

/**
 * Single source of truth for all AuraSpace tool declarations across:
 * 1. Gemini v1beta REST API (`tools[].functionDeclarations[]`)
 * 2. Firebase AI Logic Kotlin SDK (`Tool.functionDeclarations(...)`)
 * 3. OpenAI Chat Completions (`tools[].function`)
 * 4. Anthropic Messages API (`tools[].input_schema`)
 * 5. Model Context Protocol (`tools/list` -> `inputSchema`)
 */
object AuraToolCatalog {

    private val thoughtParam = ToolParamSpec(
        name = "thought",
        type = ParamType.STRING,
        description = "Brief reasoning about what is observed on screen and why this tool is called.",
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

    private val indexParam = ToolParamSpec(
        name = "index",
        type = ParamType.INTEGER,
        description = "0-based element index from Interactive UI Elements.",
        required = false
    )

    private val selectorParam = ToolParamSpec(
        name = "selector",
        type = ParamType.STRING,
        description = "CSS selector (Web) or Android view resourceId.",
        required = false
    )

    private val labelParam = ToolParamSpec(
        name = "label",
        type = ParamType.STRING,
        description = "Visible text, content description, or placeholder matching the target element.",
        required = false
    )

    val specs: List<AuraToolSpec> = listOf(
        AuraToolSpec(
            name = "read_page",
            description = "Inspect the active webpage DOM or app screen text, ready state, open tabs, dialogs, and security/session alerts.",
            params = listOf(thoughtParam),
            isMutatingScreenAction = false
        ),
        AuraToolSpec(
            name = "extract_links",
            description = "Extract visible links, URLs, and clickable navigation destinations on the current webpage or screen.",
            params = listOf(thoughtParam),
            isMutatingScreenAction = false
        ),
        AuraToolSpec(
            name = "click_element",
            description = "Prefer this over raw tap: click a button, link, tab, or control using its element index, selector/resourceId, or visible label.",
            params = listOf(indexParam, selectorParam, labelParam, thoughtParam)
        ),
        AuraToolSpec(
            name = "fill_field",
            description = "Prefer this over type_text: focus an input field by index, selector/resourceId, or label, enter text, and optionally submit.",
            params = listOf(
                indexParam,
                selectorParam,
                labelParam,
                ToolParamSpec(
                    name = "text",
                    type = ParamType.STRING,
                    description = "Text to type into the input field.",
                    required = true
                ),
                ToolParamSpec(
                    name = "submit",
                    type = ParamType.BOOLEAN,
                    description = "True to press Enter / submit the form after typing.",
                    required = false
                ),
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "open_link",
            description = "Open an HTTP/HTTPS URL or deep link ONLY inside its matching registered AuraSpace website or installed app. Unregistered domains/apps are blocked.",
            params = listOf(
                ToolParamSpec(
                    name = "url",
                    type = ParamType.STRING,
                    description = "Destination HTTP/HTTPS URL or registered app link.",
                    required = true
                ),
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "switch_app",
            description = "Switch control to another registered app or website by name, package name, or URL, pushing the current app onto the return stack.",
            params = listOf(
                ToolParamSpec(
                    name = "target",
                    type = ParamType.STRING,
                    description = "Registered app name, URL, or package identifier.",
                    required = true
                ),
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "return_to_previous_app",
            description = "Return directly to the previous registered app or website on the multi-app workflow stack.",
            params = listOf(thoughtParam)
        ),
        AuraToolSpec(
            name = "navigate",
            description = "Navigate backward, forward, reload, or return home inside the active WebView or Android app.",
            params = listOf(
                ToolParamSpec(
                    name = "direction",
                    type = ParamType.STRING,
                    description = "Navigation action to perform.",
                    required = true,
                    enumValues = listOf("back", "forward", "reload", "home")
                ),
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "manage_tabs_or_dialog",
            description = "Inspect or switch/close WebView tabs, or accept/dismiss an active alert/confirm/prompt/permission dialog.",
            params = listOf(
                ToolParamSpec(
                    name = "action",
                    type = ParamType.STRING,
                    description = "Tab or dialog operation.",
                    required = true,
                    enumValues = listOf("list_tabs", "switch_tab", "close_tab", "accept_dialog", "dismiss_dialog", "prompt_dialog")
                ),
                ToolParamSpec(
                    name = "tabIndex",
                    type = ParamType.INTEGER,
                    description = "0-based tab index for switch_tab or close_tab.",
                    required = false
                ),
                ToolParamSpec(
                    name = "text",
                    type = ParamType.STRING,
                    description = "Optional input text when answering a JS prompt dialog.",
                    required = false
                ),
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "wait_for_content",
            description = "Wait dynamically until expected text or CSS selector appears on screen or page load completes.",
            params = listOf(
                ToolParamSpec(
                    name = "expectedText",
                    type = ParamType.STRING,
                    description = "Text or CSS selector to wait for (optional; empty waits for page load complete).",
                    required = false
                ),
                durationParam,
                thoughtParam
            ),
            isMutatingScreenAction = false
        ),
        AuraToolSpec(
            name = "verify_state",
            description = "Verify that an expected text, URL fragment, or UI change is actually visible before proceeding or finishing.",
            params = listOf(
                ToolParamSpec(
                    name = "expectedText",
                    type = ParamType.STRING,
                    description = "Expected visible text, confirmation string, or URL substring to verify.",
                    required = true
                ),
                thoughtParam
            ),
            isMutatingScreenAction = false
        ),
        AuraToolSpec(
            name = "record_task_note",
            description = "Store a key-value workflow note (e.g., task details, extracted order ID, verification result) across app switches.",
            params = listOf(
                ToolParamSpec(
                    name = "key",
                    type = ParamType.STRING,
                    description = "Short note key such as 'destination_url', 'task_status', or 'extracted_code'.",
                    required = true
                ),
                ToolParamSpec(
                    name = "value",
                    type = ParamType.STRING,
                    description = "Note content to retain across steps and app switches.",
                    required = true
                ),
                thoughtParam
            ),
            isMutatingScreenAction = false
        ),
        AuraToolSpec(
            name = "tap",
            description = "Fallback visual coordinate tap at normalized (x, y) when semantic click_element cannot target the control.",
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
            description = "Fallback coordinate text entry: tap (x, y) and type text.",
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
            name = "update_task_plan",
            description = "Update the active multi-step task execution plan, milestone list, and current progress step.",
            params = listOf(
                ToolParamSpec(
                    name = "steps",
                    type = ParamType.STRING,
                    description = "Planned sub-task steps (comma-separated or JSON array string).",
                    required = true
                ),
                ToolParamSpec(
                    name = "currentStepIndex",
                    type = ParamType.INTEGER,
                    description = "0-based index of the currently active planned step.",
                    required = false
                ),
                thoughtParam
            ),
            isMutatingScreenAction = false
        ),
        AuraToolSpec(
            name = "smart_scroll",
            description = "Scroll intelligently based on container scroll metrics rather than blind fixed distances.",
            params = listOf(
                ToolParamSpec(
                    name = "direction",
                    type = ParamType.STRING,
                    description = "Direction to scroll: down, up, right, left, top, bottom.",
                    required = true,
                    enumValues = listOf("down", "up", "right", "left", "top", "bottom")
                ),
                ToolParamSpec(
                    name = "amountRatio",
                    type = ParamType.NUMBER,
                    description = "Fraction of visible viewport to scroll (0.1 to 1.0, default 0.75).",
                    required = false
                ),
                selectorParam,
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "elevated_action",
            description = "Perform elevated system-level or app-management actions via Shizuku (force_stop, open_settings, app_info, clear_data, install_apk).",
            params = listOf(
                ToolParamSpec(
                    name = "op",
                    type = ParamType.STRING,
                    description = "Elevated operation to perform.",
                    required = true,
                    enumValues = listOf("force_stop", "open_settings", "app_info", "clear_data", "install_apk")
                ),
                ToolParamSpec(
                    name = "targetPackage",
                    type = ParamType.STRING,
                    description = "Target Android package name for the elevated action.",
                    required = false
                ),
                thoughtParam
            )
        ),
        AuraToolSpec(
            name = "done",
            description = "Mark the task complete ONLY after verifying the final state on screen.",
            params = listOf(
                ToolParamSpec(
                    name = "success",
                    type = ParamType.BOOLEAN,
                    description = "True if task goal was verified as completed, false if aborted or failed.",
                    required = false
                ),
                thoughtParam
            ),
            isMutatingScreenAction = false
        )
    )

    private val specsByName: Map<String, AuraToolSpec> = specs.associateBy { it.name }

    val toolNames: List<String> = specs.map { it.name }

    fun isMutatingAction(toolName: String): Boolean {
        val normalized = toolName.trim().lowercase()
        val mapped = AgentActionType.fromRaw(normalized)
        return when (mapped) {
            AgentActionType.READ_PAGE,
            AgentActionType.EXTRACT_LINKS,
            AgentActionType.WAIT_FOR_CONTENT,
            AgentActionType.VERIFY_STATE,
            AgentActionType.RECORD_TASK_NOTE,
            AgentActionType.UPDATE_TASK_PLAN,
            AgentActionType.CAPTURE_MOMENT,
            AgentActionType.REPORT_BUG,
            AgentActionType.DONE -> false
            else -> specsByName[normalized]?.isMutatingScreenAction ?: true
        }
    }

    /**
     * Strictly valid Gemini v1beta REST `tools` array.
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
     */
    fun buildOpenAiToolsPayload(): JSONArray {
        val tools = JSONArray()
        for (spec in specs) {
            tools.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", spec.name)
                            .put("description", spec.description)
                            .put("parameters", buildJsonSchemaObject(spec))
                    )
            )
        }
        return tools
    }

    /**
     * Strictly valid Anthropic Messages API `tools` array (`input_schema`).
     */
    fun buildAnthropicToolsPayload(): JSONArray {
        val tools = JSONArray()
        for (spec in specs) {
            tools.put(
                JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                    .put("input_schema", buildJsonSchemaObject(spec))
            )
        }
        return tools
    }

    /**
     * Model Context Protocol (`tools/list`) tool descriptor array (`inputSchema`).
     */
    fun buildMcpToolsPayload(): JSONArray {
        val tools = JSONArray()
        for (spec in specs) {
            tools.put(
                JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                    .put("inputSchema", buildJsonSchemaObject(spec))
            )
        }
        return tools
    }

    private fun buildJsonSchemaObject(spec: AuraToolSpec): JSONObject {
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
        return JSONObject()
            .put("type", "object")
            .put("properties", propertiesObj)
            .put("required", requiredArr)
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
                    param.type == ParamType.BOOLEAN -> Schema.boolean(description = param.description)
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
     * System instruction guiding the autonomous Observe -> Plan -> Act -> Verify execution loop.
     */
    fun buildToolSystemPrompt(persona: String?): String {
        val cleanPersona = persona?.trim().orEmpty()
        val toolSummary = specs.joinToString("\n") { "- ${it.name}: ${it.description}" }
        return buildString {
            appendLine("You are AuraSpace AI, an autonomous multi-app Web & Android task execution engine.")
            if (cleanPersona.isNotEmpty()) {
                appendLine("Persona: $cleanPersona")
            }
            appendLine()
            appendLine("Available AuraSpace Tools (invoke using native function calls, never fake JSON in plain text):")
            appendLine(toolSummary)
            appendLine()
            appendLine("Execution Protocol (Observe -> Plan -> Act -> Verify):")
            appendLine("1. TARGETING PRIORITY: Prefer click_element and fill_field (using element index, selector/resourceId, or label) over raw tap/type_text coordinates. Only fall back to tap/type_text (0..1000) when no element matches.")
            appendLine("2. MULTI-APP WORKFLOWS: Use read_page / extract_links to inspect tasks and destination URLs. Use record_task_note to save key context before calling open_link or switch_app to enter another registered app/site, then call return_to_previous_app once the sub-task is verified.")
            appendLine("3. REGISTERED BOUNDARY: Only open websites or apps registered in AuraSpace. If open_link or switch_app reports a target is blocked/unregistered, adapt without forcing unregistered navigation.")
            appendLine("4. RELIABILITY & WAITING: Use wait_for_content after navigation or form submission when UI is still loading. Never repeat the exact same failed action twice—scroll, inspect with read_page, or navigate back instead.")
            appendLine("5. SECURITY & RESTRICTIONS: Never attempt to bypass CAPTCHAs, anti-bot walls, or 2FA challenges—pause and report clearly. Never expose passwords or tokens.")
            appendLine("6. VERIFICATION: Call verify_state to confirm outcome on screen before calling done. After receiving a tool result confirming a mutating screen action ran, summarize briefly or finish without repeating the same screen mutation.")
        }.trim()
    }

    /**
     * Safely parses a tool call's JSON arguments into an `AgentDecision`, tolerating missing
     * optional arguments or numeric/boolean values serialized as strings.
     */
    fun parseDecisionFromToolArgs(toolName: String, args: JSONObject?): AgentDecision {
        val safeArgs = args ?: JSONObject()
        val action = AgentActionType.fromRaw(toolName)
        val urlOrTarget = safeArgs.optString("url", "")
            .ifBlank { safeArgs.optString("target", "") }
            .ifBlank { safeArgs.optString("targetUrlOrApp", "") }
            .ifBlank { safeArgs.optString("targetPackage", "") }
            .trim()
        val noteVal = safeArgs.optString("value", "")
        val resolvedText = safeArgs.optString("text", "").ifBlank { noteVal }
        val resolvedDirection = safeArgs.optString("direction", "")
            .ifBlank { safeArgs.optString("action", "") }
            .trim()

        val rawSteps = safeArgs.opt("steps")
        val parsedSteps = when (rawSteps) {
            is JSONArray -> List(rawSteps.length()) { rawSteps.optString(it) }.filter { it.isNotBlank() }
            is String -> if (rawSteps.startsWith("[")) {
                runCatching {
                    val arr = JSONArray(rawSteps)
                    List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
                }.getOrDefault(rawSteps.split(",").map { it.trim() }.filter { it.isNotEmpty() })
            } else {
                rawSteps.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            }
            else -> emptyList()
        }

        return AgentDecision(
            thought = safeArgs.optString("thought", "").trim(),
            action = action,
            x = safeArgs.optFloatSafe("x", 500f).coerceIn(0f, 1000f),
            y = safeArgs.optFloatSafe("y", 500f).coerceIn(0f, 1000f),
            x2 = safeArgs.optFloatSafe("x2", 500f).coerceIn(0f, 1000f),
            y2 = safeArgs.optFloatSafe("y2", 250f).coerceIn(0f, 1000f),
            text = resolvedText,
            durationMs = safeArgs.optLongSafe("durationMs", if (action == AgentActionType.WAIT) 800L else 350L)
                .coerceIn(50L, 10_000L),
            bugSeverity = safeArgs.optString("bugSeverity", "medium").ifBlank { "medium" },
            bugSummary = safeArgs.optString("bugSummary", "").trim(),
            elementIndex = safeArgs.optIntSafe("index", -1),
            selector = safeArgs.optString("selector", "").trim(),
            elementLabel = safeArgs.optString("label", "").trim(),
            targetUrlOrApp = urlOrTarget,
            direction = resolvedDirection,
            submit = safeArgs.optBooleanSafe("submit", false),
            noteKey = safeArgs.optString("key", "").trim(),
            expectedText = safeArgs.optString("expectedText", "").trim(),
            tabIndex = safeArgs.optIntSafe("tabIndex", -1),
            completionSuccess = safeArgs.optBooleanSafe("success", true),
            steps = parsedSteps,
            currentStepIndex = safeArgs.optIntSafe("currentStepIndex", -1),
            scrollAmountRatio = safeArgs.optFloatSafe("amountRatio", 0.75f).coerceIn(0.1f, 1.0f),
            elevatedOp = safeArgs.optString("op", "").trim()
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
                        } else if (value.content == "true" || value.content == "false") {
                            jsonObj.put(key, value.content.toBoolean())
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
        put("message", ObservationRedactor.redact(result.message))
        if (result.afterUiSummary.isNotBlank()) {
            put("afterScreen", ObservationRedactor.redact(result.afterUiSummary).take(1200))
        }
    }

    fun toFirebaseResponseObject(result: ToolExecutionResult): JsonObject = buildJsonObject {
        put("ok", result.ok)
        put("status", result.status)
        put("uiChanged", result.uiChanged)
        put("message", ObservationRedactor.redact(result.message))
        if (result.afterUiSummary.isNotBlank()) {
            put("afterScreen", ObservationRedactor.redact(result.afterUiSummary).take(1200))
        }
    }

    fun summarizeArgs(args: JSONObject?, toolName: String = ""): String {
        if (args == null || args.length() == 0) return "{}"
        val compact = ObservationRedactor.redactTextForToolLog(toolName, args.toString())
        return if (compact.length > 220) compact.take(217) + "..." else compact
    }

    fun logChunked(level: Int, label: String, payload: String) {
        val safePayload = ObservationRedactor.redact(payload)
        val maxChunk = 3200
        if (safePayload.length <= maxChunk) {
            Log.println(level, GEMINI_TOOLS_LOG_TAG, "$label: $safePayload")
            return
        }
        var offset = 0
        var part = 1
        while (offset < safePayload.length) {
            val end = (offset + maxChunk).coerceAtMost(safePayload.length)
            Log.println(level, GEMINI_TOOLS_LOG_TAG, "$label [part $part]: ${safePayload.substring(offset, end)}")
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

    private fun JSONObject.optIntSafe(key: String, default: Int): Int {
        if (!has(key) || isNull(key)) return default
        val raw = opt(key)
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toDoubleOrNull()?.toInt() ?: default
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

    private fun JSONObject.optBooleanSafe(key: String, default: Boolean): Boolean {
        if (!has(key) || isNull(key)) return default
        val raw = opt(key)
        return when (raw) {
            is Boolean -> raw
            is String -> raw.trim().equals("true", ignoreCase = true)
            is Number -> raw.toInt() != 0
            else -> default
        }
    }

    fun buildMachineReadableDocsJson(): JSONObject = JSONObject().apply {
        put("engine", "AuraSpace AI Autonomous Controller Engine")
        put("version", "1.0.0")
        put(
            "protocols",
            JSONArray()
                .put(JSONObject().put("name", "MCP").put("versions", JSONArray().put("2025-03-26").put("2024-11-05")).put("transport", "HTTP POST /mcp & SSE GET /mcp"))
                .put(JSONObject().put("name", "REST").put("prefix", "/api/v1").put("format", "JSON"))
                .put(JSONObject().put("name", "WebSocket").put("endpoint", "/ws").put("standard", "RFC 6455"))
        )
        put("tools", buildMcpToolsPayload())
        put(
            "endpoints",
            JSONArray()
                .put(JSONObject().put("method", "GET").put("path", "/api/v1/status").put("desc", "Execution state & active snapshot"))
                .put(JSONObject().put("method", "GET").put("path", "/api/v1/apps").put("desc", "List all registered applications and websites"))
                .put(JSONObject().put("method", "GET").put("path", "/api/v1/workflows").put("desc", "List deterministic and hybrid workflows"))
                .put(JSONObject().put("method", "POST").put("path", "/api/v1/workflows").put("desc", "Create or update workflow"))
                .put(JSONObject().put("method", "POST").put("path", "/api/v1/workflows/run").put("desc", "Trigger workflow immediately"))
                .put(JSONObject().put("method", "GET").put("path", "/api/v1/queue").put("desc", "List persistent task queue"))
                .put(JSONObject().put("method", "POST").put("path", "/api/v1/queue").put("desc", "Enqueue task"))
                .put(JSONObject().put("method", "POST").put("path", "/api/v1/commands").put("desc", "Execute individual tool command"))
                .put(JSONObject().put("method", "POST").put("path", "/api/v1/lease").put("desc", "Acquire controller lease for coordinated access"))
                .put(JSONObject().put("method", "DELETE").put("path", "/api/v1/lease").put("desc", "Release controller lease"))
                .put(JSONObject().put("method", "POST").put("path", "/api/v1/events").put("desc", "Dispatch external event to trigger workflows"))
                .put(JSONObject().put("method", "GET").put("path", "/api/v1/docs").put("desc", "Machine-readable schemas"))
        )
        put(
            "errors",
            JSONObject()
                .put("UNAUTHORIZED", "Missing or invalid Bearer token")
                .put("RATE_LIMITED", "HTTP 429: Too many failed auth attempts")
                .put("LEASE_CONFLICT", "Controller lease held by another controller")
                .put("UNREGISTERED_TARGET", "Target app or website is not in registered inventory")
        )
    }
}
