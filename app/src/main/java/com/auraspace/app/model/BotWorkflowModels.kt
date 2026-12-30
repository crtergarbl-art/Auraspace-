package com.auraspace.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ConditionType {
    TEXT_VISIBLE,
    ELEMENT_EXISTS,
    URL_CONTAINS,
    VAR_EQUALS,
    VAR_CONTAINS,
    VAR_NOT_EMPTY,
    LAST_STEP_OK;

    companion object {
        fun fromRaw(raw: String?): ConditionType =
            values().firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: TEXT_VISIBLE
    }
}

data class WorkflowCondition(
    val type: ConditionType = ConditionType.TEXT_VISIBLE,
    val expected: String = "",
    val variableName: String = "",
    val selector: String = "",
    val negate: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject()
        .put("type", type.name)
        .put("expected", expected)
        .put("variableName", variableName)
        .put("selector", selector)
        .put("negate", negate)

    companion object {
        fun fromJson(obj: JSONObject?): WorkflowCondition {
            if (obj == null) return WorkflowCondition()
            return WorkflowCondition(
                type = ConditionType.fromRaw(obj.optString("type")),
                expected = obj.optString("expected", ""),
                variableName = obj.optString("variableName", ""),
                selector = obj.optString("selector", ""),
                negate = obj.optBoolean("negate", false)
            )
        }
    }
}

enum class LoopType {
    REPEAT,
    WHILE,
    FOR_EACH;

    companion object {
        fun fromRaw(raw: String?): LoopType =
            values().firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: REPEAT
    }
}

enum class FailureStrategy {
    ABORT,
    CONTINUE,
    AI_RECOVER;

    companion object {
        fun fromRaw(raw: String?): FailureStrategy =
            values().firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AI_RECOVER
    }
}

data class RetryPolicy(
    val maxRetries: Int = 2,
    val retryDelayMs: Long = 500L,
    val exponentialBackoff: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("maxRetries", maxRetries)
        .put("retryDelayMs", retryDelayMs)
        .put("exponentialBackoff", exponentialBackoff)

    companion object {
        fun fromJson(obj: JSONObject?): RetryPolicy {
            if (obj == null) return RetryPolicy()
            return RetryPolicy(
                maxRetries = obj.optInt("maxRetries", 2).coerceIn(0, 10),
                retryDelayMs = obj.optLong("retryDelayMs", 500L).coerceIn(100L, 30_000L),
                exponentialBackoff = obj.optBoolean("exponentialBackoff", true)
            )
        }
    }
}

sealed class WorkflowNode {
    abstract val label: String
    abstract fun toJson(): JSONObject

    data class ActionStep(
        override val label: String = "",
        val action: AgentActionType,
        val selector: String = "",
        val elementLabel: String = "",
        val elementIndex: Int = -1,
        val text: String = "",
        val targetUrlOrApp: String = "",
        val direction: String = "",
        val expectedText: String = "",
        val x: Float = 500f,
        val y: Float = 500f,
        val x2: Float = 500f,
        val y2: Float = 300f,
        val durationMs: Long = 350L,
        val submit: Boolean = false,
        val noteKey: String = "",
        val tabIndex: Int = -1,
        val saveResultVar: String = "",
        val maxRetries: Int? = null,
        val onFailure: FailureStrategy? = null
    ) : WorkflowNode() {
        override fun toJson(): JSONObject = JSONObject()
            .put("kind", "action")
            .put("label", label)
            .put("action", action.name)
            .put("selector", selector)
            .put("elementLabel", elementLabel)
            .put("elementIndex", elementIndex)
            .put("text", text)
            .put("targetUrlOrApp", targetUrlOrApp)
            .put("direction", direction)
            .put("expectedText", expectedText)
            .put("x", x.toDouble())
            .put("y", y.toDouble())
            .put("x2", x2.toDouble())
            .put("y2", y2.toDouble())
            .put("durationMs", durationMs)
            .put("submit", submit)
            .put("noteKey", noteKey)
            .put("tabIndex", tabIndex)
            .put("saveResultVar", saveResultVar)
            .apply {
                if (maxRetries != null) put("maxRetries", maxRetries)
                if (onFailure != null) put("onFailure", onFailure.name)
            }
    }

