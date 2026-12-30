package com.auraspace.app.automation

import android.content.Context
import com.auraspace.app.agent.AutonomousRunState
import com.auraspace.app.agent.AutonomousToolExecutor
import com.auraspace.app.ai.ObservationRedactor
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.AgentRunState
import com.auraspace.app.model.AgentStepLog
import com.auraspace.app.model.BotWorkflow
import com.auraspace.app.model.ConditionType
import com.auraspace.app.model.ExecutionBudget
import com.auraspace.app.model.ExecutionMode
import com.auraspace.app.model.FailureStrategy
import com.auraspace.app.model.LoopType
import com.auraspace.app.model.SandboxMode
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.WorkflowCondition
import com.auraspace.app.model.WorkflowNode
import com.auraspace.app.sandbox.AuraAccessibilityService
import com.auraspace.app.sandbox.ShizukuSandboxManager
import com.auraspace.app.sandbox.WebSandboxManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.regex.Pattern
import kotlin.coroutines.coroutineContext

data class WorkflowExecutionOutcome(
    val finalState: AgentRunState,
    val goalAchieved: Boolean,
    val outcomeMessage: String,
    val stepsExecuted: Int,
    val actionSuccessCount: Int,
    val tokensUsed: Int,
    val costUsd: Float
)

data class AiRecoveryResult(
    val recovered: Boolean,
    val summary: String,
    val tokensUsed: Int = 0,
    val costUsd: Float = 0f,
    val stepsConsumed: Int = 0
)

/**
 * Deterministic & hybrid workflow executor supporting:
 * - BOT_ONLY execution (zero AI calls / zero tokens)
 * - HYBRID_BOT_AI execution (deterministic actions with AI recovery on unexpected screens or AiFallbackStep)
 * - Condition branching, bounded loops, variable extraction & interpolation, and configurable retries
 */
