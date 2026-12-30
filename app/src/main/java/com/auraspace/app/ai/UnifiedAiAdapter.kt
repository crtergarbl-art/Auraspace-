package com.auraspace.app.ai

import android.util.Log
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.AiProvider
import com.auraspace.app.model.UiNodeSummary
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException

/**
 * Structured HTTP error raised by REST provider adapters so the unified adapter
 * can distinguish HTTP 429 / 503 / 504 rate-limit failures from auth/config errors.
 */
class AiHttpException(
    val statusCode: Int,
    val providerName: String,
    override val message: String
) : IOException(message)

/**
 * Unified message contract so AuraSpace's UI and tool-calling loop never depend
 * on a specific provider's raw wire format.
 */
data class UnifiedAiMessage(
    val role: String,
    val text: String
)

/**
 * Unified request object for `sendAIRequest(...)`.
 */
data class UnifiedAiRequest(
    val messages: List<UnifiedAiMessage> = emptyList(),
    val tools: List<AuraToolSpec> = AuraToolCatalog.specs,
    val provider: AiProvider,
    val profile: AiProfile,
    val model: String = profile.modelId.ifBlank { provider.defaultModel },
    val goal: String,
    val targetName: String,
    val stepIndex: Int,
    val uiTree: List<UiNodeSummary>,
    val recentHistory: List<String>,
    val screenshotJpeg: ByteArray?,
    val screenshotNote: String = "",
    val fewShotHints: List<String> = emptyList(),
    val fallbackProfiles: List<AiProfile> = emptyList(),
    val autoFallbackEnabled: Boolean = true,
    val localOfflineOnly: Boolean = false,
    val toolExecutor: (suspend (AgentDecision) -> ToolExecutionResult)? = null
)

/**
 * Unified response object returned by `sendAIRequest(...)`, including metadata
 * on which provider/model answered and any automatic fallback transition.
 */
data class UnifiedAiResponse(
    val outcome: ToolTurnOutcome,
    val answeredByProfile: AiProfile,
    val answeredByModel: String,
    val fallbackUsed: Boolean = false,
    val fallbackBanner: String? = null,
    val attemptedProviders: List<String> = emptyList()
)

data class ConnectionTestResult(
    val ok: Boolean,
    val providerName: String,
    val modelId: String,
    val latencyMs: Long,
    val message: String
)

/**
 * Single unified entry point across all free-tier & BYO AI providers.
 * Handles:
 * - Uniform `sendAIRequest(request)` contract
 * - Consistent tool/function calling per provider
 * - Automatic priority-order fallback on HTTP 429, quota exhaustion, overload, or timeout
 * - Live connection testing with human-readable error messages
 */
class UnifiedAiAdapter(private val aiClient: AiClient = AiClient()) {