    data class SetVariableStep(
        override val label: String = "",
        val name: String,
        val value: String
    ) : WorkflowNode() {
        override fun toJson(): JSONObject = JSONObject()
            .put("kind", "set_variable")
            .put("label", label)
            .put("name", name)
            .put("value", value)
    }

    data class ExtractTextStep(
        override val label: String = "",
        val selector: String = "",
        val elementIndex: Int = -1,
        val targetVar: String,
        val source: String = "page"
    ) : WorkflowNode() {
        override fun toJson(): JSONObject = JSONObject()
            .put("kind", "extract_text")
            .put("label", label)
            .put("selector", selector)
            .put("elementIndex", elementIndex)
            .put("targetVar", targetVar)
            .put("source", source)
    }

    data class IfConditionStep(
        override val label: String = "",
        val condition: WorkflowCondition,
        val thenSteps: List<WorkflowNode> = emptyList(),
        val elseSteps: List<WorkflowNode> = emptyList()
    ) : WorkflowNode() {
        override fun toJson(): JSONObject = JSONObject()
            .put("kind", "if")
            .put("label", label)
            .put("condition", condition.toJson())
            .put("thenSteps", JSONArray().apply { thenSteps.forEach { put(it.toJson()) } })
            .put("elseSteps", JSONArray().apply { elseSteps.forEach { put(it.toJson()) } })
    }

    data class LoopStep(
        override val label: String = "",
        val loopType: LoopType = LoopType.REPEAT,
        val maxIterations: Int = 5,
        val condition: WorkflowCondition? = null,
        val itemsCsvOrVar: String = "",
        val itemVar: String = "item",
        val body: List<WorkflowNode> = emptyList()
    ) : WorkflowNode() {
        override fun toJson(): JSONObject = JSONObject()
            .put("kind", "loop")
            .put("label", label)
            .put("loopType", loopType.name)
            .put("maxIterations", maxIterations)
            .apply { if (condition != null) put("condition", condition.toJson()) }
            .put("itemsCsvOrVar", itemsCsvOrVar)
            .put("itemVar", itemVar)
            .put("body", JSONArray().apply { body.forEach { put(it.toJson()) } })
    }

    data class AiFallbackStep(
        override val label: String = "",
        val goalPrompt: String,
        val maxAiSteps: Int = 5
    ) : WorkflowNode() {
        override fun toJson(): JSONObject = JSONObject()
            .put("kind", "ai_fallback")
            .put("label", label)
            .put("goalPrompt", goalPrompt)
            .put("maxAiSteps", maxAiSteps)
    }

