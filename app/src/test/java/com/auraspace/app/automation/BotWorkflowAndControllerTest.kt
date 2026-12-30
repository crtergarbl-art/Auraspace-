package com.auraspace.app.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.auraspace.app.agent.AgentOrchestrator
import com.auraspace.app.agent.AutonomousRunState
import com.auraspace.app.agent.ControllerCoordinator
import com.auraspace.app.agent.LeaseAcquireResult
import com.auraspace.app.data.ScreenshotVaultManager
import com.auraspace.app.data.SpacePreferences
import com.auraspace.app.mcp.ControllerBridgeDelegate
import com.auraspace.app.mcp.LocalMcpServer
import com.auraspace.app.mcp.WebSocketCodec
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentRunState
import com.auraspace.app.model.BotWorkflow
import com.auraspace.app.model.ConditionType
import com.auraspace.app.model.ControllerType
import com.auraspace.app.model.ExecutionBudget
import com.auraspace.app.model.ExecutionMode
import com.auraspace.app.model.LoopType
import com.auraspace.app.model.QueuedTask
import com.auraspace.app.model.QueuedTaskStatus
import com.auraspace.app.model.RetryPolicy
import com.auraspace.app.model.SandboxMode
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import com.auraspace.app.model.TriggerType
import com.auraspace.app.model.WorkflowCondition
import com.auraspace.app.model.WorkflowNode
import com.auraspace.app.model.WorkflowTrigger
import com.auraspace.app.sandbox.ShizukuSandboxManager
import com.auraspace.app.sandbox.WebSandboxManager
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BotWorkflowAndControllerTest {

    @Test
    fun `bot only workflow executes variables conditions and loops with zero AI tokens`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webSandbox = WebSandboxManager(context)
        val shizukuSandbox = ShizukuSandboxManager(context)
        val site = SpaceItem(id = "portal", name = "Portal", type = SpaceItemType.WEB_APP, target = "https://portal.example.com")
        val engine = BotWorkflowEngine(context, webSandbox, shizukuSandbox) { listOf(site) }

        val workflow = BotWorkflow(
            id = "wf_zero_tok",
            name = "Deterministic Bot",
            targetQuery = "Portal",
            mode = ExecutionMode.BOT_ONLY,
            variables = mapOf("env" to "prod", "items" to "alpha,beta,gamma"),
            steps = listOf(
                WorkflowNode.SetVariableStep(label = "Tag env", name = "tag", value = "run_{{env}}"),
                WorkflowNode.IfConditionStep(
                    label = "Check prod",
                    condition = WorkflowCondition(type = ConditionType.VAR_EQUALS, variableName = "env", expected = "prod"),
                    thenSteps = listOf(WorkflowNode.SetVariableStep(label = "Branch", name = "branch", value = "then_ok")),
                    elseSteps = listOf(WorkflowNode.SetVariableStep(label = "Branch", name = "branch", value = "else_bad"))
                ),
                WorkflowNode.LoopStep(
                    label = "For each item",
                    loopType = LoopType.FOR_EACH,
                    maxIterations = 5,
                    itemsCsvOrVar = "{{items}}",
                    itemVar = "cur",
                    body = listOf(
                        WorkflowNode.SetVariableStep(label = "Remember last", name = "lastItem", value = "{{cur}}")
                    )
                )
            ),
            retryPolicy = RetryPolicy(maxRetries = 1, retryDelayMs = 100L),
            budget = ExecutionBudget(maxSteps = 20, maxDurationSeconds = 120L)
        )

        val runState = AutonomousRunState(site, SandboxMode.WEB_SANDBOX, webSandbox).apply {
            executionMode = ExecutionMode.BOT_ONLY
        }
        var aiInvoked = false
        val outcome = engine.executeWorkflow(
            workflow = workflow,
            runState = runState,
            budget = workflow.budget,
            startedAtMs = System.currentTimeMillis(),
            isPausedProvider = { false },
            onPausedWait = {},
            onStepLogged = { _, _, _, _ -> },
            onCheckpointSave = { _, _, _ -> },
            onAiRecovery = { _, _, _ ->
                aiInvoked = true
                AiRecoveryResult(recovered = true, summary = "should not run", tokensUsed = 100)
            }
        )

        assertFalse(aiInvoked)
        assertEquals(0, outcome.tokensUsed)
        assertEquals(AgentRunState.COMPLETED, outcome.finalState)
        assertTrue(outcome.goalAchieved)
        assertEquals("run_prod", runState.variables["tag"])
        assertEquals("then_ok", runState.variables["branch"])
        assertEquals("gamma", runState.variables["lastItem"])
    }

    @Test
    fun `hybrid workflow invokes AI recovery hook and tracks token usage`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webSandbox = WebSandboxManager(context)
        val shizukuSandbox = ShizukuSandboxManager(context)
        val site = SpaceItem(id = "portal", name = "Portal", type = SpaceItemType.WEB_APP, target = "https://portal.example.com")
        val engine = BotWorkflowEngine(context, webSandbox, shizukuSandbox) { listOf(site) }

        val workflow = BotWorkflow(
            id = "wf_hybrid",
            name = "Hybrid Recovery Flow",
            targetQuery = "Portal",
            mode = ExecutionMode.HYBRID_BOT_AI,
            steps = listOf(
                WorkflowNode.SetVariableStep(label = "Prep", name = "order", value = "ORD-7"),
                WorkflowNode.AiFallbackStep(label = "Resolve modal", goalPrompt = "Handle popup for {{order}}", maxAiSteps = 3)
            ),
            budget = ExecutionBudget(maxSteps = 15, maxDurationSeconds = 120L)
        )

        val runState = AutonomousRunState(site, SandboxMode.WEB_SANDBOX, webSandbox).apply {
            executionMode = ExecutionMode.HYBRID_BOT_AI
        }
        var capturedGoal = ""
        val outcome = engine.executeWorkflow(
            workflow = workflow,
            runState = runState,
            budget = workflow.budget,
            startedAtMs = System.currentTimeMillis(),
            isPausedProvider = { false },
            onPausedWait = {},
            onStepLogged = { _, _, _, _ -> },
            onCheckpointSave = { _, _, _ -> },
            onAiRecovery = { goal, _, _ ->
                capturedGoal = goal
                AiRecoveryResult(recovered = true, summary = "Closed modal", tokensUsed = 120, costUsd = 0.0005f, stepsConsumed = 1)
            }
        )

        assertEquals("Handle popup for ORD-7", capturedGoal)
        assertEquals(AgentRunState.COMPLETED, outcome.finalState)
        assertTrue(outcome.goalAchieved)
        assertEquals(120, outcome.tokensUsed)
    }

    @Test
    fun `workflows and task queue persist cleanly and survive JSON roundtrip`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SpacePreferences(context)

        val wf = BotWorkflow(
            id = "wf_rt_1",
            name = "Roundtrip Flow",
            targetQuery = "Portal",
            mode = ExecutionMode.BOT_ONLY,
            steps = listOf(
                WorkflowNode.ActionStep(label = "Scroll", action = AgentActionType.SMART_SCROLL, direction = "down"),
                WorkflowNode.ExtractTextStep(label = "Read title", targetVar = "pageTitle", source = "title")
            ),
            triggers = listOf(WorkflowTrigger(type = TriggerType.WEBHOOK_EVENT, eventName = "order_created")),
            budget = ExecutionBudget(maxSteps = 45, maxDurationSeconds = 720L)
        )
        prefs.saveWorkflows(listOf(wf))
        val loadedWf = prefs.loadWorkflows().firstOrNull { it.id == "wf_rt_1" }
        assertNotNull(loadedWf)
        assertEquals(720L, loadedWf!!.budget.maxDurationSeconds)
        assertEquals(2, loadedWf.steps.size)
        assertEquals("order_created", loadedWf.triggers.first().eventName)

        val task = QueuedTask(
            id = "q_rt_1",
            controllerId = "py_bot_1",
            controllerType = ControllerType.PYTHON_BOT,
            mode = ExecutionMode.BOT_ONLY,
            targetQuery = "Portal",
            workflowId = "wf_rt_1",
            variables = mapOf("k" to "v"),
            budget = ExecutionBudget(maxSteps = 30, maxDurationSeconds = 300L),
            status = QueuedTaskStatus.QUEUED
        )
        prefs.saveTaskQueue(listOf(task))
        val loadedTask = prefs.loadTaskQueue().firstOrNull { it.id == "q_rt_1" }
        assertNotNull(loadedTask)
        assertEquals(ControllerType.PYTHON_BOT, loadedTask!!.controllerType)
        assertEquals("v", loadedTask.variables["k"])
        assertEquals(300L, loadedTask.budget.maxDurationSeconds)
    }

    @Test
    fun `controller coordinator enforces exclusive leases and allows clean handoff`() {
        val coord = ControllerCoordinator()
        val acq1 = coord.acquireLease("bot_a", ControllerType.PYTHON_BOT, "sess_1", ttlMs = 30_000L)
        assertTrue(acq1 is LeaseAcquireResult.Acquired)

        val conflict = coord.acquireLease("bot_b", ControllerType.JS_BOT, "sess_1", ttlMs = 30_000L)
        assertTrue(conflict is LeaseAcquireResult.Conflict)

        assertTrue(coord.verifyMutationAllowed("bot_a").first)
        assertFalse(coord.verifyMutationAllowed("bot_b").first)
        assertFalse(coord.releaseLease("bot_b"))
        assertTrue(coord.releaseLease("bot_a"))
        assertTrue(coord.verifyMutationAllowed("bot_b").first)
    }

    @Test
    fun `webhook event triggers matching workflow and queues task`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SpacePreferences(context)
        val vault = ScreenshotVaultManager(context)
        val webSandbox = WebSandboxManager(context)
        val shizukuSandbox = ShizukuSandboxManager(context)

        val wf = BotWorkflow(
            id = "wf_hook",
            name = "Hook Flow",
            targetQuery = "Portal",
            mode = ExecutionMode.BOT_ONLY,
            triggers = listOf(WorkflowTrigger(type = TriggerType.WEBHOOK_EVENT, eventName = "invoice_ready"))
        )
        prefs.saveWorkflows(listOf(wf))
        prefs.saveSpaceItems(emptyList())
        prefs.saveTaskQueue(emptyList())

        val orchestrator = AgentOrchestrator(context, prefs, vault, webSandbox, shizukuSandbox)
        try {
            val res = orchestrator.dispatchExternalEvent("invoice_ready", JSONObject().put("invoiceId", "INV-99"))
            assertTrue(res.optBoolean("ok"))
            assertEquals(1, res.optInt("triggeredWorkflows"))
            assertEquals(1, res.getJSONArray("queuedTaskIds").length())
        } finally {
            orchestrator.shutdown()
        }
    }

    @Test
    fun `unified server serves MCP 2025-03-26 REST WebSocket and enforces 429 rate limiting`() {
        val token = "ctrl_secret_token_999"
        val coordinator = ControllerCoordinator()
        val delegate = object : ControllerBridgeDelegate {
            override fun listRegisteredAppsJson(): JSONArray = JSONArray().put(
                JSONObject().put("id", "w1").put("name", "Portal").put("type", "WEB_APP").put("target", "https://portal.example.com")
            )
            override fun getStatusJson(): JSONObject = JSONObject().put("ok", true).put("runState", "IDLE")
            override fun startTask(targetQuery: String, goal: String, maxSteps: Int): JSONObject = JSONObject().put("ok", true)
            override suspend fun executeToolCall(toolName: String, args: JSONObject): JSONObject = JSONObject().put("ok", true)
            override fun getMachineReadableDocsJson(): JSONObject = JSONObject().put("version", "1.0").put("tools", JSONArray())
            override fun getFullStateJson(sessionId: String?): JSONObject = JSONObject().put("ok", true).put("runState", "IDLE")
            override suspend fun captureScreenshotBase64Json(): JSONObject = JSONObject().put("ok", false)
            override fun startControlledTask(
                targetQuery: String,
                goal: String,
                mode: ExecutionMode,
                budget: ExecutionBudget,
                workflowId: String,
                variables: Map<String, String>,
                controllerId: String,
                controllerType: String,
                enqueueOnly: Boolean
            ): JSONObject = JSONObject().put("ok", true)
            override suspend fun executeControlledCommand(
                controllerId: String,
                controllerType: String,
                toolName: String,
                args: JSONObject
            ): JSONObject = JSONObject().put("ok", true).put("tool", toolName)
            override fun listWorkflowsJson(): JSONArray = JSONArray()
            override fun saveWorkflowJson(workflowJson: JSONObject): JSONObject = JSONObject().put("ok", true)
            override fun deleteWorkflowJson(workflowId: String): JSONObject = JSONObject().put("ok", true)
            override fun runWorkflowNow(
                workflowId: String,
                controllerId: String,
                controllerType: String,
                variablesOverride: Map<String, String>
            ): JSONObject = JSONObject().put("ok", true)
            override fun listQueueJson(): JSONArray = JSONArray()
            override fun enqueueTaskJson(taskJson: JSONObject): JSONObject = JSONObject().put("ok", true)
            override fun cancelQueuedOrActiveTask(taskOrSessionId: String, controllerId: String): JSONObject = JSONObject().put("ok", true)
            override fun pauseControlledSession(sessionId: String?, controllerId: String): JSONObject = JSONObject().put("ok", true)
            override fun resumeControlledSession(sessionId: String?, controllerId: String): JSONObject = JSONObject().put("ok", true)
            override fun cancelControlledSession(sessionId: String?, controllerId: String): JSONObject = JSONObject().put("ok", true)
            override fun modifyControlledSession(sessionId: String?, patchJson: JSONObject, controllerId: String): JSONObject = JSONObject().put("ok", true)
            override fun acquireControllerLease(controllerId: String, controllerType: String, sessionId: String, ttlMs: Long): JSONObject {
                return when (val r = coordinator.acquireLease(controllerId, ControllerType.fromRaw(controllerType), sessionId, ttlMs)) {
                    is LeaseAcquireResult.Acquired -> JSONObject().put("ok", true).put("lease", r.lease.toJson())
                    is LeaseAcquireResult.Conflict -> JSONObject().put("ok", false).put("error", "conflict")
                }
            }
            override fun releaseControllerLease(controllerId: String): JSONObject = JSONObject().put("ok", coordinator.releaseLease(controllerId))
            override fun getControllerLeaseJson(): JSONObject = JSONObject().put("ok", true)
            override fun dispatchExternalEvent(eventName: String, payload: JSONObject): JSONObject = JSONObject().put("ok", true)
            override fun registerDynamicProviderJson(providerJson: JSONObject): JSONObject = JSONObject().put("ok", true)
            override fun registerEventSink(id: String, sink: (JSONObject) -> Unit) {}
            override fun unregisterEventSink(id: String) {}
        }

        val server = LocalMcpServer(port = 0, expectedToken = token, delegate = delegate)
        assertTrue(server.start())
        val port = server.actualPort()
        try {
            // 1. MCP notification returns 202 Accepted and Mcp-Session-Id header
            val notifConn = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $token")
            }
            notifConn.outputStream.use {
                it.write("""{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""".toByteArray(StandardCharsets.UTF_8))
            }
            assertEquals(202, notifConn.responseCode)
            assertNotNull(notifConn.getHeaderField("Mcp-Session-Id"))

            // 2. REST docs & lease conflict (409)
            val docsConn = (URL("http://127.0.0.1:$port/api/v1/docs").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $token")
            }
            assertEquals(200, docsConn.responseCode)

            val lease1 = postJson("http://127.0.0.1:$port/api/v1/lease", token, """{"controllerId":"bot1","controllerType":"PYTHON_BOT"}""")
            assertEquals(200, lease1)
            val lease2 = postJson("http://127.0.0.1:$port/api/v1/lease", token, """{"controllerId":"bot2","controllerType":"JS_BOT"}""")
            assertEquals(409, lease2)

            // 3. WebSocket upgrade and status command
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 3000
                val out: OutputStream = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())
                val handshake = "GET /ws HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Authorization: Bearer $token\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n"
                out.write(handshake.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                val headerBuf = StringBuilder()
                while (!headerBuf.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    if (b == -1) break
                    headerBuf.append(b.toChar())
                }
                assertTrue(headerBuf.toString().contains("101 Switching Protocols"))
                assertTrue(headerBuf.toString().contains(WebSocketCodec.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")))

                // Write masked client text frame for {"type":"status"}
                val payload = """{"type":"status"}""".toByteArray(StandardCharsets.UTF_8)
                val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
                out.write(0x81)
                out.write(0x80 or payload.size)
                out.write(mask)
                for (i in payload.indices) out.write(payload[i].toInt() xor mask[i % 4].toInt())
                out.flush()

                val reply = WebSocketCodec.readFrame(input)
                assertNotNull(reply)
                assertEquals(WebSocketCodec.OP_TEXT, reply!!.opcode)
                assertTrue(reply.textUtf8().contains("IDLE"))
            }

            // 4. Rate limiting returns 429 after >= 5 failed auth attempts
            var saw429 = false
            for (i in 1..7) {
                val c = (URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("Authorization", "Bearer wrong_$i")
                }
                if (c.responseCode == 429) {
                    saw429 = true
                    break
                }
            }
            assertTrue("Expected 429 rate limit response after repeated bad tokens", saw429)
        } finally {
            server.stop()
        }
    }

    private fun postJson(url: String, token: String, body: String): Int {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $token")
        }
        conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
        return conn.responseCode
    }
}