    suspend fun sendAIRequest(request: UnifiedAiRequest): Result<UnifiedAiResponse> {
        val primary = request.profile.copy(
            provider = request.provider,
            modelId = request.model.ifBlank { request.provider.defaultModel }
        )

        val candidates = buildCandidateChain(
            primary = primary,
            fallbackProfiles = request.fallbackProfiles,
            autoFallbackEnabled = request.autoFallbackEnabled,
            localOfflineOnly = request.localOfflineOnly
        )

        if (candidates.isEmpty()) {
            val missing = primary.missingCredentialReason()
                ?: "No configured AI provider available."
            return Result.failure(IllegalStateException(missing))
        }

        val attempted = mutableListOf<String>()
        var lastError: Throwable? = null
        var firstFailureSummary: String? = null

        for ((idx, candidate) in candidates.withIndex()) {
            // If primary is missing credentials, return a clear error directly unless it's not first.
            val missing = candidate.missingCredentialReason()
            if (missing != null) {
                if (idx == 0 && !request.autoFallbackEnabled) {
                    return Result.failure(IllegalStateException(missing))
                }
                if (idx == 0) {
                    firstFailureSummary = missing
                    Log.w(GEMINI_TOOLS_LOG_TAG, "[UnifiedAI] Skipping ${candidate.name}: $missing; trying fallback")
                }
                continue
            }

            if (request.localOfflineOnly && !isAllowedInOfflineMode(candidate)) {
                val blockedMsg = "Local/Offline Privacy Mode blocked ${candidate.name}."
                if (idx == 0 && candidates.size == 1) {
                    return Result.failure(IllegalStateException(blockedMsg))
                }
                continue
            }

            attempted.add("${candidate.name} (${candidate.modelId})")
            val effectiveGoal = if (request.messages.isNotEmpty() && request.goal.isBlank()) {
                request.messages.lastOrNull { it.role == "user" }?.text.orEmpty()
            } else {
                request.goal
            }

            // Guard against executing a mutating UI action twice if a follow-up fails mid-step.
            var mutatingExecuted = false
            val guardedExecutor: (suspend (AgentDecision) -> ToolExecutionResult)? = request.toolExecutor?.let { exec ->
                { decision ->
                    val res = exec(decision)
                    if (AuraToolCatalog.isMutatingAction(decision.action.name.lowercase()) && res.ok) {
                        mutatingExecuted = true
                    }
                    res
                }
            }

            val result = aiClient.decideAndExecuteWithTools(
                profile = candidate,
                goal = effectiveGoal,
                targetName = request.targetName,
                stepIndex = request.stepIndex,
                uiTree = request.uiTree,
                recentHistory = request.recentHistory,
                screenshotJpeg = request.screenshotJpeg,
                screenshotNote = request.screenshotNote,
                localOfflineOnly = request.localOfflineOnly,
                fewShotHints = request.fewShotHints,
                toolExecutor = guardedExecutor
            )

            if (result.isSuccess) {
                val outcome = result.getOrThrow()
                val fallbackUsed = idx > 0 || firstFailureSummary != null
                val banner = if (fallbackUsed) {
                    val reason = firstFailureSummary ?: "Provider unavailable"
                    "$reason — switched to ${candidate.name} (${candidate.modelId})"
                } else {
                    null
                }
                if (banner != null) {
                    Log.w(GEMINI_TOOLS_LOG_TAG, "[UnifiedAI] Fallback succeeded: $banner")
                } else {
                    Log.d(GEMINI_TOOLS_LOG_TAG, "[UnifiedAI] Answered by ${candidate.name} (${candidate.modelId})")
                }
                return Result.success(
                    UnifiedAiResponse(
                        outcome = outcome,
                        answeredByProfile = candidate,
                        answeredByModel = candidate.modelId,
                        fallbackUsed = fallbackUsed,
                        fallbackBanner = banner,
                        attemptedProviders = attempted.toList()
                    )
                )
            }

            val error = result.exceptionOrNull() ?: IllegalStateException("Unknown AI error")
            if (error is CancellationException && error !is TimeoutCancellationException) {
                throw error
            }
            lastError = error

            val humanReason = classifyHumanError(candidate, error)
            Log.w(
                GEMINI_TOOLS_LOG_TAG,
                "[UnifiedAI] Provider ${candidate.name} (${candidate.modelId}) failed: $humanReason"
            )

            // Never retry with another provider if we already ran a physical screen action on this step.
            if (mutatingExecuted) {
                return Result.failure(IllegalStateException(humanReason, error))
            }

            val canRetryNext = request.autoFallbackEnabled &&
                idx < candidates.lastIndex &&
                shouldFallbackOnError(error)

            if (!canRetryNext) {
                return Result.failure(IllegalStateException(humanReason, error))
            }

            if (firstFailureSummary == null) {
                firstFailureSummary = humanReason
            }
        }

        val finalMsg = lastError?.let { classifyHumanError(primary, it) }
            ?: firstFailureSummary
            ?: "All configured AI providers failed. Check your API keys or switch to Built-in Gemini."
        return Result.failure(IllegalStateException(finalMsg, lastError))
    }

    suspend fun generateTaskPlan(
        profile: AiProfile,
        goal: String,
        targetName: String,
        registeredSummary: String,
        uiTree: List<UiNodeSummary>,
        fallbackProfiles: List<AiProfile> = emptyList(),
        autoFallbackEnabled: Boolean = true,
        localOfflineOnly: Boolean = false
    ): List<String> {
        val planningPrompt = buildString {
            appendLine("PLANNING PHASE: Create a concise, milestone-based execution plan (2 to 6 steps) for this task.")
            appendLine("Goal: $goal")
            appendLine("Target: $targetName")
            if (registeredSummary.isNotBlank()) appendLine("Registered Inventory: $registeredSummary")
            val uiLabels = uiTree.take(12).map { it.label }.filter { it.isNotBlank() }
            if (uiLabels.isNotEmpty()) appendLine("Visible UI Elements: ${uiLabels.joinToString(", ")}")
            appendLine("Call the update_task_plan tool with your planned steps, or reply with numbered milestones.")
        }

        var plannedSteps: List<String> = emptyList()

        val req = UnifiedAiRequest(
            messages = listOf(UnifiedAiMessage(role = "user", text = planningPrompt)),
            provider = profile.provider,
            profile = profile,
            model = profile.modelId,
            goal = "Plan: $goal",
            targetName = targetName,
            stepIndex = 1,
            uiTree = uiTree,
            recentHistory = emptyList(),
            screenshotJpeg = null,
            fallbackProfiles = fallbackProfiles,
            autoFallbackEnabled = autoFallbackEnabled,
            localOfflineOnly = localOfflineOnly,
            toolExecutor = { decision ->
                if (decision.action == AgentActionType.UPDATE_TASK_PLAN && decision.steps.isNotEmpty()) {
                    plannedSteps = decision.steps
                    ToolExecutionResult(ok = true, status = "Plan updated", message = "Adopted model plan")
                } else {
                    ToolExecutionResult(ok = true, status = "Acknowledged", message = "Planning tool turn")
                }
            }
        )

        val res = runCatching { sendAIRequest(req) }.getOrNull()
        if (plannedSteps.isNotEmpty()) return plannedSteps

        val modelReply = res?.getOrNull()?.outcome?.modelFinalReply.orEmpty()
        val textSteps = modelReply.lines()
            .map { it.trim().replace(Regex("^[0-9]+[.)-]\\s*"), "") }
            .filter { it.isNotBlank() && !it.startsWith("{") }
            .take(6)
        if (textSteps.size >= 2) return textSteps

        return listOf(
            "Inspect $targetName interface and extract task context",
            "Perform core actions for: $goal",
            "Verify outcome on screen and confirm completion"
        )
    }

