package com.auraspace.app.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.auraspace.app.data.SpacePreferences
import com.auraspace.app.model.ActiveSessionCheckpoint
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.SandboxMode
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import com.auraspace.app.sandbox.ShizukuSandboxManager
import com.auraspace.app.sandbox.WebSandboxManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutonomousExecutionRobolectricTest {

    @Test
    fun `multi-app execution state records notes blocks unregistered targets and preserves checkpoint stack`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SpacePreferences(context)
        val webSandbox = WebSandboxManager(context)
        val shizukuSandbox = ShizukuSandboxManager(context)

        val appA = SpaceItem(
            id = "app_a",
            name = "Task Hub",
            type = SpaceItemType.WEB_APP,
            target = "https://tasks.example.com"
        )
        val appB = SpaceItem(
            id = "app_b",
            name = "AuraSpace Self",
            type = SpaceItemType.INSTALLED_APP,
            target = context.packageName
        )
        val registry = listOf(appA, appB)

        val runState = AutonomousRunState(
            initialTarget = appA,
            initialMode = SandboxMode.WEB_SANDBOX,
            webSandbox = webSandbox
        )
        runState.taskPlan.addAll(AutonomousToolExecutor.buildInitialPlan(appA, "Read task, open link, return"))
        assertTrue(runState.taskPlan.isNotEmpty())

        // 1. Record a task note before switching
        val noteRes = AutonomousToolExecutor.executeSemanticOrGestureTool(
            context = context,
            runState = runState,
            decision = AgentDecision(
                thought = "Save extracted task id",
                action = AgentActionType.RECORD_TASK_NOTE,
                noteKey = "task_id",
                text = "TASK-778"
            ),
            primaryWebSandbox = webSandbox,
            shizukuSandbox = shizukuSandbox,
            registeredItemsProvider = { registry }
        )
        assertTrue(noteRes.ok)
        assertEquals("TASK-778", runState.taskNotes["task_id"])

        // 2. Attempt to open an unregistered domain -> MUST be blocked without mutating stack
        val blockedRes = AutonomousToolExecutor.executeSemanticOrGestureTool(
            context = context,
            runState = runState,
            decision = AgentDecision(
                thought = "Open external site",
                action = AgentActionType.OPEN_LINK,
                targetUrlOrApp = "https://unregistered-external.org/pay"
            ),
            primaryWebSandbox = webSandbox,
            shizukuSandbox = shizukuSandbox,
            registeredItemsProvider = { registry }
        )
        assertFalse(blockedRes.ok)
        assertTrue(blockedRes.status.contains("Blocked", ignoreCase = true))
        assertEquals("app_a", runState.currentTarget.id)
        assertTrue(runState.targetStack.isEmpty())

        // 3. Switch to registered App B -> pushes App A onto targetStack
        val switchRes = AutonomousToolExecutor.executeSemanticOrGestureTool(
            context = context,
            runState = runState,
            decision = AgentDecision(
                thought = "Switch to registered app B",
                action = AgentActionType.SWITCH_APP,
                targetUrlOrApp = context.packageName
            ),
            primaryWebSandbox = webSandbox,
            shizukuSandbox = shizukuSandbox,
            registeredItemsProvider = { registry }
        )
        assertTrue(switchRes.ok)
        assertEquals("app_b", runState.currentTarget.id)
        assertEquals(listOf("app_a"), runState.targetStack.map { it.item.id })

        // 4. Verify checkpoint persistence stores stack, notes, and plan
        val cp = ActiveSessionCheckpoint(
            targetId = runState.currentTarget.id,
            targetName = runState.currentTarget.name,
            targetType = runState.currentTarget.type,
            targetAddress = runState.currentTarget.target,
            componentName = runState.currentTarget.componentName,
            profileId = "profile_1",
            goal = "Cross-app workflow",
            nextStepIndex = 4,
            maxSteps = 25,
            recentHistory = listOf("step1", "step2"),
            tokensUsed = 1200,
            costUsd = 0.01f,
            appStackIds = runState.targetStack.map { it.item.id },
            taskNotes = runState.taskNotes.toMap(),
            taskPlan = runState.taskPlan.toList()
        )
        prefs.saveCheckpoint(cp)
        val loaded = prefs.loadCheckpoint()
        assertNotNull(loaded)
        assertEquals(listOf("app_a"), loaded!!.appStackIds)
        assertEquals("TASK-778", loaded.taskNotes["task_id"])
        assertEquals(runState.taskPlan, loaded.taskPlan)

        // 5. Duplicate-action signature stability check
        val sig1 = AutonomousToolExecutor.buildActionSignature(
            AgentDecision(thought = "Tap button", action = AgentActionType.CLICK_ELEMENT, selector = "#ok"),
            beforeUiSig = 101
        )
        val sig2 = AutonomousToolExecutor.buildActionSignature(
            AgentDecision(thought = "Tap button again", action = AgentActionType.CLICK_ELEMENT, selector = "#ok"),
            beforeUiSig = 101
        )
        assertEquals(sig1, sig2)
    }
}
