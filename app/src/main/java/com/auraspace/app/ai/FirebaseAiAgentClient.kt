package com.auraspace.app.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.AiProfile
import com.example.BuildConfig
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.FunctionCallingConfig
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.ToolConfig
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val PRIMARY_MODEL_ID = "gemini-4-hydrogen"
private const val FALLBACK_MODEL_ID = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val MAX_INLINE_IMAGE_BYTES = 18 * 1024 * 1024

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

/**
 * Built-in Gemini provider backed by Firebase AI Logic (no API key required).
 * Declares native AuraSpace function-calling tools on every chat turn, parses
 * FunctionCallPart responses, executes the real handler, and sends back matching
 * FunctionResponsePart (with call id when provided) inside the chat history.
 */
class FirebaseAiAgentClient {

    private val auraTools by lazy { AuraToolCatalog.buildFirebaseTools() }
    private val autoToolConfig by lazy {
        ToolConfig(functionCallingConfig = FunctionCallingConfig.auto())
    }

    private val defaultSystemPrompt by lazy {
        AuraToolCatalog.buildToolSystemPrompt(AiProfile.DEFAULT_QA_PERSONA)
    }

    private fun buildModel(modelName: String, level: ThinkingLevel?, systemPrompt: String): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            tools = auraTools,
            toolConfig = autoToolConfig,
            systemInstruction = content { text(systemPrompt) },
            generationConfig = generationConfig {
                temperature = 0.25f
                maxOutputTokens = 4096
                if (level != null) {
                    thinkingConfig = thinkingConfig {
                        thinkingLevel = level
                    }
                }
            }
        )

    private fun resolvePrimaryModelAndLevel(modelId: String): Pair<String, ThinkingLevel?> {
        val clean = modelId.trim().lowercase().removePrefix("models/")
        return when {
            clean.contains("gemma-4") -> "gemma-4" to null
            clean.contains("3.5-flash-lite") -> FALLBACK_MODEL_ID to ThinkingLevel.MINIMAL
            clean.contains("3.8-flash") -> "gemini-3.8-flash" to ThinkingLevel.LOW
            clean.contains("hydrogen") || clean.isBlank() -> PRIMARY_MODEL_ID to ThinkingLevel.LOW
            else -> PRIMARY_MODEL_ID to ThinkingLevel.LOW
        }
    }

    suspend fun testConnection(profile: AiProfile): ConnectionTestResult {
        val started = System.currentTimeMillis()
        val (resolvedModel, level) = resolvePrimaryModelAndLevel(profile.modelId)
        var usedModel = resolvedModel

        suspend fun ping(modelName: String, thinkingLevel: ThinkingLevel?, timeoutMs: Long): String {
            val pingModel = Firebase.ai.generativeModel(
                modelName = modelName,
                generationConfig = generationConfig {
                    maxOutputTokens = 512
                    if (thinkingLevel != null) {
                        thinkingConfig = thinkingConfig {
                            this.thinkingLevel = thinkingLevel
                        }
                    }
                }
            )
            val reply = withTimeout(timeoutMs) {
                pingModel.generateContent("Reply with OK.")
            }
            return reply.text.orEmpty().trim()
        }

        return try {
            val text = try {
                ping(resolvedModel, level, 15_000L)
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                if (resolvedModel != FALLBACK_MODEL_ID) {
                    usedModel = FALLBACK_MODEL_ID
                    ping(FALLBACK_MODEL_ID, ThinkingLevel.MINIMAL, 20_000L)
                } else {
                    throw e
                }
            } catch (e: Exception) {
                if (resolvedModel != FALLBACK_MODEL_ID && isTransientAiFailure(e)) {
                    usedModel = FALLBACK_MODEL_ID
                    ping(FALLBACK_MODEL_ID, ThinkingLevel.MINIMAL, 20_000L)
                } else {
                    throw e
                }
            }
            val elapsed = System.currentTimeMillis() - started
            ConnectionTestResult(
                ok = true,
                providerName = profile.provider.displayName,
                modelId = usedModel,
                latencyMs = elapsed,
                message = "Connected (${elapsed}ms)${if (text.isNotBlank()) " • ${text.take(24)}" else ""}"
            )
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) {
                ConnectionTestResult(
                    ok = false,
                    providerName = profile.provider.displayName,
                    modelId = usedModel,
                    latencyMs = System.currentTimeMillis() - started,
                    message = "Timed out after 15s"
                )
            } else {
                throw e
            }
        } catch (e: Exception) {
            Log.e(GEMINI_TOOLS_LOG_TAG, "[FirebaseAI] testConnection failed", e)
            ConnectionTestResult(
                ok = false,
                providerName = profile.provider.displayName,
                modelId = usedModel,
                latencyMs = System.currentTimeMillis() - started,
                message = UnifiedAiAdapter.classifyHumanError(profile, e)
            )
        }
    }

    // Lazy models keep startup safe before App Check finishes initializing.
    private val primaryHydrogenModel by lazy {
        buildModel(PRIMARY_MODEL_ID, ThinkingLevel.LOW, defaultSystemPrompt)
    }

    private val fallbackFlashLiteModel by lazy {
        buildModel(FALLBACK_MODEL_ID, ThinkingLevel.MINIMAL, defaultSystemPrompt)
    }

    suspend fun decideAndExecuteWithTools(
        profile: AiProfile,
        userPrompt: String,
        screenshotJpeg: ByteArray?,
        toolExecutor: (suspend (AgentDecision) -> ToolExecutionResult)?
    ): ToolTurnOutcome {
        val (resolvedModel, resolvedLevel) = resolvePrimaryModelAndLevel(profile.modelId)
        val useLiteOnly = resolvedModel == FALLBACK_MODEL_ID
        val customPersona = profile.persona.trim().takeIf {
            it.isNotEmpty() && it != AiProfile.DEFAULT_QA_PERSONA
        }

        val primaryModel: GenerativeModel
        val fallbackModel: GenerativeModel
        if (customPersona != null || (resolvedModel != PRIMARY_MODEL_ID && resolvedModel != FALLBACK_MODEL_ID)) {
            val sys = if (customPersona != null) {
                AuraToolCatalog.buildToolSystemPrompt(customPersona)
            } else {
                defaultSystemPrompt
            }
            primaryModel = buildModel(resolvedModel, resolvedLevel, sys)
            fallbackModel = buildModel(FALLBACK_MODEL_ID, ThinkingLevel.MINIMAL, sys)
        } else {
            primaryModel = if (useLiteOnly) fallbackFlashLiteModel else primaryHydrogenModel
            fallbackModel = fallbackFlashLiteModel
        }

        if (BuildConfig.DEBUG) {
            Log.d(
                GEMINI_TOOLS_LOG_TAG,
                "[FirebaseAI] Outgoing tools (${AuraToolCatalog.toolNames.size}): ${AuraToolCatalog.toolNames.joinToString(", ")}"
            )
        }

        val bitmap: Bitmap? = decodeSafeBitmap(screenshotJpeg)
        try {
            val initialPrompt = content("user") {
                if (bitmap != null) {
                    image(bitmap)
                }
                text(ObservationRedactor.redact(userPrompt))
            }

            // Track state outside the retry lambda so we never re-run a mutating UI tool on failover.
            var alreadyExecutedMutating = false
            var lastDecision: AgentDecision? = null
            var lastExecutionResult: ToolExecutionResult? = null
            val traces = mutableListOf<ToolCallTrace>()
            var activeTimeoutMs = if (useLiteOnly) FALLBACK_TIMEOUT_MS else PRIMARY_TIMEOUT_MS

            val firstResponse = try {
                if (useLiteOnly) {
                    withTimeout(FALLBACK_TIMEOUT_MS) {
                        val chat = primaryModel.startChat()
                        Pair(chat, chat.sendMessage(initialPrompt))
                    }
                } else {
                    runWithFallback(primaryModel, fallbackModel) { model ->
                        val isFallback = model === fallbackModel
                        activeTimeoutMs = if (isFallback) FALLBACK_TIMEOUT_MS else PRIMARY_TIMEOUT_MS
                        withTimeout(activeTimeoutMs) {
                            val chat = model.startChat()
                            Pair(chat, chat.sendMessage(initialPrompt))
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(GEMINI_TOOLS_LOG_TAG, "[FirebaseAI] Initial tool turn timed out", e)
                throw IllegalStateException("Built-in Gemini timed out. Please check connection and retry.", e)
            }

            val chat = firstResponse.first
            var response = firstResponse.second

            for (round in 1..MAX_TOOL_ROUNDS) {
                val calls = response.functionCalls
                val textReply = response.text.orEmpty().trim()
                Log.d(
                    GEMINI_TOOLS_LOG_TAG,
                    "[FirebaseAI] Round $round response: functionCalls=${calls.size}, textLen=${textReply.length}"
                )

                if (calls.isEmpty()) {
                    if (lastDecision != null) {
                        Log.d(
                            GEMINI_TOOLS_LOG_TAG,
                            "[FirebaseAI] Round $round final reply after tool execution: ${textReply.take(240)}"
                        )
                        return ToolTurnOutcome(
                            decision = lastDecision,
                            executedViaTool = toolExecutor != null,
                            executionResult = lastExecutionResult,
                            modelFinalReply = textReply,
                            traces = traces.toList()
                        )
                    }

                    // Model replied with plain text on turn 1 instead of calling a tool.
                    Log.w(
                        GEMINI_TOOLS_LOG_TAG,
                        "[FirebaseAI] Model returned text instead of functionCall on round 1: ${textReply.take(240)}"
                    )
                    val fallbackDecision = parseFallbackJsonDecision(textReply)
                    if (toolExecutor != null) {
                        val result = toolExecutor(fallbackDecision)
                        Log.d(
                            GEMINI_TOOLS_LOG_TAG,
                            "[FirebaseAI] Fallback handler executed ${fallbackDecision.action.name}: ok=${result.ok}, status=${result.status}"
                        )
                        traces.add(
                            ToolCallTrace(
                                toolName = fallbackDecision.action.name.lowercase(),
                                callId = null,
                                argsSummary = "(text-fallback)",
                                handlerStatus = result.status,
                                modelReply = textReply,
                                usedNativeToolCall = false
                            )
                        )
                        return ToolTurnOutcome(
                            decision = fallbackDecision,
                            executedViaTool = true,
                            executionResult = result,
                            modelFinalReply = textReply,
                            traces = traces.toList()
                        )
                    }
                    return ToolTurnOutcome(
                        decision = fallbackDecision,
                        executedViaTool = false,
                        modelFinalReply = textReply,
                        traces = traces.toList()
                    )
                }

                // If no executor was provided, return the first parsed decision directly.
                if (toolExecutor == null) {
                    val call = calls.first()
                    val decision = AuraToolCatalog.parseDecisionFromFirebaseArgs(call.name, call.args)
                    val redactedArgs = ObservationRedactor.redactTextForToolLog(call.name, call.args.toString())
                    Log.d(
                        GEMINI_TOOLS_LOG_TAG,
                        "[FirebaseAI] Parsed functionCall=${call.name}, id=${call.id ?: "none"}, args=$redactedArgs"
                    )
                    return ToolTurnOutcome(
                        decision = decision,
                        executedViaTool = false,
                        traces = listOf(
                            ToolCallTrace(
                                toolName = call.name,
                                callId = call.id,
                                argsSummary = redactedArgs.take(220),
                                handlerStatus = "Parsed (no executor)",
                                usedNativeToolCall = true
                            )
                        )
                    )
                }

                val responseParts = mutableListOf<FunctionResponsePart>()
                for (call: FunctionCallPart in calls) {
                    val redactedArgs = ObservationRedactor.redactTextForToolLog(call.name, call.args.toString())
                    Log.d(
                        GEMINI_TOOLS_LOG_TAG,
                        "[FirebaseAI] Incoming functionCall: name=${call.name}, id=${call.id ?: "none"}, args=$redactedArgs"
                    )
                    val decision = AuraToolCatalog.parseDecisionFromFirebaseArgs(call.name, call.args)
                    val isMutating = AuraToolCatalog.isMutatingAction(call.name)

                    val execResult = if (alreadyExecutedMutating && isMutating) {
                        ToolExecutionResult(
                            ok = false,
                            status = "Deferred",
                            message = "A screen action already ran this step. Reply briefly with a summary (or call report_bug/done) so the next step gets a fresh screenshot."
                        )
                    } else {
                        val realResult = toolExecutor(decision)
                        if (isMutating) alreadyExecutedMutating = true
                        lastDecision = decision
                        lastExecutionResult = realResult
                        realResult
                    }

                    Log.d(
                        GEMINI_TOOLS_LOG_TAG,
                        "[FirebaseAI] Handler output for ${call.name}: ok=${execResult.ok}, status=${execResult.status}, uiChanged=${execResult.uiChanged}, msg=${ObservationRedactor.redact(execResult.message).take(200)}"
                    )

                    val responseJson = AuraToolCatalog.toFirebaseResponseObject(execResult)
                    responseParts.add(
                        FunctionResponsePart(
                            name = call.name,
                            response = responseJson,
                            id = call.id
                        )
                    )
                    traces.add(
                        ToolCallTrace(
                            toolName = call.name,
                            callId = call.id,
                            argsSummary = redactedArgs.take(220),
                            handlerStatus = execResult.status,
                            usedNativeToolCall = true
                        )
                    )
                }

                // If we hit the final round, don't issue another network call.
                if (round == MAX_TOOL_ROUNDS) {
                    break
                }

                val functionResponseContent: Content = content(role = "function") {
                    responseParts.forEach { part(it) }
                }
                Log.d(
                    GEMINI_TOOLS_LOG_TAG,
                    "[FirebaseAI] Sending ${responseParts.size} functionResponse part(s) back in chat history (round ${round + 1})"
                )

                response = try {
                    withTimeout(activeTimeoutMs) {
                        chat.sendMessage(functionResponseContent)
                    }
                } catch (e: CancellationException) {
                    if (e is TimeoutCancellationException && lastDecision != null) {
                        Log.w(GEMINI_TOOLS_LOG_TAG, "[FirebaseAI] Follow-up reply timed out after handler succeeded", e)
                        break
                    }
                    throw e
                } catch (e: Exception) {
                    Log.e(GEMINI_TOOLS_LOG_TAG, "[FirebaseAI] Follow-up turn failed after tool execution", e)
                    if (lastDecision != null) {
                        break
                    }
                    throw e
                }
            }

            val finalDecision = lastDecision
                ?: throw IllegalStateException("Built-in Gemini finished tool rounds without producing an action.")
            return ToolTurnOutcome(
                decision = finalDecision,
                executedViaTool = true,
                executionResult = lastExecutionResult,
                modelFinalReply = response.text.orEmpty().trim(),
                traces = traces.toList()
            )
        } catch (e: TimeoutCancellationException) {
            Log.e(GEMINI_TOOLS_LOG_TAG, "Built-in Gemini request timed out", e)
            throw IllegalStateException("Built-in Gemini timed out. Please check connection and retry.", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(GEMINI_TOOLS_LOG_TAG, "Built-in Gemini inference failed", e)
            throw e
        } finally {
            bitmap?.recycle()
        }
    }

    private fun parseFallbackJsonDecision(rawText: String): AgentDecision {
        val cleaned = rawText
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start in 0..end) {
            val parsed = runCatching { JSONObject(cleaned.substring(start, end + 1)) }.getOrNull()
            if (parsed != null) {
                val actionName = parsed.optString("action", "wait")
                return AuraToolCatalog.parseDecisionFromToolArgs(actionName, parsed)
            }
        }
        return AgentDecision(
            thought = cleaned.ifBlank { "Model replied without invoking an AuraSpace tool." },
            action = AgentActionType.WAIT,
            durationMs = 600L
        )
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return block(primary)
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(GEMINI_TOOLS_LOG_TAG, "Primary Gemini model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back to $FALLBACK_MODEL_ID", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(GEMINI_TOOLS_LOG_TAG, "Primary Gemini model hit transient error; falling back to $FALLBACK_MODEL_ID", e)
        }
        return block(fallback)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private fun decodeSafeBitmap(jpegBytes: ByteArray?): Bitmap? {
        if (jpegBytes == null || jpegBytes.isEmpty() || jpegBytes.size > MAX_INLINE_IMAGE_BYTES) {
            return null
        }
        return runCatching {
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        }.onFailure { err ->
            Log.w(GEMINI_TOOLS_LOG_TAG, "Failed to decode screenshot bytes for Gemini", err)
        }.getOrNull()
    }
}