    suspend fun testConnection(profile: AiProfile): ConnectionTestResult {
        return aiClient.testProviderConnection(profile)
    }

    private fun buildCandidateChain(
        primary: AiProfile,
        fallbackProfiles: List<AiProfile>,
        autoFallbackEnabled: Boolean,
        localOfflineOnly: Boolean
    ): List<AiProfile> {
        val result = mutableListOf(primary)
        if (!autoFallbackEnabled) return result

        val extras = fallbackProfiles.filter { candidate ->
            candidate.id != primary.id &&
                candidate.fallbackEnabled &&
                candidate.hasRequiredCredentials() &&
                (!localOfflineOnly || isAllowedInOfflineMode(candidate)) &&
                // Avoid retrying the exact same provider + model pair twice back-to-back.
                !(candidate.provider == primary.provider && candidate.modelId.equals(primary.modelId, ignoreCase = true))
        }
        result.addAll(extras)
        return result
    }

    private fun isAllowedInOfflineMode(profile: AiProfile): Boolean {
        if (profile.provider.isLocalOnly) return true
        val host = runCatching { URI(profile.baseUrl.trim()).host.orEmpty().lowercase() }.getOrDefault("")
        return host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "10.0.2.2" ||
            host.startsWith("192.168.") || host.startsWith("10.") || host.endsWith(".local")
    }

    private fun shouldFallbackOnError(error: Throwable): Boolean {
        if (error is TimeoutCancellationException ||
            error is SocketTimeoutException ||
            error is RequestTimeoutException ||
            error is QuotaExceededException
        ) {
            return true
        }
        if (error is AiHttpException) {
            return error.statusCode == 429 || error.statusCode == 503 || error.statusCode == 504 || error.statusCode == 502
        }
        if (error is ConnectException || error is UnknownHostException) {
            return true
        }
        val msg = error.message.orEmpty().lowercase()
        if (error is ServerException) {
            if ("app check" in msg || Regex("\\b(?:400|401|403)\\b").containsMatchIn(msg)) return false
            return true
        }
        return listOf(
            "429", "rate limit", "too many requests", "quota", "resource_exhausted",
            "resource exhausted", "overloaded", "unavailable", "timed out", "timeout",
            "high demand", "503", "504", "limit reached", "neurons"
        ).any { it in msg }
    }

    companion object {
        fun classifyHumanError(profile: AiProfile, error: Throwable): String {
            val raw = error.message.orEmpty()
            val lower = raw.lowercase()
            return when {
                error is TimeoutCancellationException || error is SocketTimeoutException || error is RequestTimeoutException ->
                    "Timed out waiting for ${profile.name}"
                error is AiHttpException && error.statusCode == 429 ->
                    "Rate limit hit on ${profile.name}"
                error is AiHttpException && (error.statusCode == 401 || error.statusCode == 403) ->
                    "Invalid API key or access denied on ${profile.name}"
                error is AiHttpException && error.statusCode == 404 ->
                    "Model '${profile.modelId}' not found on ${profile.provider.displayName}"
                error is AiHttpException && (error.statusCode == 503 || error.statusCode == 504) ->
                    "${profile.name} temporarily overloaded (HTTP ${error.statusCode})"
                error is QuotaExceededException || "quota" in lower || "resource_exhausted" in lower || "neurons" in lower ->
                    "Quota exceeded on ${profile.name}"
                "rate limit" in lower || "too many requests" in lower || Regex("\\b429\\b").containsMatchIn(lower) ->
                    "Rate limit hit on ${profile.name}"
                error is ConnectException && profile.provider == AiProvider.OLLAMA_CUSTOM ->
                    "Cannot reach Ollama at ${profile.baseUrl}"
                error is UnknownHostException ->
                    "Network unreachable for ${profile.provider.displayName}"
                "app check" in lower ->
                    "Built-in Gemini App Check verification failed"
                raw.isNotBlank() -> raw.take(160)
                else -> "Request failed on ${profile.name}"
            }
        }
    }
}
