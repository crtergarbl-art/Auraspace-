package com.auraspace.app.ai

import android.util.Base64
import android.util.Log
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.AiProvider
import com.auraspace.app.model.UiNodeSummary
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

class AiClient {

    private val firebaseAiClient = FirebaseAiAgentClient()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun decideNextAction(
        profile: AiProfile,
        goal: String,
        targetName: String,
        stepIndex: Int,
        uiTree: List<UiNodeSummary>,
        recentHistory: List<String>,
        screenshotJpeg: ByteArray?,
        screenshotNote: String = "",
        localOfflineOnly: Boolean = false,
        fewShotHints: List<String> = emptyList()
    ): Result<AgentDecision> = decideAndExecuteWithTools(
        profile = profile,
        goal = goal,
        targetName = targetName,
        stepIndex = stepIndex,
        uiTree = uiTree,
        recentHistory = recentHistory,
        screenshotJpeg = screenshotJpeg,
        screenshotNote = screenshotNote,
        localOfflineOnly = localOfflineOnly,
        fewShotHints = fewShotHints,
        toolExecutor = null
    ).map { it.decision }

    suspend fun decideAndExecuteWithTools(
        profile: AiProfile,
        goal: String,
        targetName: String,
        stepIndex: Int,
        uiTree: List<UiNodeSummary>,
        recentHistory: List<String>,
        screenshotJpeg: ByteArray?,
        screenshotNote: String = "",
        localOfflineOnly: Boolean = false,
        fewShotHints: List<String> = emptyList(),
        toolExecutor: (suspend (AgentDecision) -> ToolExecutionResult)? = null
    ): Result<ToolTurnOutcome> = withContext(Dispatchers.IO) {
        try {
            if (profile.provider == AiProvider.OFFLINE_HEURISTIC) {
                val decision = decideOfflineHeuristic(
                    goal = goal,
                    stepIndex = stepIndex,
                    uiTree = uiTree,
                    recentHistory = recentHistory
                )
                return@withContext Result.success(
                    ToolTurnOutcome(decision = decision, executedViaTool = false)
                )
            }

            if (profile.provider == AiProvider.GEMINI_BUILTIN) {
                if (localOfflineOnly) {
                    throw IllegalStateException(
                        "Local/Offline Privacy Mode blocked Built-in Gemini. Turn it off in Settings or pick On-Device Offline / Ollama."
                    )
                }
                val userPrompt = buildUserPrompt(
                    goal,
                    targetName,
                    stepIndex,
                    uiTree,
                    recentHistory,
                    screenshotNote,
                    fewShotHints
                )
                val shot = if (profile.visionEnabled) screenshotJpeg else null
                return@withContext Result.success(
                    firebaseAiClient.decideAndExecuteWithTools(
                        profile = profile,
                        userPrompt = userPrompt,
                        screenshotJpeg = shot,
                        toolExecutor = toolExecutor
                    )
                )
            }

            val cleanBaseUrl = profile.baseUrl.trim().trimEnd('/')
            val uri = URI(cleanBaseUrl)
            require(uri.scheme == "http" || uri.scheme == "https") {
                "AI endpoint must use http:// or https://"
            }
            if (uri.scheme.equals("http", ignoreCase = true) && !isLocalHost(uri.host.orEmpty())) {
                throw IllegalStateException("Refusing to send API credentials over unencrypted HTTP to '${uri.host}'. Use https://.")
            }
            if (localOfflineOnly && !isLocalHost(uri.host.orEmpty())) {
                throw IllegalStateException("Local/Offline Privacy Mode blocked cloud host '${uri.host}'. Switch to Ollama or On-Device Offline.")
            }
            val missingCreds = profile.missingCredentialReason()
            if (missingCreds != null) {
                throw IllegalStateException(missingCreds)
            }

            val activeSecrets = listOf(profile.apiKey, profile.accountId).filter { it.isNotBlank() }
            val safeUiTree = ObservationRedactor.sanitizeUiNodes(uiTree, activeSecrets)
            val systemPrompt = buildSystemPrompt(profile)
            val toolPrompt = AuraToolCatalog.buildToolSystemPrompt(
                profile.persona.ifBlank { AiProfile.DEFAULT_QA_PERSONA }
            )
            val userPrompt = ObservationRedactor.redact(
                buildUserPrompt(goal, targetName, stepIndex, safeUiTree, recentHistory, screenshotNote, fewShotHints),
                activeSecrets
            )
            val useVision = profile.visionEnabled && screenshotJpeg != null && screenshotJpeg.isNotEmpty()
            val imageBase64 = if (useVision) {
                Base64.encodeToString(screenshotJpeg, Base64.NO_WRAP)
            } else {
                null
            }

            val isGeminiOpenAiEndpoint = profile.provider == AiProvider.GEMINI &&
                cleanBaseUrl.contains("/openai", ignoreCase = true)

            if (profile.provider == AiProvider.GEMINI && !isGeminiOpenAiEndpoint) {
                return@withContext Result.success(
                    callGeminiWithTools(
                        baseUrl = cleanBaseUrl,
                        profile = profile,
                        systemPrompt = toolPrompt,
                        userPrompt = userPrompt,
                        imageBase64 = imageBase64,
                        toolExecutor = toolExecutor
                    )
                )
            }

            if (profile.provider == AiProvider.ANTHROPIC) {
                return@withContext Result.success(
                    callAnthropicWithTools(
                        baseUrl = cleanBaseUrl,
                        profile = profile,
                        systemPrompt = toolPrompt,
                        userPrompt = userPrompt,
                        imageBase64 = imageBase64,
                        toolExecutor = toolExecutor
                    )
                )
            }

            // All OpenAI-compatible providers (OpenRouter free router, Groq, Cloudflare Workers AI,
            // GitHub Models, Hugging Face, Cerebras, Ollama, OpenAI, and Gemini /openai endpoint).
            Result.success(
                callOpenAiCompatibleWithTools(
                    baseUrl = cleanBaseUrl,
                    profile = profile,
                    systemPrompt = toolPrompt,
                    fallbackJsonSystemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    imageBase64 = imageBase64,
                    toolExecutor = toolExecutor
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val safeMsg = ObservationRedactor.redact(e.message.orEmpty(), listOf(profile.apiKey, profile.accountId))
            Log.e(GEMINI_TOOLS_LOG_TAG, "AI step failed for provider=${profile.provider.name}: $safeMsg", e)
            Result.failure(e)
        }
    }

    private fun buildSystemPrompt(profile: AiProfile): String = """
        You are AuraSpace AI, an autonomous Android app & web QA/automation agent operating an app exactly like a human user.
        Persona: ${profile.persona.ifBlank { AiProfile.DEFAULT_QA_PERSONA }}

        Coordinate System:
        - ALL coordinates (x, y, x2, y2) MUST be normalized integers/numbers between 0 and 1000, where (0,0) is top-left and (1000,1000) is bottom-right.

        Output Format:
        Return ONLY a single valid JSON object (no markdown fences, no commentary) with this exact schema:
        {
          "thought": "brief reasoning about what you see and why you chose this action",
          "action": "tap|double_tap|long_press|long_press_drag|swipe|fling|pinch_in|pinch_out|type_text|press_back|press_home|capture_moment|wait|report_bug|done",
          "x": 500,
          "y": 500,
          "x2": 500,
          "y2": 250,
          "text": "",
          "durationMs": 350,
          "bugSeverity": "low|medium|high|critical",
          "bugSummary": ""
        }

        Rules:
        - When action is "type_text", provide x,y of the input field and the string in "text".
        - Use "long_press_drag" to drag from (x,y) to (x2,y2). Use "fling" for fast scrolling. Use "pinch_in"/"pinch_out" for zoom.
        - Use "capture_moment" only when you specifically need a fresh screenshot of an exact visual transition (rate-limited).
        - When action is "report_bug", describe the visual/functional defect in "bugSummary" and set "bugSeverity".
        - When the goal is accomplished or thoroughly tested, return action "done".
    """.trimIndent()

    private fun buildUserPrompt(
        goal: String,
        targetName: String,
        stepIndex: Int,
        uiTree: List<UiNodeSummary>,
        recentHistory: List<String>,
        screenshotNote: String,
        fewShotHints: List<String> = emptyList()
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Target App: $targetName")
        sb.appendLine("Step: $stepIndex")
        sb.appendLine("Goal: $goal")
        if (screenshotNote.isNotBlank()) {
            sb.appendLine("Screenshot Status: $screenshotNote")
        }
        if (fewShotHints.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("Past Successful Patterns on This App:")
            fewShotHints.take(4).forEach { sb.appendLine("- $it") }
        }
        sb.appendLine()
        if (recentHistory.isNotEmpty()) {
            sb.appendLine("Recent Actions:")
            recentHistory.takeLast(6).forEach { sb.appendLine("- $it") }
            sb.appendLine()
        }
        sb.appendLine("Interactive UI Elements (index-addressed, normalized 0..1000):")
        if (uiTree.isEmpty()) {
            sb.appendLine("(No DOM/accessibility nodes detected — use read_page or rely on screenshot if provided)")
        } else {
            uiTree.take(55).forEachIndexed { idx, node ->
                val nodeIdx = if (node.index >= 0) node.index else idx
                val meta = buildString {
                    if (node.resourceId.isNotBlank()) append(" id=${node.resourceId}")
                    if (node.selector.isNotBlank()) append(" sel=\"${node.selector.take(64)}\"")
                    if (node.editable) append(" [editable]")
                    if (node.checked != null) append(" [checked=${node.checked}]")
                    if (node.href.isNotBlank()) append(" href=${node.href.take(70)}")
                }
                sb.appendLine("[$nodeIdx] [${node.kind}] \"${node.label}\"$meta @ (${node.x}, ${node.y})")
            }
        }
        sb.appendLine()
        sb.appendLine("Select the best AuraSpace tool call now.")
        return sb.toString()
    }

    private fun decideOfflineHeuristic(
        goal: String,
        stepIndex: Int,
        uiTree: List<UiNodeSummary>,
        recentHistory: List<String>
    ): AgentDecision {
        val visitedLabels = recentHistory.joinToString(" ").lowercase()
        val keywords = goal.lowercase().split(Regex("\\W+")).filter { it.length >= 4 }

        if (uiTree.isEmpty() && stepIndex >= 2) {
            return AgentDecision(
                thought = "Offline engine: no interactive elements visible; pressing back to recover navigation.",
                action = AgentActionType.PRESS_BACK
            )
        }

        if (stepIndex % 4 == 0) {
            return AgentDecision(
                thought = "Offline engine: scrolling down to inspect lower content and verify scroll behavior.",
                action = AgentActionType.FLING,
                x = 500f,
                y = 780f,
                x2 = 500f,
                y2 = 240f,
                durationMs = 150L
            )
        }

        val candidate = uiTree.firstOrNull { node ->
            val lbl = node.label.lowercase()
            lbl.length >= 2 &&
                !visitedLabels.contains(lbl.take(12)) &&
                keywords.any { lbl.contains(it) }
        } ?: uiTree.firstOrNull { node ->
            val lbl = node.label.lowercase()
            lbl.length >= 2 &&
                !visitedLabels.contains(lbl.take(12)) &&
                node.kind.lowercase() in setOf("a", "button", "textview", "imageview", "linearlayout")
        }

        return if (candidate != null) {
            AgentDecision(
                thought = "Offline engine: tapping \"${candidate.label.take(40)}\" to explore flow privately on-device.",
                action = AgentActionType.TAP,
                x = candidate.x.toFloat(),
                y = candidate.y.toFloat(),
                durationMs = 70L
            )
        } else if (stepIndex >= 6) {
            AgentDecision(
                thought = "Offline engine: explored visible interactive nodes without needing external AI.",
                action = AgentActionType.DONE
            )
        } else {
            AgentDecision(
                thought = "Offline engine: scrolling gently to discover additional elements.",
                action = AgentActionType.SWIPE,
                x = 500f,
                y = 740f,
                x2 = 500f,
                y2 = 300f,
                durationMs = 360L
            )
        }
    }

    private fun isLocalHost(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "localhost" ||
            h == "127.0.0.1" ||
            h == "::1" ||
            h == "10.0.2.2" ||
            h.startsWith("192.168.") ||
            h.startsWith("10.") ||
            h.endsWith(".local")
    }

    suspend fun testProviderConnection(profile: AiProfile): ConnectionTestResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val model = profile.modelId.ifBlank { profile.provider.defaultModel }
        try {
            if (profile.provider == AiProvider.OFFLINE_HEURISTIC) {
                return@withContext ConnectionTestResult(
                    ok = true,
                    providerName = profile.provider.displayName,
                    modelId = model,
                    latencyMs = System.currentTimeMillis() - started,
                    message = "Ready (100% on-device)"
                )
            }
            if (profile.provider == AiProvider.GEMINI_BUILTIN) {
                return@withContext firebaseAiClient.testConnection(profile)
            }
            val missing = profile.missingCredentialReason()
            if (missing != null) {
                return@withContext ConnectionTestResult(
                    ok = false,
                    providerName = profile.provider.displayName,
                    modelId = model,
                    latencyMs = System.currentTimeMillis() - started,
                    message = missing
                )
            }

            val cleanBaseUrl = profile.baseUrl.trim().trimEnd('/')
            val uri = URI(cleanBaseUrl)
            require(uri.scheme == "http" || uri.scheme == "https") {
                "Base URL must start with http:// or https://"
            }
            if (uri.scheme.equals("http", ignoreCase = true) && !isLocalHost(uri.host.orEmpty())) {
                throw IllegalStateException("Refusing to send API credentials over unencrypted HTTP to '${uri.host}'. Use https://.")
            }

            val shortClient = httpClient.newBuilder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(18, TimeUnit.SECONDS)
                .build()

            val replyPreview = when {
                profile.provider == AiProvider.GEMINI && !cleanBaseUrl.contains("/openai", ignoreCase = true) -> {
                    val cleanModel = model.removePrefix("models/")
                    val url = "$cleanBaseUrl/models/$cleanModel:generateContent"
                    val body = JSONObject().apply {
                        put(
                            "contents",
                            JSONArray().put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK.")))
                            )
                        )
                        put("generationConfig", JSONObject().put("maxOutputTokens", 256))
                    }
                    val req = Request.Builder()
                        .url(url)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("x-goog-api-key", profile.apiKey.trim())
                        .post(body.toString().toRequestBody(jsonMediaType))
                        .build()
                    shortClient.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw AiHttpException(resp.code, profile.provider.displayName, "HTTP ${resp.code}: ${extractErrorMessage(raw)}")
                        }
                        val parts = JSONObject(raw).optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                        val visibleText = buildString {
                            if (parts != null) {
                                for (i in 0 until parts.length()) {
                                    val p = parts.optJSONObject(i) ?: continue
                                    if (!p.optBoolean("thought", false) && p.has("text")) {
                                        append(p.optString("text"))
                                    }
                                }
                            }
                        }.trim()
                        visibleText.ifBlank {
                            parts?.optJSONObject(0)?.optString("text").orEmpty().trim()
                        }
                    }
                }
                profile.provider == AiProvider.ANTHROPIC -> {
                    val url = if (cleanBaseUrl.endsWith("/messages")) cleanBaseUrl else "$cleanBaseUrl/messages"
                    val body = JSONObject()
                        .put("model", model)
                        .put("max_tokens", 16)
                        .put(
                            "messages",
                            JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with OK."))
                        )
                    val req = Request.Builder()
                        .url(url)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("x-api-key", profile.apiKey.trim())
                        .addHeader("anthropic-version", "2023-06-01")
                        .post(body.toString().toRequestBody(jsonMediaType))
                        .build()
                    shortClient.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw AiHttpException(resp.code, profile.provider.displayName, "HTTP ${resp.code}: ${extractErrorMessage(raw)}")
                        }
                        "OK"
                    }
                }
                else -> {
                    val url = resolveOpenAiChatCompletionsUrl(cleanBaseUrl, profile)
                    val body = JSONObject()
                        .put("model", model)
                        .put("max_tokens", 16)
                        .put(
                            "messages",
                            JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with OK."))
                        )
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .addHeader("Content-Type", "application/json")
                        .post(body.toString().toRequestBody(jsonMediaType))
                    if (profile.apiKey.isNotBlank()) {
                        reqBuilder.addHeader("Authorization", "Bearer ${profile.apiKey.trim()}")
                    }
                    if (profile.provider == AiProvider.OPENROUTER || profile.provider == AiProvider.OPENROUTER_FREE) {
                        reqBuilder.addHeader("HTTP-Referer", "https://auraspace.app")
                        reqBuilder.addHeader("X-Title", "AuraSpace AI")
                    }
                    shortClient.newCall(reqBuilder.build()).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw AiHttpException(resp.code, profile.provider.displayName, "HTTP ${resp.code}: ${extractErrorMessage(raw)}")
                        }
                        val msg = JSONObject(raw).optJSONArray("choices")
                            ?.optJSONObject(0)
                            ?.optJSONObject("message")
                        msg?.optString("content").orEmpty().trim()
                    }
                }
            }

            val elapsed = System.currentTimeMillis() - started
            ConnectionTestResult(
                ok = true,
                providerName = profile.provider.displayName,
                modelId = model,
                latencyMs = elapsed,
                message = "Connected (${elapsed}ms)${if (replyPreview.isNotBlank()) " • ${replyPreview.take(20)}" else ""}"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ConnectionTestResult(
                ok = false,
                providerName = profile.provider.displayName,
                modelId = model,
                latencyMs = System.currentTimeMillis() - started,
                message = UnifiedAiAdapter.classifyHumanError(profile, e)
            )
        }
    }

    private fun resolveOpenAiChatCompletionsUrl(baseUrl: String, profile: AiProfile): String {
        val clean = baseUrl.trim().trimEnd('/')
        if (profile.provider == AiProvider.CLOUDFLARE_WORKERS_AI) {
            if (clean.contains("/accounts/") && clean.endsWith("/chat/completions")) {
                return clean
            }
            val acct = profile.accountId.trim()
            return "$clean/accounts/$acct/ai/v1/chat/completions"
        }
        return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
    }

    private suspend fun callOpenAiCompatibleWithTools(
        baseUrl: String,
        profile: AiProfile,
        systemPrompt: String,
        fallbackJsonSystemPrompt: String,
        userPrompt: String,
        imageBase64: String?,
        toolExecutor: (suspend (AgentDecision) -> ToolExecutionResult)?
    ): ToolTurnOutcome {
        val url = resolveOpenAiChatCompletionsUrl(baseUrl, profile)
        val model = profile.modelId.ifBlank { profile.provider.defaultModel }
        val toolsPayload = AuraToolCatalog.buildOpenAiToolsPayload()

        val userContent: Any = if (imageBase64 != null) {
            JSONArray().apply {
                put(JSONObject().put("type", "text").put("text", userPrompt))
                put(
                    JSONObject()
                        .put("type", "image_url")
                        .put(
                            "image_url",
                            JSONObject().put("url", "data:image/jpeg;base64,$imageBase64")
                        )
                )
            }
        } else {
            userPrompt
        }

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            put(JSONObject().put("role", "user").put("content", userContent))
        }

        var useTools = true
        var alreadyExecutedMutating = false
        var lastDecision: AgentDecision? = null
        var lastExecutionResult: ToolExecutionResult? = null
        var finalModelReply = ""
        val traces = mutableListOf<ToolCallTrace>()

        for (round in 1..MAX_TOOL_ROUNDS) {
            val bodyJson = JSONObject().apply {
                put("model", model)
                put("temperature", 0.25)
                put("max_tokens", 768)
                put("messages", messages)
                if (useTools) {
                    // Always pass `tools` on EVERY turn in OpenAI format.
                    put("tools", toolsPayload)
                    put("tool_choice", "auto")
                } else if (profile.provider == AiProvider.OPENAI ||
                    profile.provider == AiProvider.GROQ_DEEPSEEK ||
                    profile.provider == AiProvider.CEREBRAS_FREE
                ) {
                    put("response_format", JSONObject().put("type", "json_object"))
                }
            }

            Log.d(
                GEMINI_TOOLS_LOG_TAG,
                "[OpenAI:${profile.provider.name}] Round $round POST $url (model=$model, tools=$useTools)"
            )

            val rawResponse = try {
                executeOpenAiPost(url, profile, bodyJson)
            } catch (e: AiHttpException) {
                // If a free/local model rejects tool declarations with HTTP 400, retry once in strict JSON mode.
                if (round == 1 && useTools && e.statusCode == 400 &&
                    listOf("tool", "function", "schema", "not support").any { it in e.message.lowercase() }
                ) {
                    Log.w(
                        GEMINI_TOOLS_LOG_TAG,
                        "[OpenAI:${profile.provider.name}] Model rejected tools payload; retrying with JSON prompt fallback"
                    )
                    useTools = false
                    messages.getJSONObject(0).put("content", fallbackJsonSystemPrompt)
                    val retryBody = JSONObject().apply {
                        put("model", model)
                        put("temperature", 0.25)
                        put("max_tokens", 512)
                        put("messages", messages)
                    }
                    executeOpenAiPost(url, profile, retryBody)
                } else if (round > 1 && lastDecision != null) {
                    Log.w(GEMINI_TOOLS_LOG_TAG, "[OpenAI:${profile.provider.name}] Follow-up turn failed after tool ran", e)
                    break
                } else {
                    throw e
                }
            }

            val obj = JSONObject(rawResponse)
            val messageObj = obj.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?: throw IllegalStateException("${profile.provider.displayName} returned no message choices")

            val toolCalls = messageObj.optJSONArray("tool_calls")
            val contentText = extractOpenAiMessageText(messageObj)

            if (toolCalls == null || toolCalls.length() == 0) {
                finalModelReply = contentText
                if (lastDecision != null) {
                    return ToolTurnOutcome(
                        decision = lastDecision,
                        executedViaTool = toolExecutor != null,
                        executionResult = lastExecutionResult,
                        modelFinalReply = finalModelReply,
                        traces = traces.toList()
                    )
                }

                val parsedDecision = runCatching { parseDecision(contentText) }
                    .getOrElse {
                        if (contentText.isBlank()) {
                            throw IllegalStateException("${profile.provider.displayName} returned an empty response")
                        }
                        AgentDecision(
                            thought = contentText.take(240),
                            action = AgentActionType.WAIT,
                            durationMs = 600L
                        )
                    }
                if (toolExecutor != null) {
                    val execRes = toolExecutor(parsedDecision)
                    traces.add(
                        ToolCallTrace(
                            toolName = parsedDecision.action.name.lowercase(),
                            callId = null,
                            argsSummary = "(json-fallback)",
                            handlerStatus = execRes.status,
                            modelReply = contentText,
                            usedNativeToolCall = false
                        )
                    )
                    return ToolTurnOutcome(
                        decision = parsedDecision,
                        executedViaTool = true,
                        executionResult = execRes,
                        modelFinalReply = contentText,
                        traces = traces.toList()
                    )
                }
                return ToolTurnOutcome(
                    decision = parsedDecision,
                    executedViaTool = false,
                    modelFinalReply = contentText,
                    traces = traces.toList()
                )
            }

            if (toolExecutor == null) {
                val firstCall = toolCalls.getJSONObject(0)
                val fnObj = firstCall.optJSONObject("function") ?: JSONObject()
                val fnName = fnObj.optString("name", "wait")
                val fnId = firstCall.optString("id").takeIf { it.isNotBlank() }
                val argsObj = parseOpenAiArgs(fnObj.opt("arguments"))
                return ToolTurnOutcome(
                    decision = AuraToolCatalog.parseDecisionFromToolArgs(fnName, argsObj),
                    executedViaTool = false,
                    traces = listOf(
                        ToolCallTrace(
                            toolName = fnName,
                            callId = fnId,
                            argsSummary = AuraToolCatalog.summarizeArgs(argsObj, fnName),
                            handlerStatus = "Parsed (no executor)",
                            usedNativeToolCall = true
                        )
                    )
                )
            }

            // Append the assistant's message (including tool_calls) verbatim into conversation history.
            messages.put(messageObj)

            for (i in 0 until toolCalls.length()) {
                val tc = toolCalls.optJSONObject(i) ?: continue
                val callId = tc.optString("id").ifBlank { "call_${round}_$i" }
                val fnObj = tc.optJSONObject("function") ?: JSONObject()
                val fnName = fnObj.optString("name").trim()
                val argsObj = parseOpenAiArgs(fnObj.opt("arguments"))

                Log.d(
                    GEMINI_TOOLS_LOG_TAG,
                    "[OpenAI:${profile.provider.name}] Incoming tool_call: name=$fnName, id=$callId, args=${AuraToolCatalog.summarizeArgs(argsObj, fnName)}"
                )

                val execResult = if (fnName.isBlank()) {
                    ToolExecutionResult(ok = false, status = "Error", message = "Empty function name in tool_call.")
                } else {
                    val decision = AuraToolCatalog.parseDecisionFromToolArgs(fnName, argsObj)
                    val isMutating = AuraToolCatalog.isMutatingAction(fnName)
                    if (alreadyExecutedMutating && isMutating) {
                        ToolExecutionResult(
                            ok = false,
                            status = "Deferred",
                            message = "A screen action already ran this step. Summarize the result or call report_bug/done."
                        )
                    } else {
                        val realResult = toolExecutor(decision)
                        if (isMutating) alreadyExecutedMutating = true
                        lastDecision = decision
                        lastExecutionResult = realResult
                        realResult
                    }
                }

                // Append matching role="tool" callback message into history.
                messages.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", callId)
                        .put("name", fnName)
                        .put("content", AuraToolCatalog.toRestResponseObject(execResult).toString())
                )
                traces.add(
                    ToolCallTrace(
                        toolName = fnName,
                        callId = callId,
                        argsSummary = AuraToolCatalog.summarizeArgs(argsObj, fnName),
                        handlerStatus = execResult.status,
                        usedNativeToolCall = true
                    )
                )
            }
        }

        val finalDecision = lastDecision
            ?: throw IllegalStateException("${profile.provider.displayName} finished tool rounds without returning an action.")
        return ToolTurnOutcome(
            decision = finalDecision,
            executedViaTool = true,
            executionResult = lastExecutionResult,
            modelFinalReply = finalModelReply,
            traces = traces.toList()
        )
    }

    private fun executeOpenAiPost(url: String, profile: AiProfile, bodyJson: JSONObject): String {
        val requestBuilder = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(jsonMediaType))

        if (profile.apiKey.isNotBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer ${profile.apiKey.trim()}")
        }
        if (profile.provider == AiProvider.OPENROUTER || profile.provider == AiProvider.OPENROUTER_FREE) {
            requestBuilder.addHeader("HTTP-Referer", "https://auraspace.app")
            requestBuilder.addHeader("X-Title", "AuraSpace AI")
        }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                AuraToolCatalog.logChunked(
                    Log.ERROR,
                    "[OpenAI:${profile.provider.name}] HTTP ${response.code} error",
                    raw.ifBlank { "(empty body)" }
                )
                throw AiHttpException(
                    statusCode = response.code,
                    providerName = profile.provider.displayName,
                    message = "${profile.provider.displayName} HTTP ${response.code}: ${extractErrorMessage(raw)}"
                )
            }
            return raw
        }
    }

    private fun extractOpenAiMessageText(messageObj: JSONObject): String {
        if (!messageObj.has("content") || messageObj.isNull("content")) return ""
        return when (val content = messageObj.get("content")) {
            is String -> content.trim()
            is JSONArray -> (0 until content.length())
                .mapNotNull { content.optJSONObject(it)?.optString("text") }
                .joinToString("\n")
                .trim()
            else -> content.toString().trim()
        }
    }

    private fun parseOpenAiArgs(raw: Any?): JSONObject {
        return when (raw) {
            is JSONObject -> raw
            is String -> runCatching {
                val trimmed = raw.trim()
                if (trimmed.startsWith("{")) JSONObject(trimmed) else JSONObject()
            }.getOrDefault(JSONObject())
            else -> JSONObject()
        }
    }

    private suspend fun callGeminiWithTools(
        baseUrl: String,
        profile: AiProfile,
        systemPrompt: String,
        userPrompt: String,
        imageBase64: String?,
        toolExecutor: (suspend (AgentDecision) -> ToolExecutionResult)?
    ): ToolTurnOutcome {
        val model = profile.modelId.ifBlank { profile.provider.defaultModel }.removePrefix("models/")
        val url = "$baseUrl/models/$model:generateContent"
        val toolsPayload = AuraToolCatalog.buildGeminiRestToolsPayload()
        val systemInstructionObj = JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("text", systemPrompt))
        )

        val initialUserParts = JSONArray().apply {
            if (imageBase64 != null) {
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", imageBase64)
                    )
                )
            }
            put(JSONObject().put("text", userPrompt))
        }

        // Maintain full multi-turn conversation history (`user` -> `model` -> `user` functionResponse).
        val contents = JSONArray().apply {
            put(JSONObject().put("role", "user").put("parts", initialUserParts))
        }

        if (BuildConfig.DEBUG) {
            AuraToolCatalog.logChunked(
                Log.DEBUG,
                "[GeminiREST] Outgoing tools payload (${AuraToolCatalog.toolNames.size} tools)",
                toolsPayload.toString()
            )
        } else {
            Log.d(
                GEMINI_TOOLS_LOG_TAG,
                "[GeminiREST] Outgoing tools (${AuraToolCatalog.toolNames.size}): ${AuraToolCatalog.toolNames.joinToString(", ")}"
            )
        }

        var alreadyExecutedMutating = false
        var lastDecision: AgentDecision? = null
        var lastExecutionResult: ToolExecutionResult? = null
        var finalModelReply = ""
        val traces = mutableListOf<ToolCallTrace>()

        for (round in 1..MAX_TOOL_ROUNDS) {
            val callingMode = if (round == 1 && toolExecutor != null) "ANY" else "AUTO"
            val bodyJson = JSONObject().apply {
                put("systemInstruction", systemInstructionObj)
                put("contents", contents)
                // Always pass `tools` on EVERY generateContent request, not just the first turn.
                put("tools", toolsPayload)
                put(
                    "toolConfig",
                    JSONObject().put(
                        "functionCallingConfig",
                        JSONObject().put("mode", callingMode)
                    )
                )
                put(
                    "generationConfig",
                    JSONObject().put("temperature", 0.25)
                    // Omit responseMimeType=application/json while using native function declarations.
                )
            }

            val rolesSummary = (0 until contents.length())
                .joinToString(" -> ") { contents.optJSONObject(it)?.optString("role", "?") ?: "?" }
            Log.d(
                GEMINI_TOOLS_LOG_TAG,
                "[GeminiREST] Round $round POST $url (model=$model, mode=$callingMode, history=[$rolesSummary], toolsCount=${AuraToolCatalog.toolNames.size})"
            )

            val rawResponse = try {
                executeGeminiRestPost(url, profile.apiKey.trim(), bodyJson)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(GEMINI_TOOLS_LOG_TAG, "[GeminiREST] Round $round request failed: ${e.message}", e)
                if (round > 1 && lastDecision != null) {
                    // Preserve the already-executed UI action instead of crashing the step on follow-up failure.
                    break
                }
                throw e
            }

            val obj = JSONObject(rawResponse)
            val candidates = obj.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                val blockReason = obj.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                AuraToolCatalog.logChunked(Log.ERROR, "[GeminiREST] No candidates returned", rawResponse)
                if (round > 1 && lastDecision != null) break
                throw IllegalStateException(
                    if (blockReason.isNotBlank()) "Gemini blocked request: $blockReason"
                    else "Gemini returned no candidates"
                )
            }

            val candidate = candidates.getJSONObject(0)
            val finishReason = candidate.optString("finishReason", "")
            val modelContent = candidate.optJSONObject("content")
            val parts = modelContent?.optJSONArray("parts") ?: JSONArray()

            // Collect all functionCall parts and plain text parts from this turn.
            val functionCalls = mutableListOf<JSONObject>()
            val hasThoughtSignatureList = mutableListOf<Boolean>()
            val textBuilder = StringBuilder()

            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.has("functionCall") && !part.isNull("functionCall")) {
                    val fc = part.optJSONObject("functionCall")
                    if (fc != null) {
                        functionCalls.add(fc)
                        hasThoughtSignatureList.add(part.optString("thoughtSignature").isNotBlank())
                    }
                } else if (part.has("text") && !part.isNull("text")) {
                    val isThought = part.optBoolean("thought", false)
                    if (!isThought) {
                        textBuilder.append(part.optString("text"))
                    }
                }
            }

            val textReply = textBuilder.toString().trim()
            Log.d(
                GEMINI_TOOLS_LOG_TAG,
                "[GeminiREST] Round $round response: finishReason=$finishReason, parts=${parts.length()}, functionCalls=${functionCalls.size}, textLen=${textReply.length}"
            )

            if (functionCalls.isEmpty()) {
                finalModelReply = textReply
                if (lastDecision != null) {
                    Log.d(
                        GEMINI_TOOLS_LOG_TAG,
                        "[GeminiREST] Round $round final reply after tool execution: ${textReply.take(260)}"
                    )
                    return ToolTurnOutcome(
                        decision = lastDecision,
                        executedViaTool = toolExecutor != null,
                        executionResult = lastExecutionResult,
                        modelFinalReply = finalModelReply,
                        traces = traces.toList()
                    )
                }

                // Model returned plain text on round 1 despite tools being declared.
                Log.w(
                    GEMINI_TOOLS_LOG_TAG,
                    "[GeminiREST] Model returned text instead of functionCall on round 1: ${textReply.take(260)}"
                )
                val fallbackDecision = runCatching { parseDecision(textReply) }
                    .getOrElse {
                        AgentDecision(
                            thought = textReply.ifBlank { "Gemini returned no functionCall or valid JSON." },
                            action = AgentActionType.WAIT,
                            durationMs = 600L
                        )
                    }
                if (toolExecutor != null) {
                    val execResult = toolExecutor(fallbackDecision)
                    Log.d(
                        GEMINI_TOOLS_LOG_TAG,
                        "[GeminiREST] Text-fallback handler executed ${fallbackDecision.action.name}: ok=${execResult.ok}, status=${execResult.status}"
                    )
                    traces.add(
                        ToolCallTrace(
                            toolName = fallbackDecision.action.name.lowercase(),
                            callId = null,
                            argsSummary = "(text-fallback)",
                            handlerStatus = execResult.status,
                            modelReply = textReply,
                            usedNativeToolCall = false
                        )
                    )
                    return ToolTurnOutcome(
                        decision = fallbackDecision,
                        executedViaTool = true,
                        executionResult = execResult,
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

            // If no executor was attached, parse and return the first requested tool call.
            if (toolExecutor == null) {
                val fc = functionCalls.first()
                val fnName = fc.optString("name", "wait")
                val fnId = fc.optString("id").takeIf { it.isNotBlank() }
                val fnArgs = parseSafeArgsObject(fc)
                Log.d(
                    GEMINI_TOOLS_LOG_TAG,
                    "[GeminiREST] Parsed functionCall: name=$fnName, id=${fnId ?: "none"}, thoughtSig=${hasThoughtSignatureList.first()}, args=${AuraToolCatalog.summarizeArgs(fnArgs, fnName)}"
                )
                return ToolTurnOutcome(
                    decision = AuraToolCatalog.parseDecisionFromToolArgs(fnName, fnArgs),
                    executedViaTool = false,
                    traces = listOf(
                        ToolCallTrace(
                            toolName = fnName,
                            callId = fnId,
                            argsSummary = AuraToolCatalog.summarizeArgs(fnArgs, fnName),
                            handlerStatus = "Parsed (no executor)",
                            usedNativeToolCall = true
                        )
                    )
                )
            }

            // Echo the EXACT original model content block (preserving thoughtSignature) into history.
            if (modelContent != null) {
                if (!modelContent.has("role") || modelContent.optString("role").isBlank()) {
                    modelContent.put("role", "model")
                }
                contents.put(modelContent)
            }

            // Execute each requested function call and build matching functionResponse parts.
            val functionResponseParts = JSONArray()
            functionCalls.forEachIndexed { idx, fc ->
                val fnName = fc.optString("name").trim()
                val fnId = fc.optString("id").takeIf { it.isNotBlank() }
                val fnArgs = parseSafeArgsObject(fc)
                val hasThoughtSig = hasThoughtSignatureList.getOrElse(idx) { false }

                Log.d(
                    GEMINI_TOOLS_LOG_TAG,
                    "[GeminiREST] Incoming functionCall: name=$fnName, id=${fnId ?: "none"}, thoughtSig=$hasThoughtSig, args=${AuraToolCatalog.summarizeArgs(fnArgs, fnName)}"
                )

                val execResult = if (fnName.isBlank()) {
                    ToolExecutionResult(ok = false, status = "Error", message = "Empty function name in functionCall.")
                } else {
                    val decision = AuraToolCatalog.parseDecisionFromToolArgs(fnName, fnArgs)
                    val isMutating = AuraToolCatalog.isMutatingAction(fnName)
                    if (alreadyExecutedMutating && isMutating) {
                        ToolExecutionResult(
                            ok = false,
                            status = "Deferred",
                            message = "A screen action already ran this step. Summarize the result (or call report_bug/done) so the next step gets a fresh screenshot."
                        )
                    } else {
                        val realResult = toolExecutor(decision)
                        if (isMutating) alreadyExecutedMutating = true
                        lastDecision = decision
                        lastExecutionResult = realResult
                        realResult
                    }
                }

                Log.d(
                    GEMINI_TOOLS_LOG_TAG,
                    "[GeminiREST] Handler output for $fnName: ok=${execResult.ok}, status=${execResult.status}, uiChanged=${execResult.uiChanged}, msg=${ObservationRedactor.redact(execResult.message).take(200)}"
                )

                val responseObj = JSONObject().apply {
                    put("name", fnName)
                    if (fnId != null) {
                        put("id", fnId)
                    }
                    put("response", AuraToolCatalog.toRestResponseObject(execResult))
                }
                functionResponseParts.put(JSONObject().put("functionResponse", responseObj))
                traces.add(
                    ToolCallTrace(
                        toolName = fnName,
                        callId = fnId,
                        argsSummary = AuraToolCatalog.summarizeArgs(fnArgs, fnName),
                        handlerStatus = execResult.status,
                        usedNativeToolCall = true
                    )
                )
            }

            // Append functionResponse turn inside conversation history using role="user".
            contents.put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", functionResponseParts)
            )
            Log.d(
                GEMINI_TOOLS_LOG_TAG,
                "[GeminiREST] Appended functionResponse turn (${functionResponseParts.length()} part(s)): ${functionResponseParts.toString().take(360)}"
            )
        }

        val finalDecision = lastDecision
            ?: throw IllegalStateException("Gemini finished tool rounds without returning a valid action.")
        return ToolTurnOutcome(
            decision = finalDecision,
            executedViaTool = true,
            executionResult = lastExecutionResult,
            modelFinalReply = finalModelReply,
            traces = traces.toList()
        )
    }

    private fun executeGeminiRestPost(url: String, apiKey: String, bodyJson: JSONObject): String {
        val request = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .addHeader("x-goog-api-key", apiKey)
            .post(bodyJson.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                AuraToolCatalog.logChunked(
                    Log.ERROR,
                    "[GeminiREST] HTTP ${response.code} error response",
                    raw.ifBlank { "(empty body)" }
                )
                throw AiHttpException(
                    statusCode = response.code,
                    providerName = "Google AI Studio (Gemini)",
                    message = "Gemini HTTP ${response.code}: ${extractErrorMessage(raw)}"
                )
            }
            return raw
        }
    }

    private fun parseSafeArgsObject(functionCall: JSONObject): JSONObject {
        val directObj = functionCall.optJSONObject("args")
        if (directObj != null) return directObj
        val rawStr = functionCall.optString("args", "").trim()
        if (rawStr.startsWith("{")) {
            return runCatching { JSONObject(rawStr) }.getOrElse { JSONObject() }
        }
        return JSONObject()
    }

    private suspend fun callAnthropicWithTools(
        baseUrl: String,
        profile: AiProfile,
        systemPrompt: String,
        userPrompt: String,
        imageBase64: String?,
        toolExecutor: (suspend (AgentDecision) -> ToolExecutionResult)?
    ): ToolTurnOutcome {
        val url = if (baseUrl.endsWith("/messages")) cleanUrl(baseUrl) else "${cleanUrl(baseUrl)}/messages"
        val model = profile.modelId.ifBlank { profile.provider.defaultModel }
        val toolsPayload = AuraToolCatalog.buildAnthropicToolsPayload()

        val initialContent = JSONArray().apply {
            if (imageBase64 != null) {
                put(
                    JSONObject()
                        .put("type", "image")
                        .put(
                            "source",
                            JSONObject()
                                .put("type", "base64")
                                .put("media_type", "image/jpeg")
                                .put("data", imageBase64)
                        )
                )
            }
            put(JSONObject().put("type", "text").put("text", userPrompt))
        }

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "user").put("content", initialContent))
        }

        var alreadyExecutedMutating = false
        var lastDecision: AgentDecision? = null
        var lastExecutionResult: ToolExecutionResult? = null
        var finalModelReply = ""
        val traces = mutableListOf<ToolCallTrace>()

        for (round in 1..MAX_TOOL_ROUNDS) {
            val bodyJson = JSONObject().apply {
                put("model", model)
                put("max_tokens", 1024)
                put("temperature", 0.25)
                put("system", systemPrompt)
                put("tools", toolsPayload)
                put("messages", messages)
            }

            val raw = executeAnthropicPost(url, profile.apiKey.trim(), bodyJson)
            val obj = JSONObject(raw)
            val contentArr = obj.optJSONArray("content") ?: JSONArray()

            val textBuilder = StringBuilder()
            val toolUses = mutableListOf<JSONObject>()
            for (i in 0 until contentArr.length()) {
                val block = contentArr.optJSONObject(i) ?: continue
                when (block.optString("type")) {
                    "text" -> textBuilder.append(block.optString("text"))
                    "tool_use" -> toolUses.add(block)
                }
            }

            val replyText = textBuilder.toString().trim()
            if (toolUses.isEmpty()) {
                finalModelReply = replyText
                if (lastDecision != null) {
                    return ToolTurnOutcome(
                        decision = lastDecision,
                        executedViaTool = toolExecutor != null,
                        executionResult = lastExecutionResult,
                        modelFinalReply = finalModelReply,
                        traces = traces.toList()
                    )
                }
                val fallbackDecision = runCatching { parseDecision(replyText) }.getOrElse {
                    AgentDecision(
                        thought = replyText.ifBlank { "Anthropic returned no tool_use block." },
                        action = AgentActionType.WAIT,
                        durationMs = 600L
                    )
                }
                if (toolExecutor != null) {
                    val res = toolExecutor(fallbackDecision)
                    traces.add(
                        ToolCallTrace(
                            toolName = fallbackDecision.action.name.lowercase(),
                            callId = null,
                            argsSummary = "(text-fallback)",
                            handlerStatus = res.status,
                            modelReply = replyText,
                            usedNativeToolCall = false
                        )
                    )
                    return ToolTurnOutcome(
                        decision = fallbackDecision,
                        executedViaTool = true,
                        executionResult = res,
                        modelFinalReply = replyText,
                        traces = traces.toList()
                    )
                }
                return ToolTurnOutcome(
                    decision = fallbackDecision,
                    executedViaTool = false,
                    modelFinalReply = replyText,
                    traces = traces.toList()
                )
            }

            if (toolExecutor == null) {
                val first = toolUses.first()
                val fnName = first.optString("name", "wait")
                val callId = first.optString("id").takeIf { it.isNotBlank() }
                val argsObj = first.optJSONObject("input") ?: JSONObject()
                return ToolTurnOutcome(
                    decision = AuraToolCatalog.parseDecisionFromToolArgs(fnName, argsObj),
                    executedViaTool = false,
                    traces = listOf(
                        ToolCallTrace(
                            toolName = fnName,
                            callId = callId,
                            argsSummary = AuraToolCatalog.summarizeArgs(argsObj, fnName),
                            handlerStatus = "Parsed (no executor)",
                            usedNativeToolCall = true
                        )
                    )
                )
            }

            // Append assistant's tool_use message block verbatim
            messages.put(JSONObject().put("role", "assistant").put("content", contentArr))

            val toolResultBlocks = JSONArray()
            for (tu in toolUses) {
                val callId = tu.optString("id", "tool_${round}_${toolResultBlocks.length()}")
                val fnName = tu.optString("name").trim()
                val argsObj = tu.optJSONObject("input") ?: JSONObject()

                Log.d(
                    GEMINI_TOOLS_LOG_TAG,
                    "[Anthropic] Incoming tool_use: name=$fnName, id=$callId, args=${AuraToolCatalog.summarizeArgs(argsObj, fnName)}"
                )

                val execResult = if (fnName.isBlank()) {
                    ToolExecutionResult(ok = false, status = "Error", message = "Empty tool name.")
                } else {
                    val decision = AuraToolCatalog.parseDecisionFromToolArgs(fnName, argsObj)
                    val isMutating = AuraToolCatalog.isMutatingAction(fnName)
                    if (alreadyExecutedMutating && isMutating) {
                        ToolExecutionResult(
                            ok = false,
                            status = "Deferred",
                            message = "A screen action already ran this step. Summarize result or call report_bug/done."
                        )
                    } else {
                        val realResult = toolExecutor(decision)
                        if (isMutating) alreadyExecutedMutating = true
                        lastDecision = decision
                        lastExecutionResult = realResult
                        realResult
                    }
                }

                toolResultBlocks.put(
                    JSONObject()
                        .put("type", "tool_result")
                        .put("tool_use_id", callId)
                        .put("content", AuraToolCatalog.toRestResponseObject(execResult).toString())
                )
                traces.add(
                    ToolCallTrace(
                        toolName = fnName,
                        callId = callId,
                        argsSummary = AuraToolCatalog.summarizeArgs(argsObj, fnName),
                        handlerStatus = execResult.status,
                        usedNativeToolCall = true
                    )
                )
            }
            messages.put(JSONObject().put("role", "user").put("content", toolResultBlocks))
        }

        val finalDecision = lastDecision
            ?: throw IllegalStateException("Anthropic finished tool rounds without returning an action.")
        return ToolTurnOutcome(
            decision = finalDecision,
            executedViaTool = true,
            executionResult = lastExecutionResult,
            modelFinalReply = finalModelReply,
            traces = traces.toList()
        )
    }

    private fun executeAnthropicPost(url: String, apiKey: String, bodyJson: JSONObject): String {
        val request = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .addHeader("x-api-key", apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .post(bodyJson.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw AiHttpException(
                    statusCode = response.code,
                    providerName = "Anthropic Claude",
                    message = "Anthropic HTTP ${response.code}: ${extractErrorMessage(raw)}"
                )
            }
            return raw
        }
    }

    private fun cleanUrl(url: String): String = url.trim().trimEnd('/')

    private fun parseDecision(rawText: String): AgentDecision {
        val cleaned = rawText
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        require(start in 0..end) {
            "Model did not return valid JSON: ${cleaned.take(120)}"
        }
        val json = JSONObject(cleaned.substring(start, end + 1))
        val actionName = json.optString("action", "wait")
        return AuraToolCatalog.parseDecisionFromToolArgs(actionName, json)
    }

    private fun extractErrorMessage(raw: String): String {
        val extracted = runCatching {
            val obj = JSONObject(raw)
            obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: raw.take(160)
        }.getOrDefault(raw.take(160))
        return ObservationRedactor.redact(extracted)
    }
}