    companion object {
        fun fromJson(obj: JSONObject): WorkflowNode {
            return when (obj.optString("kind", "action").trim().lowercase()) {
                "set_variable", "set_var" -> SetVariableStep(
                    label = obj.optString("label", ""),
                    name = obj.optString("name", ""),
                    value = obj.optString("value", "")
                )
                "extract_text", "extract" -> ExtractTextStep(
                    label = obj.optString("label", ""),
                    selector = obj.optString("selector", ""),
                    elementIndex = obj.optInt("elementIndex", -1),
                    targetVar = obj.optString("targetVar", "extracted"),
                    source = obj.optString("source", "page")
                )
                "if", "condition" -> {
                    val thenArr = obj.optJSONArray("thenSteps") ?: JSONArray()
                    val elseArr = obj.optJSONArray("elseSteps") ?: JSONArray()
                    IfConditionStep(
                        label = obj.optString("label", ""),
                        condition = WorkflowCondition.fromJson(obj.optJSONObject("condition")),
                        thenSteps = List(thenArr.length()) { fromJson(thenArr.getJSONObject(it)) },
                        elseSteps = List(elseArr.length()) { fromJson(elseArr.getJSONObject(it)) }
                    )
                }
                "loop", "while", "repeat", "for_each" -> {
                    val bodyArr = obj.optJSONArray("body") ?: JSONArray()
                    LoopStep(
                        label = obj.optString("label", ""),
                        loopType = LoopType.fromRaw(obj.optString("loopType")),
                        maxIterations = obj.optInt("maxIterations", 5).coerceIn(1, 200),
                        condition = obj.optJSONObject("condition")?.let { WorkflowCondition.fromJson(it) },
                        itemsCsvOrVar = obj.optString("itemsCsvOrVar", ""),
                        itemVar = obj.optString("itemVar", "item"),
                        body = List(bodyArr.length()) { fromJson(bodyArr.getJSONObject(it)) }
                    )
                }
                "ai_fallback", "ai_step", "ai" -> AiFallbackStep(
                    label = obj.optString("label", ""),
                    goalPrompt = obj.optString("goalPrompt", obj.optString("goal", "")),
                    maxAiSteps = obj.optInt("maxAiSteps", 5).coerceIn(1, 50)
                )
                else -> ActionStep(
                    label = obj.optString("label", ""),
                    action = AgentActionType.fromRaw(obj.optString("action", "wait")),
                    selector = obj.optString("selector", ""),
                    elementLabel = obj.optString("elementLabel", obj.optString("element", "")),
                    elementIndex = obj.optInt("elementIndex", -1),
                    text = obj.optString("text", ""),
                    targetUrlOrApp = obj.optString("targetUrlOrApp", obj.optString("target", "")),
                    direction = obj.optString("direction", ""),
                    expectedText = obj.optString("expectedText", ""),
                    x = obj.optDouble("x", 500.0).toFloat(),
                    y = obj.optDouble("y", 500.0).toFloat(),
                    x2 = obj.optDouble("x2", 500.0).toFloat(),
                    y2 = obj.optDouble("y2", 300.0).toFloat(),
                    durationMs = obj.optLong("durationMs", 350L),
                    submit = obj.optBoolean("submit", false),
                    noteKey = obj.optString("noteKey", ""),
                    tabIndex = obj.optInt("tabIndex", -1),
                    saveResultVar = obj.optString("saveResultVar", ""),
                    maxRetries = if (obj.has("maxRetries")) obj.optInt("maxRetries") else null,
                    onFailure = if (obj.has("onFailure")) FailureStrategy.fromRaw(obj.optString("onFailure")) else null
                )
            }
        }
    }
}

enum class TriggerType {
    MANUAL,
    INTERVAL,
    SCHEDULED,
    APP_OPENED,
    URL_MATCH,
    WEBHOOK_EVENT;

    companion object {
        fun fromRaw(raw: String?): TriggerType =
            values().firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: MANUAL
    }
}

data class WorkflowTrigger(
    val id: String = UUID.randomUUID().toString(),
    val type: TriggerType = TriggerType.MANUAL,
    val matchPattern: String = "",
    val intervalSeconds: Int = 0,
    val nextRunAtMs: Long = 0L,
    val eventName: String = "",
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("type", type.name)
        .put("matchPattern", matchPattern)
        .put("intervalSeconds", intervalSeconds)
        .put("nextRunAtMs", nextRunAtMs)
        .put("eventName", eventName)
        .put("enabled", enabled)

    companion object {
        fun fromJson(obj: JSONObject): WorkflowTrigger = WorkflowTrigger(
            id = obj.optString("id", UUID.randomUUID().toString()),
            type = TriggerType.fromRaw(obj.optString("type")),
            matchPattern = obj.optString("matchPattern", ""),
            intervalSeconds = obj.optInt("intervalSeconds", 0).coerceAtLeast(0),
            nextRunAtMs = obj.optLong("nextRunAtMs", 0L),
            eventName = obj.optString("eventName", ""),
            enabled = obj.optBoolean("enabled", true)
        )
    }
}

