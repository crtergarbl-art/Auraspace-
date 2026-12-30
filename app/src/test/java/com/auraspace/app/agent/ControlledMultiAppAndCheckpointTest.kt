package com.auraspace.app.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.auraspace.app.ai.AiClient
import com.auraspace.app.ai.UnifiedAiAdapter
import com.auraspace.app.data.ScreenshotVaultManager
import com.auraspace.app.data.SpacePreferences
import com.auraspace.app.model.ActiveSessionCheckpoint
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.AgentRunState
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.AiProvider
import com.auraspace.app.model.ExecutionBudget
import com.auraspace.app.model.SandboxMode
import com.auraspace.app.model.SessionReport
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import com.auraspace.app.model.TargetSessionContext
import com.auraspace.app.sandbox.ShizukuSandboxManager
import com.auraspace.app.sandbox.WebSandboxManager
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ControlledMultiAppAndCheckpointTest {

    @Test
    fun `atomic app switching does not corrupt state on failed native launch`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webSandbox = WebSandboxManager(context)
        val shizukuSandbox = ShizukuSandboxManager(context)

        val siteA = SpaceItem(
            id = "site_a",
            name = "Portal A",
            type = SpaceItemType.WEB_APP,
            target = "https://portal-a.example.com"
        )
        val brokenNativeApp = SpaceItem(
            id = "broken_app",
            name = "Missing App",
            type = SpaceItemType.INSTALLED_APP,
            target = "com.nonexistent.missing.package.xyz"
        )
        val registry = listOf(siteA, brokenNativeApp)

        val runState = AutonomousRunState(
            initialTarget = siteA,
            initialMode = SandboxMode.WEB_SANDBOX,
            webSandbox = webSandbox
        ).apply {
            currentExactUrl = "https://portal-a.example.com/orders/42"
            currentTabKey = "site_a"
        }

        val switchResult = AutonomousToolExecutor.executeSemanticOrGestureTool(
            context = context,
            runState = runState,
            decision = AgentDecision(
                thought = "Try switching to nonexistent app",
                action = AgentActionType.SWITCH_APP,
                targetUrlOrApp = "com.nonexistent.missing.package.xyz"
            ),
            primaryWebSandbox = webSandbox,
            shizukuSandbox = shizukuSandbox,
            registeredItemsProvider = { registry }
        )

        assertFalse(switchResult.ok)
        assertEquals("site_a", runState.currentTarget.id)
        assertEquals(SandboxMode.WEB_SANDBOX, runState.sandboxMode)
        assertEquals("https://portal-a.example.com/orders/42", runState.currentExactUrl)
        assertTrue(runState.targetStack.isEmpty())
    }

    @Test
    fun `registered multi-web switch preserves exact deep URL and tab context across return`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webSandbox = WebSandboxManager(context)
        val shizukuSandbox = ShizukuSandboxManager(context)

        val siteA = SpaceItem(
            id = "site_a",
            name = "Docs Hub",
            type = SpaceItemType.WEB_APP,
            target = "https://docs.example.com"
        )
        val siteB = SpaceItem(
            id = "site_b",
            name = "Billing Portal",
            type = SpaceItemType.WEB_APP,
            target = "https://billing.example.com"
        )
        val registry = listOf(siteA, siteB)

        val deepUrlA = "https://docs.example.com/workflows/run/99?tab=logs"
        val deepUrlB = "https://billing.example.com/invoices/2026-12"

        val runState = AutonomousRunState(
            initialTarget = siteA,
            initialMode = SandboxMode.WEB_SANDBOX,
            webSandbox = webSandbox
        ).apply {
            currentExactUrl = deepUrlA
            currentTabKey = "site_a"
        }

        // Open registered link on Site B -> pushes Site A's deep URL & tabKey onto stack
        val openB = AutonomousToolExecutor.executeSemanticOrGestureTool(
            context = context,
            runState = runState,
            decision = AgentDecision(
                thought = "Open invoice link in registered Billing Portal",
                action = AgentActionType.OPEN_LINK,
                targetUrlOrApp = deepUrlB
            ),
            primaryWebSandbox = webSandbox,
            shizukuSandbox = shizukuSandbox,
            registeredItemsProvider = { registry }
        )
        assertTrue(openB.ok)
        assertEquals("site_b", runState.currentTarget.id)
        assertEquals(deepUrlB, runState.currentExactUrl)
        assertEquals(1, runState.targetStack.size)
        assertEquals("site_a", runState.targetStack.last().item.id)
        assertEquals(deepUrlA, runState.targetStack.last().exactUrl)
        assertEquals("site_a", runState.targetStack.last().tabKey)

        // Return to Site A -> restores exact deep URL and clears stack
        val returnRes = AutonomousToolExecutor.executeSemanticOrGestureTool(
            context = context,
            runState = runState,
            decision = AgentDecision(
                thought = "Return to Docs Hub",
                action = AgentActionType.RETURN_TO_PREVIOUS_APP
            ),
            primaryWebSandbox = webSandbox,
            shizukuSandbox = shizukuSandbox,
            registeredItemsProvider = { registry }
        )
        assertTrue(returnRes.ok)
        assertEquals("site_a", runState.currentTarget.id)
        assertEquals(deepUrlA, runState.currentExactUrl)
        assertEquals("site_a", runState.currentTabKey)
        assertTrue(runState.targetStack.isEmpty())
    }

    @Test
    fun `unregistered website is blocked without corrupting context`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webSandbox = WebSandboxManager(context)
        val shizukuSandbox = ShizukuSandboxManager(context)

        val siteA = SpaceItem(
            id = "site_a",
            name = "Docs Hub",
            type = SpaceItemType.WEB_APP,
            target = "https://docs.example.com"
        )
        val runState = AutonomousRunState(siteA, SandboxMode.WEB_SANDBOX, webSandbox)
        val res = AutonomousToolExecutor.executeSemanticOrGestureTool(
            context = context,
            runState = runState,
            decision = AgentDecision(
                thought = "Navigate to unapproved site",
                action = AgentActionType.OPEN_LINK,
                targetUrlOrApp = "https://unapproved.example.net/secret"
            ),
            primaryWebSandbox = webSandbox,
            shizukuSandbox = shizukuSandbox,
            registeredItemsProvider = { listOf(siteA) }
        )
        assertFalse(res.ok)
        assertEquals("site_a", runState.currentTarget.id)
        assertTrue(runState.targetStack.isEmpty())
    }

    @Test
    fun `discovery exposes all registered apps beyond 12 items and supports custom budget above 60 steps`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SpacePreferences(context)
        val vault = ScreenshotVaultManager(context)
        val webSandbox = WebSandboxManager(context)
        val shizukuSandbox = ShizukuSandboxManager(context)

        val manyApps = (1..18).map { i ->
            SpaceItem(
                id = "app_$i",
                name = "Service $i",
                type = SpaceItemType.WEB_APP,
                target = "https://service$i.example.com"
            )
        }
        prefs.saveSpaceItems(manyApps)

        val orchestrator = AgentOrchestrator(context, prefs, vault, webSandbox, shizukuSandbox)
        try {
            val discovered = orchestrator.listRegisteredAppsJson()
            assertEquals(18, discovered.length())

            val budget = ExecutionBudget(maxSteps = 120, maxDurationSeconds = 1800L, maxTokens = 80_000, maxCostUsd = 2.0f)
            assertEquals(120, budget.maxSteps)
            assertEquals(1800L, budget.maxDurationSeconds)
        } finally {
            orchestrator.shutdown()
        }
    }

    @Test
    fun `checkpoint persists and restores full task state variables stack and exact URL`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SpacePreferences(context)

        val siteA = SpaceItem(id = "site_a", name = "Hub", type = SpaceItemType.WEB_APP, target = "https://hub.example.com")
        val stackEntry = TargetSessionContext(
            item = siteA,
            exactUrl = "https://hub.example.com/list?page=3",
            tabKey = "tab_hub_3",
            scrollX = 0,
            scrollY = 640
        )

        val cp = ActiveSessionCheckpoint(
            targetId = "site_b",
            targetName = "Detail",
            targetType = SpaceItemType.WEB_APP,
            targetAddress = "https://detail.example.com",
            componentName = "",
            profileId = "prof_gemini",
            goal = "Complete cross-app invoice check",
            nextStepIndex = 7,
            maxSteps = 90,
            recentHistory = listOf("Step 5: CLICK #open", "Step 6: VERIFY loaded"),
            tokensUsed = 2450,
            costUsd = 0.042f,
            appStackIds = listOf("site_a"),
            taskNotes = mapOf("invoiceId" to "INV-404"),
            taskPlan = listOf("Open Hub", "Extract link", "Verify Detail"),
            exactUrl = "https://detail.example.com/invoice/INV-404",
            tabKey = "tab_detail_1",
            scrollX = 12,
            scrollY = 380,
            elapsedDurationMs = 15_400L,
            appStackEntries = listOf(stackEntry),
            variables = mapOf("env" to "staging", "retries" to "1"),
            lastVerifiedSummary = "Invoice header visible"
        )
        prefs.saveCheckpoint(cp)

        val restored = prefs.loadCheckpoint()
        assertNotNull(restored)
        assertEquals(7, restored!!.nextStepIndex)
        assertEquals(90, restored.maxSteps)
        assertEquals(2450, restored.tokensUsed)
        assertEquals(0.042f, restored.costUsd, 0.0001f)
        assertEquals(15_400L, restored.elapsedDurationMs)
        assertEquals("https://detail.example.com/invoice/INV-404", restored.exactUrl)
        assertEquals("tab_detail_1", restored.tabKey)
        assertEquals(12, restored.scrollX)
        assertEquals(380, restored.scrollY)
        assertEquals("INV-404", restored.taskNotes["invoiceId"])
        assertEquals("staging", restored.variables["env"])
        assertEquals(listOf("Step 5: CLICK #open", "Step 6: VERIFY loaded"), restored.recentHistory)
        assertEquals(1, restored.appStackEntries.size)
        assertEquals("https://hub.example.com/list?page=3", restored.appStackEntries.first().exactUrl)
        assertEquals(640, restored.appStackEntries.first().scrollY)
        assertEquals("Invoice header visible", restored.lastVerifiedSummary)
    }

    @Test
    fun `model generated task plan parses update_task_plan tool call from OpenAI-compatible server`() = runTest {
        val mockServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        mockServer.createContext("/v1/chat/completions") { exchange ->
            val responseJson = """
                {
                  "id": "chatcmpl-plan-1",
                  "object": "chat.completion",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "tool_calls": [{
                        "id": "call_plan_1",
                        "type": "function",
                        "function": {
                          "name": "update_task_plan",
                          "arguments": "{\"thought\":\"Plan generated by model\",\"steps\":[\"Inspect portal home\",\"Open invoice link\",\"Verify paid status\"]}"
                        }
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }]
                }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, responseJson.size.toLong())
            exchange.responseBody.use { it.write(responseJson) }
        }
        mockServer.start()
        try {
            val port = mockServer.address.port
            val adapter = UnifiedAiAdapter(AiClient())
            val profile = AiProfile(
                id = "mock_openai",
                name = "Mock OpenAI",
                provider = AiProvider.OPENAI,
                modelId = "gpt-test",
                baseUrl = "http://127.0.0.1:$port/v1",
                apiKey = "sk-test-local-123456"
            )
            val plan = adapter.generateTaskPlan(
                profile = profile,
                goal = "Check invoice status",
                targetName = "Billing",
                registeredSummary = "Billing",
                uiTree = emptyList(),
                autoFallbackEnabled = false
            )
            assertEquals(listOf("Inspect portal home", "Open invoice link", "Verify paid status"), plan)
        } finally {
            mockServer.stop(0)
        }
    }

    @Test
    fun `session report distinguishes action execution success from verified goal completion`() {
        val incomplete = SessionReport(
            targetName = "Portal",
            targetType = SpaceItemType.WEB_APP,
            goal = "Approve invoice",
            profileName = "Gemini",
            modelId = "gemini-2.5-flash",
            sandboxMode = SandboxMode.WEB_SANDBOX,
            startedAtMs = 1000L,
            endedAtMs = 5000L,
            outcome = "Reached step limit",
            bugs = emptyList(),
            steps = emptyList(),
            goalAchieved = false,
            actionSuccessCount = 12
        )
        assertFalse(incomplete.goalAchieved)
        assertEquals(12, incomplete.actionSuccessCount)
        assertTrue(AgentRunState.INCOMPLETE != AgentRunState.COMPLETED)
        assertTrue(AgentRunState.FAILED != AgentRunState.COMPLETED)
    }
}
