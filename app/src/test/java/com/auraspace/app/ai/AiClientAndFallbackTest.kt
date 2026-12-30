package com.auraspace.app.ai

import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.AiProvider
import com.auraspace.app.model.UiNodeSummary
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AiClientAndFallbackTest {

    private var server: HttpServer? = null

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    private fun startMockServer(handler: (path: String, body: String) -> Pair<Int, String>): Int {
        val srv = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        srv.createContext("/") { exchange ->
            val reqBody = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val (code, respBody) = handler(exchange.requestURI.path, reqBody)
            val outBytes = respBody.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(code, outBytes.size.toLong())
            exchange.responseBody.use { it.write(outBytes) }
        }
        srv.start()
        server = srv
        return srv.address.port
    }

    @Test
    fun `gemini native multi-turn passes tools on every turn and sends functionResponse with matching name and id`() = runTest {
        val capturedRequests = CopyOnWriteArrayList<JSONObject>()
        var round = 0
        val port = startMockServer { _, body ->
            val json = JSONObject(body)
            capturedRequests.add(json)
            round++
            val resp = if (round == 1) {
                JSONObject().put(
                    "candidates",
                    JSONArray().put(
                        JSONObject().put(
                            "content",
                            JSONObject()
                                .put("role", "model")
                                .put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("thoughtSignature", "sig_turn_1")
                                            .put(
                                                "functionCall",
                                                JSONObject()
                                                    .put("id", "call_gem_1")
                                                    .put("name", "click_element")
                                                    .put(
                                                        "args",
                                                        JSONObject()
                                                            .put("index", 0)
                                                            .put("label", "Submit")
                                                            .put("thought", "Click submit")
                                                    )
                                            )
                                    )
                                )
                        )
                    )
                )
            } else {
                JSONObject().put(
                    "candidates",
                    JSONArray().put(
                        JSONObject().put(
                            "content",
                            JSONObject()
                                .put("role", "model")
                                .put("parts", JSONArray().put(JSONObject().put("text", "Clicked Submit cleanly.")))
                        )
                    )
                )
            }
            200 to resp.toString()
        }

        val client = AiClient()
        val profile = AiProfile(
            id = "gem_test",
            name = "Gemini Test",
            provider = AiProvider.GEMINI,
            baseUrl = "http://127.0.0.1:$port/v1beta",
            modelId = "gemini-3.8-flash",
            apiKey = "test-gemini-key",
            visionEnabled = false
        )

        var executedCount = 0
        val outcome = client.decideAndExecuteWithTools(
            profile = profile,
            goal = "Click Submit",
            targetName = "Portal",
            stepIndex = 1,
            uiTree = listOf(UiNodeSummary("Submit", "button", 500, 500, "[0,0,100,100]", index = 0)),
            recentHistory = emptyList(),
            screenshotJpeg = null
        ) { decision ->
            executedCount++
            assertEquals(AgentActionType.CLICK_ELEMENT, decision.action)
            ToolExecutionResult(ok = true, status = "Clicked", message = "Clicked Submit")
        }.getOrThrow()

        assertEquals(1, executedCount)
        assertTrue(outcome.executedViaTool)
        assertEquals("Clicked Submit cleanly.", outcome.modelFinalReply)
        assertEquals(2, capturedRequests.size)

        // Both requests MUST include valid tools[] declarations
        assertTrue(capturedRequests[0].has("tools"))
        assertTrue(capturedRequests[1].has("tools"))

        // Second request must carry model functionCall + user functionResponse with matching name & id
        val secondContents = capturedRequests[1].getJSONArray("contents")
        val fnResponseTurn = secondContents.getJSONObject(secondContents.length() - 1)
        assertEquals("user", fnResponseTurn.getString("role"))
        val fnRespPart = fnResponseTurn.getJSONArray("parts").getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("click_element", fnRespPart.getString("name"))
        assertEquals("call_gem_1", fnRespPart.getString("id"))
    }

    @Test
    fun `anthropic multi-turn handles tool_use and sends tool_result with matching tool_use_id`() = runTest {
        val capturedRequests = CopyOnWriteArrayList<JSONObject>()
        var round = 0
        val port = startMockServer { _, body ->
            capturedRequests.add(JSONObject(body))
            round++
            val resp = when (round) {
                1 -> JSONObject().put(
                    "content",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "tool_use")
                            .put("id", "toolu_01")
                            .put("name", "read_page")
                            .put("input", JSONObject().put("thought", "Inspect active page"))
                    )
                )
                2 -> JSONObject().put(
                    "content",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "tool_use")
                            .put("id", "toolu_02")
                            .put("name", "done")
                            .put("input", JSONObject().put("thought", "Page verified"))
                    )
                )
                else -> JSONObject().put(
                    "content",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "text")
                            .put("text", "Completed page inspection and verified done.")
                    )
                )
            }
            200 to resp.toString()
        }

        val adapter = UnifiedAiAdapter(AiClient())
        val profile = AiProfile(
            id = "ant_test",
            name = "Claude Test",
            provider = AiProvider.ANTHROPIC,
            baseUrl = "http://127.0.0.1:$port/v1",
            modelId = "claude-sonnet-4-20250514",
            apiKey = "sk-ant-test-key-1234567890",
            visionEnabled = false
        )

        val response = adapter.sendAIRequest(
            UnifiedAiRequest(
                provider = AiProvider.ANTHROPIC,
                profile = profile,
                goal = "Read and finish",
                targetName = "Portal",
                stepIndex = 1,
                uiTree = emptyList(),
                recentHistory = emptyList(),
                screenshotJpeg = null,
                toolExecutor = { d ->
                    ToolExecutionResult(ok = true, status = d.action.name, message = "Executed ${d.action.name}")
                }
            )
        ).getOrThrow()

        assertEquals(AgentActionType.DONE, response.outcome.decision.action)
        assertEquals("Completed page inspection and verified done.", response.outcome.modelFinalReply)
        assertEquals(3, capturedRequests.size)
        assertTrue(capturedRequests[0].has("tools"))
        assertTrue(capturedRequests[1].has("tools"))
        assertTrue(capturedRequests[2].has("tools"))
        val secondMessages = capturedRequests[1].getJSONArray("messages")
        val userToolResultMsg = secondMessages.getJSONObject(secondMessages.length() - 1)
        assertEquals("user", userToolResultMsg.getString("role"))
        val toolResultBlock = userToolResultMsg.getJSONArray("content").getJSONObject(0)
        assertEquals("tool_result", toolResultBlock.getString("type"))
        assertEquals("toolu_01", toolResultBlock.getString("tool_use_id"))
    }

    @Test
    fun `unified adapter automatically falls back on HTTP 429 rate limit to secondary free provider`() = runTest {
        val port = startMockServer { path, _ ->
            if (path.contains("primary-model") || path.startsWith("/p1")) {
                429 to """{"error":{"message":"Rate limit exceeded"}}"""
            } else {
                200 to JSONObject()
                    .put(
                        "choices",
                        JSONArray().put(
                            JSONObject().put(
                                "message",
                                JSONObject().put(
                                    "tool_calls",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("id", "call_fb_1")
                                            .put("type", "function")
                                            .put(
                                                "function",
                                                JSONObject()
                                                    .put("name", "done")
                                                    .put("arguments", """{"thought":"Fallback succeeded"}""")
                                            )
                                    )
                                )
                            )
                        )
                    )
                    .toString()
            }
        }

        val adapter = UnifiedAiAdapter(AiClient())
        val primary = AiProfile(
            id = "groq_1",
            name = "Groq Primary",
            provider = AiProvider.GROQ_DEEPSEEK,
            baseUrl = "http://127.0.0.1:$port/p1",
            modelId = "llama-4-scout",
            apiKey = "gsk_test1234567890abcdef",
            visionEnabled = false
        )
        val fallback = AiProfile(
            id = "or_2",
            name = "OpenRouter Fallback",
            provider = AiProvider.OPENROUTER_FREE,
            baseUrl = "http://127.0.0.1:$port/p2",
            modelId = "openrouter/free",
            apiKey = "sk-or-v1-test1234567890abcdef",
            visionEnabled = false,
            fallbackEnabled = true
        )

        val result = adapter.sendAIRequest(
            UnifiedAiRequest(
                provider = primary.provider,
                profile = primary,
                goal = "Verify fallback",
                targetName = "Demo",
                stepIndex = 1,
                uiTree = emptyList(),
                recentHistory = emptyList(),
                screenshotJpeg = null,
                fallbackProfiles = listOf(fallback),
                autoFallbackEnabled = true,
                toolExecutor = { ToolExecutionResult(ok = true, status = "Done", message = "Done") }
            )
        ).getOrThrow()

        assertTrue(result.fallbackUsed)
        assertEquals("or_2", result.answeredByProfile.id)
        assertEquals(AgentActionType.DONE, result.outcome.decision.action)
    }

    @Test
    fun `gemini rest testProviderConnection raises maxOutputTokens and skips thought parts`() = runTest {
        val capturedBodies = CopyOnWriteArrayList<JSONObject>()
        val port = startMockServer { _, body ->
            capturedBodies.add(JSONObject(body))
            val resp = JSONObject().put(
                "candidates",
                JSONArray().put(
                    JSONObject().put(
                        "content",
                        JSONObject()
                            .put("role", "model")
                            .put(
                                "parts",
                                JSONArray()
                                    .put(JSONObject().put("thought", true).put("text", "internal reasoning"))
                                    .put(JSONObject().put("text", "OK"))
                            )
                    )
                )
            )
            200 to resp.toString()
        }

        val client = AiClient()
        val profile = AiProfile(
            id = "gem_ping",
            name = "Google AI Studio Ping",
            provider = AiProvider.GEMINI,
            baseUrl = "http://127.0.0.1:$port/v1beta",
            modelId = "gemini-3.8-flash",
            apiKey = "test-gemini-key"
        )

        val res = client.testProviderConnection(profile)
        assertTrue(res.ok)
        assertTrue(res.message.contains("OK"))
        assertEquals(1, capturedBodies.size)
        val maxTokens = capturedBodies[0].getJSONObject("generationConfig").getInt("maxOutputTokens")
        assertTrue("maxOutputTokens must be >= 256 for thinking models, got $maxTokens", maxTokens >= 256)
    }
}