data class BotWorkflow(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val description: String = "",
    val targetQuery: String,
    val mode: ExecutionMode = ExecutionMode.HYBRID_BOT_AI,
    val variables: Map<String, String> = emptyMap(),
    val steps: List<WorkflowNode> = emptyList(),
    val triggers: List<WorkflowTrigger> = emptyList(),
    val retryPolicy: RetryPolicy = RetryPolicy(),
    val budget: ExecutionBudget = ExecutionBudget(),
    val enabled: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("description", description)
        .put("targetQuery", targetQuery)
        .put("mode", mode.name)
        .put("variables", JSONObject(variables))
        .put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
        .put("triggers", JSONArray().apply { triggers.forEach { put(it.toJson()) } })
        .put("retryPolicy", retryPolicy.toJson())
        .put(
            "budget",
            JSONObject()
                .put("maxSteps", budget.maxSteps)
                .put("maxDurationSeconds", budget.maxDurationSeconds)
                .put("maxTokens", budget.maxTokens)
                .put("maxCostUsd", budget.maxCostUsd.toDouble())
        )
        .put("enabled", enabled)
        .put("createdAtMs", createdAtMs)

    companion object {
        fun fromJson(obj: JSONObject): BotWorkflow {
            val varsObj = obj.optJSONObject("variables")
            val vars = buildMap {
                varsObj?.keys()?.forEach { k -> put(k, varsObj.optString(k)) }
            }
            val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
            val trigArr = obj.optJSONArray("triggers") ?: JSONArray()
            val budgetObj = obj.optJSONObject("budget")
            return BotWorkflow(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = obj.optString("name", "Untitled Workflow"),
                description = obj.optString("description", ""),
                targetQuery = obj.optString("targetQuery", obj.optString("target", "")),
                mode = runCatching { ExecutionMode.valueOf(obj.optString("mode")) }
                    .getOrDefault(ExecutionMode.HYBRID_BOT_AI),
                variables = vars,
                steps = List(stepsArr.length()) { WorkflowNode.fromJson(stepsArr.getJSONObject(it)) },
                triggers = List(trigArr.length()) { WorkflowTrigger.fromJson(trigArr.getJSONObject(it)) },
                retryPolicy = RetryPolicy.fromJson(obj.optJSONObject("retryPolicy")),
                budget = if (budgetObj != null) {
                    ExecutionBudget(
                        maxSteps = budgetObj.optInt("maxSteps", 25).coerceIn(1, 1000),
                        maxDurationSeconds = budgetObj.optLong("maxDurationSeconds", 600L).coerceIn(10L, 7200L),
                        maxTokens = budgetObj.optInt("maxTokens", 50_000).coerceIn(1000, 1_000_000),
                        maxCostUsd = budgetObj.optDouble("maxCostUsd", 0.50).toFloat().coerceIn(0.01f, 50f)
                    )
                } else {
                    ExecutionBudget()
                },
                enabled = obj.optBoolean("enabled", true),
                createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
            )
        }
    }
}

enum class ControllerType {
    UI_USER,
    AI_AGENT,
    PYTHON_BOT,
    JS_BOT,
    REST_BOT,
    WEBSOCKET_CLIENT,
    MCP_CLIENT,
    SCHEDULER;

    companion object {
        fun fromRaw(raw: String?): ControllerType =
            values().firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: REST_BOT
    }
}

data class ControllerLease(
    val controllerId: String,
    val controllerType: ControllerType,
    val sessionId: String = "",
    val acquiredAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = System.currentTimeMillis() + 60_000L
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs > expiresAtMs

    fun toJson(): JSONObject = JSONObject()
        .put("controllerId", controllerId)
        .put("controllerType", controllerType.name)
        .put("sessionId", sessionId)
        .put("acquiredAtMs", acquiredAtMs)
        .put("expiresAtMs", expiresAtMs)
}