internal class BotWorkflowEngine(
    private val context: Context,
    private val primaryWebSandbox: WebSandboxManager,
    private val shizukuSandbox: ShizukuSandboxManager,
    private val registeredItemsProvider: () -> List<SpaceItem>
) {

    suspend fun executeWorkflow(
        workflow: BotWorkflow,
        runState: AutonomousRunState,
        budget: ExecutionBudget,
        startedAtMs: Long,
        initialVariables: Map<String, String> = emptyMap(),
        isPausedProvider: () -> Boolean,
        onPausedWait: suspend () -> Unit,
        onBudgetDynamicUpdate: () -> ExecutionBudget = { budget },
        onStepLogged: (AgentStepLog, stepIndex: Int, currentTokens: Int, currentCost: Float) -> Unit,
        onCheckpointSave: suspend (nextStepIdx: Int, tokens: Int, cost: Float) -> Unit,
        onAiRecovery: suspend (goal: String, failureReason: String, maxAiSteps: Int) -> AiRecoveryResult
    ): WorkflowExecutionOutcome {
        runState.variables.putAll(workflow.variables)
        runState.variables.putAll(initialVariables)

        var stepCounter = 0
        var successCount = 0
        var tokensUsed = 0
        var costUsd = 0f
        var lastStepOk = true
        var abortedMessage: String? = null

        fun currentBudget(): ExecutionBudget = onBudgetDynamicUpdate()

        fun budgetExceededReason(): String? {
            val b = currentBudget()
            val elapsedSec = (System.currentTimeMillis() - startedAtMs) / 1000L
            return when {
                stepCounter >= b.maxSteps -> "Workflow step budget (${b.maxSteps}) reached"
                elapsedSec >= b.maxDurationSeconds -> "Workflow duration budget (${b.maxDurationSeconds}s) reached"
                tokensUsed >= b.maxTokens -> "Workflow token budget (${b.maxTokens}) reached"
                costUsd >= b.maxCostUsd -> "Workflow cost budget ($${"%.2f".format(b.maxCostUsd)}) reached"
                else -> null
            }
        }

        suspend fun runNode(node: WorkflowNode): Boolean {
            if (!coroutineContext.isActive || abortedMessage != null) return false
            while (isPausedProvider() && coroutineContext.isActive) {
                onPausedWait()
                delay(250L)
            }
            if (!coroutineContext.isActive) return false

            budgetExceededReason()?.let { reason ->
                abortedMessage = reason
                return false
            }

            when (node) {
                is WorkflowNode.SetVariableStep -> {
                    val key = interpolate(node.name, runState.variables).trim()
                    val value = interpolate(node.value, runState.variables)
                    if (key.isNotBlank()) {
                        runState.variables[key] = value
                        runState.taskNotes[key] = ObservationRedactor.redact(value)
                    }
                    stepCounter++
                    successCount++
                    lastStepOk = true
                    onStepLogged(
                        AgentStepLog(
                            stepIndex = stepCounter,
                            action = AgentActionType.RECORD_TASK_NOTE,
                            thought = node.label.ifBlank { "Set variable $key" },
                            targetInfo = "var:$key",
                            status = "Set"
                        ),
                        stepCounter,
                        tokensUsed,
                        costUsd
                    )
                    onCheckpointSave(stepCounter + 1, tokensUsed, costUsd)
                    return true
                }

                is WorkflowNode.ExtractTextStep -> {
                    val targetVar = interpolate(node.targetVar, runState.variables).trim().ifBlank { "extracted" }
                    val selector = interpolate(node.selector, runState.variables)
                    val extracted = extractValue(node, selector, runState)
                    runState.variables[targetVar] = extracted
                    runState.taskNotes[targetVar] = ObservationRedactor.redact(extracted.take(180))
                    stepCounter++
                    val ok = extracted.isNotEmpty()
                    if (ok) successCount++
                    lastStepOk = ok
                    onStepLogged(
                        AgentStepLog(
                            stepIndex = stepCounter,
                            action = AgentActionType.READ_PAGE,
                            thought = node.label.ifBlank { "Extracted ${node.source} into '$targetVar'" },
                            targetInfo = "extract:$targetVar",
                            status = if (ok) "Extracted (${extracted.length} chars)" else "Empty"
                        ),
                        stepCounter,
                        tokensUsed,
                        costUsd
                    )
                    onCheckpointSave(stepCounter + 1, tokensUsed, costUsd)
                    return true
                }

                is WorkflowNode.IfConditionStep -> {
                    val passed = evaluateCondition(node.condition, runState, lastStepOk)
                    val branch = if (passed) node.thenSteps else node.elseSteps
                    for (child in branch) {
                        if (!runNode(child)) return false
                    }
                    return true
                }

                is WorkflowNode.LoopStep -> {
                    val maxIter = node.maxIterations.coerceIn(1, 200)
                    when (node.loopType) {
                        LoopType.REPEAT -> {
                            for (i in 0 until maxIter) {
                                runState.variables["loop_index"] = i.toString()
                                for (child in node.body) {
                                    if (!runNode(child)) return false
                                }
                            }
                        }
                        LoopType.WHILE -> {
                            var i = 0
                            val cond = node.condition
                            while (i < maxIter && cond != null && evaluateCondition(cond, runState, lastStepOk)) {
                                runState.variables["loop_index"] = i.toString()
                                for (child in node.body) {
                                    if (!runNode(child)) return false
                                }
                                i++
                            }
                        }
                        LoopType.FOR_EACH -> {
                            val rawList = interpolate(node.itemsCsvOrVar, runState.variables)
                            val items = rawList.split(",").map { it.trim() }.filter { it.isNotEmpty() }.take(maxIter)
                            val varName = node.itemVar.trim().ifBlank { "item" }
                            items.forEachIndexed { idx, entry ->
                                runState.variables[varName] = entry
                                runState.variables["loop_index"] = idx.toString()
                                for (child in node.body) {
                                    if (!runNode(child)) return false
                                }
                            }
                        }
                    }
                    return true
                }

                is WorkflowNode.AiFallbackStep -> {
                    if (runState.executionMode == ExecutionMode.BOT_ONLY) {
                        stepCounter++
                        abortedMessage = "AI fallback step skipped/blocked in BOT_ONLY mode"
                        lastStepOk = false
                        onStepLogged(
                            AgentStepLog(
                                stepIndex = stepCounter,
                                action = AgentActionType.WAIT,
                                thought = node.label.ifBlank { "AI step not allowed in BOT_ONLY mode" },
                                targetInfo = "ai_fallback",
                                status = "Failed"
                            ),
                            stepCounter,
                            tokensUsed,
                            costUsd
                        )
                        return false
                    }
                    val goal = interpolate(node.goalPrompt, runState.variables)
                    val recovery = onAiRecovery(goal, "Explicit hybrid AI step", node.maxAiSteps)
                    tokensUsed += recovery.tokensUsed
                    costUsd += recovery.costUsd
                    stepCounter += recovery.stepsConsumed.coerceAtLeast(1)
                    lastStepOk = recovery.recovered
                    if (recovery.recovered) successCount++
                    onStepLogged(
                        AgentStepLog(
                            stepIndex = stepCounter,
                            action = AgentActionType.DONE,
                            thought = recovery.summary.ifBlank { goal },
                            targetInfo = "hybrid:ai",
                            status = if (recovery.recovered) "Recovered" else "Failed",
                            isRecovery = true
                        ),
                        stepCounter,
                        tokensUsed,
                        costUsd
                    )
                    if (!recovery.recovered) {
                        abortedMessage = "Hybrid AI step failed: ${recovery.summary}"
                        return false
                    }
                    onCheckpointSave(stepCounter + 1, tokensUsed, costUsd)
                    return true
                }

                is WorkflowNode.ActionStep -> {
                    val decision = AgentDecision(
                        thought = interpolate(node.label.ifBlank { "Bot action ${node.action.name}" }, runState.variables),
                        action = node.action,
                        selector = interpolate(node.selector, runState.variables),
                        elementLabel = interpolate(node.elementLabel, runState.variables),
                        elementIndex = node.elementIndex,
                        text = interpolate(node.text, runState.variables),
                        targetUrlOrApp = interpolate(node.targetUrlOrApp, runState.variables),
                        direction = interpolate(node.direction, runState.variables),
                        expectedText = interpolate(node.expectedText, runState.variables),
                        x = node.x,
                        y = node.y,
                        x2 = node.x2,
                        y2 = node.y2,
                        durationMs = node.durationMs,
                        submit = node.submit,
                        noteKey = interpolate(node.noteKey, runState.variables),
                        tabIndex = node.tabIndex
                    )

                    val maxRetries = (node.maxRetries ?: workflow.retryPolicy.maxRetries).coerceIn(0, 10)
                    val baseDelay = workflow.retryPolicy.retryDelayMs.coerceIn(100L, 30_000L)
                    var attempt = 0
                    var ok = false
                    var lastStatus = "Failed"
                    var lastMsg = ""

                    while (attempt <= maxRetries && coroutineContext.isActive) {
                        val res = AutonomousToolExecutor.executeSemanticOrGestureTool(
                            context = context,
                            runState = runState,
                            decision = decision,
                            primaryWebSandbox = primaryWebSandbox,
                            shizukuSandbox = shizukuSandbox,
                            registeredItemsProvider = registeredItemsProvider
                        )
                        ok = res.ok
                        lastStatus = res.status
                        lastMsg = res.message
                        if (ok) {
                            if (node.saveResultVar.isNotBlank()) {
                                val outVal = res.afterUiSummary.ifBlank { res.message }
                                runState.variables[node.saveResultVar.trim()] = outVal
                            }
                            break
                        }
                        attempt++
                        if (attempt <= maxRetries) {
                            val waitMs = if (workflow.retryPolicy.exponentialBackoff) {
                                (baseDelay * (1L shl (attempt - 1).coerceAtMost(4))).coerceAtMost(10_000L)
                            } else {
                                baseDelay
                            }
                            delay(waitMs)
                        }
                    }

                    stepCounter++
                    lastStepOk = ok
                    if (ok) successCount++
                    onStepLogged(
                        AgentStepLog(
                            stepIndex = stepCounter,
                            action = decision.action,
                            thought = decision.thought,
                            targetInfo = decision.noteKey.ifBlank { decision.elementLabel.ifBlank { decision.selector.ifBlank { decision.targetUrlOrApp } } },
                            status = lastStatus
                        ),
                        stepCounter,
                        tokensUsed,
                        costUsd
                    )
                    onCheckpointSave(stepCounter + 1, tokensUsed, costUsd)

                    if (!ok) {
                        val strategy = node.onFailure ?: if (runState.executionMode == ExecutionMode.HYBRID_BOT_AI) {
                            FailureStrategy.AI_RECOVER
                        } else {
                            FailureStrategy.ABORT
                        }
                        return when (strategy) {
                            FailureStrategy.CONTINUE -> true
                            FailureStrategy.ABORT -> {
                                abortedMessage = "Step '${decision.thought}' failed: $lastMsg"
                                false
                            }
                            FailureStrategy.AI_RECOVER -> {
                                if (runState.executionMode == ExecutionMode.BOT_ONLY) {
                                    abortedMessage = "Step failed in BOT_ONLY mode: $lastMsg"
                                    false
                                } else {
                                    val rec = onAiRecovery(
                                        "Recover failed workflow step: ${decision.thought}",
                                        lastMsg,
                                        3
                                    )
                                    tokensUsed += rec.tokensUsed
                                    costUsd += rec.costUsd
                                    stepCounter += rec.stepsConsumed.coerceAtLeast(1)
                                    lastStepOk = rec.recovered
                                    if (rec.recovered) {
                                        successCount++
                                        true
                                    } else {
                                        abortedMessage = "AI recovery failed: ${rec.summary}"
                                        false
                                    }
                                }
                            }
                        }
                    }
                    return true
                }
            }
        }

        for (node in workflow.steps) {
            if (!runNode(node)) break
        }

        val finalState: AgentRunState
        val goalAchieved: Boolean
        val message: String
        when {
            !coroutineContext.isActive -> {
                finalState = AgentRunState.STOPPED
                goalAchieved = false
                message = "Stopped by user/controller"
            }
            abortedMessage != null && abortedMessage!!.contains("budget", ignoreCase = true) -> {
                finalState = AgentRunState.INCOMPLETE
                goalAchieved = false
                message = abortedMessage!!
            }
            abortedMessage != null -> {
                finalState = AgentRunState.FAILED
                goalAchieved = false
                message = abortedMessage!!
            }
            else -> {
                finalState = AgentRunState.COMPLETED
                goalAchieved = true
                message = "Workflow '${workflow.name}' completed ($stepCounter steps, $tokensUsed tokens)"
            }
        }

        return WorkflowExecutionOutcome(
            finalState = finalState,
            goalAchieved = goalAchieved,
            outcomeMessage = message,
            stepsExecuted = stepCounter,
            actionSuccessCount = successCount,
            tokensUsed = tokensUsed,
            costUsd = costUsd
        )
    }

    private suspend fun extractValue(
        node: WorkflowNode.ExtractTextStep,
        selector: String,
        runState: AutonomousRunState
    ): String {
        val activeWeb = runState.webSandbox ?: primaryWebSandbox
        return when (node.source.trim().lowercase()) {
            "url" -> if (runState.sandboxMode == SandboxMode.WEB_SANDBOX) {
                activeWeb.currentUrl.value.ifBlank { runState.currentExactUrl }
            } else {
                runState.currentExactUrl
            }
            "title" -> if (runState.sandboxMode == SandboxMode.WEB_SANDBOX) {
                activeWeb.pageTitle.value
            } else {
                runState.currentTarget.name
            }
            "element" -> {
                val nodes = when (runState.sandboxMode) {
                    SandboxMode.WEB_SANDBOX -> activeWeb.extractDomNodes()
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.dumpUiNodes()
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.extractUiNodes().orEmpty()
                    else -> emptyList()
                }
                val matched = when {
                    node.elementIndex >= 0 -> nodes.firstOrNull { it.index == node.elementIndex }
                    selector.isNotBlank() -> nodes.firstOrNull {
                        it.selector.equals(selector, ignoreCase = true) ||
                            it.resourceId.contains(selector, ignoreCase = true) ||
                            it.label.contains(selector, ignoreCase = true)
                    }
                    else -> nodes.firstOrNull()
                }
                matched?.label.orEmpty()
            }
            else -> when (runState.sandboxMode) {
                SandboxMode.WEB_SANDBOX -> activeWeb.readPageSnapshot(3000).textContent
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.extractVisiblePageText(3000).first
                SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.extractVisiblePageText(3000)?.first.orEmpty()
                else -> ""
            }
        }
    }

    private suspend fun evaluateCondition(
        condition: WorkflowCondition,
        runState: AutonomousRunState,
        lastStepOk: Boolean
    ): Boolean {
        val expected = interpolate(condition.expected, runState.variables)
        val varVal = runState.variables[interpolate(condition.variableName, runState.variables)].orEmpty()
        val raw = when (condition.type) {
            ConditionType.VAR_EQUALS -> varVal.equals(expected, ignoreCase = true)
            ConditionType.VAR_CONTAINS -> varVal.contains(expected, ignoreCase = true)
            ConditionType.VAR_NOT_EMPTY -> varVal.isNotBlank()
            ConditionType.LAST_STEP_OK -> lastStepOk
            ConditionType.URL_CONTAINS -> {
                val cur = (runState.webSandbox ?: primaryWebSandbox).currentUrl.value.ifBlank { runState.currentExactUrl }
                cur.contains(expected, ignoreCase = true)
            }
            ConditionType.ELEMENT_EXISTS -> {
                val sel = interpolate(condition.selector.ifBlank { expected }, runState.variables)
                val nodes = when (runState.sandboxMode) {
                    SandboxMode.WEB_SANDBOX -> (runState.webSandbox ?: primaryWebSandbox).extractDomNodes()
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.dumpUiNodes()
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.extractUiNodes().orEmpty()
                    else -> emptyList()
                }
                nodes.any {
                    it.selector.equals(sel, ignoreCase = true) ||
                        it.label.contains(sel, ignoreCase = true) ||
                        it.resourceId.contains(sel, ignoreCase = true)
                }
            }
            ConditionType.TEXT_VISIBLE -> {
                val text = when (runState.sandboxMode) {
                    SandboxMode.WEB_SANDBOX -> (runState.webSandbox ?: primaryWebSandbox).readPageSnapshot(3000).textContent
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.extractVisiblePageText(3000).first
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.extractVisiblePageText(3000)?.first.orEmpty()
                    else -> ""
                }
                text.contains(expected, ignoreCase = true)
            }
        }
        return if (condition.negate) !raw else raw
    }

    internal fun interpolate(template: String, variables: Map<String, String>): String {
        if (!template.contains("{{")) return template
        val matcher = VAR_PATTERN.matcher(template)
        val sb = StringBuffer()
        while (matcher.find()) {
            val key = matcher.group(1)?.trim().orEmpty()
            val replacement = variables[key] ?: ""
            matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement))
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    companion object {
        private val VAR_PATTERN: Pattern = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*\\}\\}")
    }
}