enum class QueuedTaskStatus {
    QUEUED,
    RUNNING,
    PAUSED,
    COMPLETED,
    INCOMPLETE,
    FAILED,
    CANCELLED;

    companion object {
        fun fromRaw(raw: String?): QueuedTaskStatus =
            values().firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: QUEUED
    }
}

data class QueuedTask(
    val id: String = "q_${UUID.randomUUID().toString().take(8)}",
    val controllerId: String = "local_ui",
    val controllerType: ControllerType = ControllerType.UI_USER,
    val mode: ExecutionMode = ExecutionMode.AI_ONLY,
    val targetQuery: String,
    val goal: String = "",
    val workflowId: String = "",
    val variables: Map<String, String> = emptyMap(),
    val budget: ExecutionBudget = ExecutionBudget(),
    val priority: Int = 5,
    val status: QueuedTaskStatus = QueuedTaskStatus.QUEUED,
    val scheduledAtMs: Long = System.currentTimeMillis(),
    val sessionId: String = "",
    val resultSummary: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("controllerId", controllerId)
        .put("controllerType", controllerType.name)
        .put("mode", mode.name)
        .put("targetQuery", targetQuery)
        .put("goal", goal)
        .put("workflowId", workflowId)
        .put("variables", JSONObject(variables))
        .put(
            "budget",
            JSONObject()
                .put("maxSteps", budget.maxSteps)
                .put("maxDurationSeconds", budget.maxDurationSeconds)
                .put("maxTokens", budget.maxTokens)
                .put("maxCostUsd", budget.maxCostUsd.toDouble())
        )
        .put("priority", priority)
        .put("status", status.name)
        .put("scheduledAtMs", scheduledAtMs)
        .put("sessionId", sessionId)
        .put("resultSummary", resultSummary)
        .put("createdAtMs", createdAtMs)

    companion object {
        fun fromJson(obj: JSONObject): QueuedTask {
            val varsObj = obj.optJSONObject("variables")
            val vars = buildMap {
                varsObj?.keys()?.forEach { k -> put(k, varsObj.optString(k)) }
            }
            val budgetObj = obj.optJSONObject("budget")
            return QueuedTask(
                id = obj.optString("id").ifBlank { "q_${UUID.randomUUID().toString().take(8)}" },
                controllerId = obj.optString("controllerId", "local_ui"),
                controllerType = ControllerType.fromRaw(obj.optString("controllerType")),
                mode = runCatching { ExecutionMode.valueOf(obj.optString("mode")) }
                    .getOrDefault(ExecutionMode.AI_ONLY),
                targetQuery = obj.optString("targetQuery", ""),
                goal = obj.optString("goal", ""),
                workflowId = obj.optString("workflowId", ""),
                variables = vars,
                budget = if (budgetObj != null) {
                    ExecutionBudget(
                        maxSteps = budgetObj.optInt("maxSteps", 25).coerceIn(1, 1000),
                        maxDurationSeconds = budgetObj.optLong("maxDurationSeconds", 600L).coerceIn(10L, 7200L),
                        maxTokens = budgetObj.optInt("maxTokens", 50_000).coerceIn(1000, 1_000_000),
                        maxCostUsd = budgetObj.optDouble("maxCostUsd", 0.50).toFloat().coerceIn(0.01f, 50f)
                    )
                } else {
                    ExecutionBudget()
                },
                priority = obj.optInt("priority", 5).coerceIn(1, 10),
                status = QueuedTaskStatus.fromRaw(obj.optString("status")),
                scheduledAtMs = obj.optLong("scheduledAtMs", System.currentTimeMillis()),
                sessionId = obj.optString("sessionId", ""),
                resultSummary = obj.optString("resultSummary", ""),
                createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
            )
        }
    }
}
