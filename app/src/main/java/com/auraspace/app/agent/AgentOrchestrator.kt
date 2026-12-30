package com.auraspace.app.agent

import android.content.Context
import android.util.Base64
import android.view.KeyEvent
import com.auraspace.app.ai.AiClient
import com.auraspace.app.ai.AuraToolCatalog
import com.auraspace.app.ai.ConnectionTestResult
import com.auraspace.app.ai.ObservationRedactor
import com.auraspace.app.ai.ToolExecutionResult
import com.auraspace.app.ai.UnifiedAiAdapter
import com.auraspace.app.ai.UnifiedAiMessage
import com.auraspace.app.ai.UnifiedAiRequest
import com.auraspace.app.automation.AiRecoveryResult
import com.auraspace.app.automation.BotWorkflowEngine
import com.auraspace.app.data.CaptureDecision
import com.auraspace.app.data.ScreenshotVaultManager
import com.auraspace.app.data.SpacePreferences
import com.auraspace.app.mcp.ControllerBridgeDelegate
import com.auraspace.app.mcp.LocalMcpServer
import com.auraspace.app.model.ActiveSessionCheckpoint
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.AgentRunState
import com.auraspace.app.model.AgentStepLog
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.AiProvider
import com.auraspace.app.model.BotWorkflow
import com.auraspace.app.model.BugFinding
import com.auraspace.app.model.BugSeverity
import com.auraspace.app.model.ControllerType
import com.auraspace.app.model.EngineSettings
import com.auraspace.app.model.ExecutionBudget
import com.auraspace.app.model.ExecutionMode
import com.auraspace.app.model.QueuedTask
import com.auraspace.app.model.QueuedTaskStatus
import com.auraspace.app.model.RecordedAction
import com.auraspace.app.model.RegressionCheckResult
import com.auraspace.app.model.ReplayScript
import com.auraspace.app.model.SandboxMode
import com.auraspace.app.model.SessionReport
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import com.auraspace.app.model.TargetSessionContext
import com.auraspace.app.model.TrajectoryMemory
import com.auraspace.app.model.UiNodeSummary
import com.auraspace.app.model.VisualBaseline
import com.auraspace.app.sandbox.AuraAccessibilityService
import com.auraspace.app.sandbox.ShizukuSandboxManager
import com.auraspace.app.sandbox.WebSandboxManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

data class AgentUiSnapshot(
    val sessionId: String = "default",
    val runState: AgentRunState = AgentRunState.IDLE,
    val sandboxMode: SandboxMode = SandboxMode.IDLE,
    val activeTarget: SpaceItem? = null,
    val activeProfileName: String = "",
    val stepIndex: Int = 0,
    val maxSteps: Int = 25,
    val currentPhase: String = "Ready",
    val latestThought: String = "",
    val lastError: String? = null,
    val lastReticleX: Float? = null,
    val lastReticleY: Float? = null,
    val screenshotsCaptured: Int = 0,
    val screenshotsSkipped: Int = 0,
    val tokensSavedEstimate: Int = 0,
    val tokensUsed: Int = 0,
    val costUsd: Float = 0f,
    val lastScreenshotPath: String = "",
    val lastRegressionDiff: Float? = null,
    val liveElements: List<UiNodeSummary> = emptyList(),
    val logs: List<AgentStepLog> = emptyList(),
    val bugs: List<BugFinding> = emptyList(),
    val pendingSteeringCount: Int = 0,
    val taskPlan: List<String> = emptyList(),
    val appStackNames: List<String> = emptyList(),
    val taskNotes: Map<String, String> = emptyMap(),
    val currentUrlOrPackage: String = "",
    val lastVerifiedSummary: String = "",
    val goalAchieved: Boolean = false,
    val actionSuccessCount: Int = 0,
    val executionMode: ExecutionMode = ExecutionMode.AI_ONLY,
    val controllerId: String = "local_ui",
    val controllerType: String = "UI_USER"
)

private class ActiveRunHandle(
    val sessionId: String,
    val runState: AutonomousRunState,
    @Volatile var isPaused: Boolean = false,
    @Volatile var job: Job? = null,
    val pendingSteeringHints: ConcurrentLinkedQueue<String> = ConcurrentLinkedQueue(),
    val budget: ExecutionBudget = ExecutionBudget(),
    val queuedTaskId: String = ""
)

class AgentOrchestrator(
    private val context: Context,
    private val preferences: SpacePreferences,
    val screenshotVault: ScreenshotVaultManager,
    private val primaryWebSandbox: WebSandboxManager,
    private val shizukuSandbox: ShizukuSandboxManager
) : ControllerBridgeDelegate {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val aiClient = AiClient()
    private val unifiedAiAdapter = UnifiedAiAdapter(aiClient)
    private val handles = ConcurrentHashMap<String, ActiveRunHandle>()
    private val sessionsLock = Any()
    private val reportsLock = Any()

    val coordinator = ControllerCoordinator()
    private val botEngine = BotWorkflowEngine(
        context = context,
        primaryWebSandbox = primaryWebSandbox,
        shizukuSandbox = shizukuSandbox,
        registeredItemsProvider = { preferences.loadSpaceItems() }
    )
    private val eventSinks = ConcurrentHashMap<String, (JSONObject) -> Unit>()
    private var queueSchedulerJob: Job? = null

    @Volatile
    private var mcpServer: LocalMcpServer? = null

    suspend fun testProviderConnection(profile: AiProfile): ConnectionTestResult =
        unifiedAiAdapter.testConnection(profile)

    private val _settings = MutableStateFlow(preferences.loadEngineSettings())
    val settings: StateFlow<EngineSettings> = _settings.asStateFlow()

    private val _sessions = MutableStateFlow<List<AgentUiSnapshot>>(emptyList())
    val sessions: StateFlow<List<AgentUiSnapshot>> = _sessions.asStateFlow()

    private val _selectedSessionId = MutableStateFlow<String?>(null)
    val selectedSessionId: StateFlow<String?> = _selectedSessionId.asStateFlow()

    private val _snapshot = MutableStateFlow(AgentUiSnapshot())
    val snapshot: StateFlow<AgentUiSnapshot> = _snapshot.asStateFlow()

    private val _reports = MutableStateFlow(preferences.loadReports())
    val reports: StateFlow<List<SessionReport>> = _reports.asStateFlow()

    private val _scripts = MutableStateFlow(preferences.loadScripts())
    val scripts: StateFlow<List<ReplayScript>> = _scripts.asStateFlow()

    private val _baselines = MutableStateFlow(preferences.loadBaselines())
    val baselines: StateFlow<List<VisualBaseline>> = _baselines.asStateFlow()

    private val _lastRegressionResult = MutableStateFlow<RegressionCheckResult?>(null)
    val lastRegressionResult: StateFlow<RegressionCheckResult?> = _lastRegressionResult.asStateFlow()

    private val _savedCheckpoint = MutableStateFlow(preferences.loadCheckpoint())
    val savedCheckpoint: StateFlow<ActiveSessionCheckpoint?> = _savedCheckpoint.asStateFlow()

    init {
        screenshotVault.purgeExpired(_settings.value)
        syncMcpServer(_settings.value)
        scope.launch {
            while (isActive) {
                delay(5 * 60_000L)
                screenshotVault.purgeExpired(_settings.value)
            }
        }
        queueSchedulerJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                processTaskQueue()
            }
        }
    }

    fun shutdown() {
        stopAllSessions(saveReport = false)
        queueSchedulerJob?.cancel()
        mcpServer?.stop()
        mcpServer = null
        eventSinks.clear()
        runCatching { shizukuSandbox.unbindUserService() }
    }

    private fun processTaskQueue() {
        if (handles.values.any { it.job?.isActive == true }) return
        val queue = preferences.loadTaskQueue()
        val now = System.currentTimeMillis()
        val nextTask = queue.firstOrNull { it.status == QueuedTaskStatus.QUEUED && it.scheduledAtMs <= now }
            ?: return
        val items = preferences.loadSpaceItems()
        val route = ApplicationRouter.resolveTarget(nextTask.targetQuery, items, context.packageManager)
        val matched = when (route) {
            is RouteResolution.MatchedWeb -> route.item
            is RouteResolution.MatchedApp -> route.item
            is RouteResolution.BlockedUnregistered -> {
                val updated = queue.map { if (it.id == nextTask.id) it.copy(status = QueuedTaskStatus.FAILED, resultSummary = route.reason) else it }
                preferences.saveTaskQueue(updated)
                return
            }
        }
        val workflow = if (nextTask.workflowId.isNotBlank()) {
            preferences.loadWorkflows().firstOrNull { it.id == nextTask.workflowId }
        } else null
        val profiles = preferences.loadProfiles()
        val profile = preferences.getSelectedProfileId()?.let { id -> profiles.firstOrNull { it.id == id } }
            ?: profiles.firstOrNull()
            ?: AiProfile(id = "default_gemini", name = "Gemini", provider = AiProvider.GEMINI)

        val updated = queue.map { if (it.id == nextTask.id) it.copy(status = QueuedTaskStatus.RUNNING) else it }
        preferences.saveTaskQueue(updated)

        val sid = startSessionInternal(
            target = matched,
            profile = profile,
            goal = nextTask.goal.ifBlank { workflow?.name ?: "Execute task ${nextTask.id}" },
            budget = nextTask.budget,
            workflow = workflow,
            initialVariables = nextTask.variables,
            executionMode = nextTask.mode,
            controllerId = nextTask.controllerId,
            controllerType = nextTask.controllerType.name,
            queuedTaskId = nextTask.id,
            runInParallel = false
        )
        val finalQueue = preferences.loadTaskQueue().map {
            if (it.id == nextTask.id) it.copy(sessionId = sid) else it
        }
        preferences.saveTaskQueue(finalQueue)
    }

    fun getMcpToken(): String = preferences.getOrCreateMcpToken()

    private fun syncMcpServer(engineSettings: EngineSettings) {
        if (!engineSettings.mcpBridgeEnabled) {
            mcpServer?.stop()
            mcpServer = null
            return
        }
        val desiredPort = engineSettings.mcpPort.coerceIn(1024, 65535)
        val existing = mcpServer
        if (existing != null && existing.isRunning && existing.actualPort() == desiredPort) {
            return
        }
        existing?.stop()
        val server = LocalMcpServer(
            port = desiredPort,
            expectedToken = getMcpToken(),
            delegate = this,
            remoteAccessEnabled = engineSettings.mcpRemoteAccessEnabled
        )
        if (server.start()) {
            mcpServer = server
        }
    }

    fun updateSettings(next: EngineSettings) {
        val clamped = next.copy(
            maxScreenshotsPerMinute = next.maxScreenshotsPerMinute.coerceIn(1, 60),
            screenshotRetentionMinutes = next.screenshotRetentionMinutes.coerceIn(5, 10_080),
            changeThresholdPercent = next.changeThresholdPercent.coerceIn(0.2f, 40f),
            maxRecoveryRetries = next.maxRecoveryRetries.coerceIn(1, 5),
            visualRegressionThresholdPercent = next.visualRegressionThresholdPercent.coerceIn(0.5f, 50f),
            maxTokenBudgetPerSession = next.maxTokenBudgetPerSession.coerceIn(2_000, 500_000),
            maxCostBudgetUsd = next.maxCostBudgetUsd.coerceIn(0.05f, 25f),
            mcpPort = next.mcpPort.coerceIn(1024, 65535),
            defaultMaxSteps = next.defaultMaxSteps.coerceIn(3, 1000),
            maxSessionDurationSeconds = next.maxSessionDurationSeconds.coerceIn(10, 7200)
        )
        _settings.value = clamped
        preferences.saveEngineSettings(clamped)
        screenshotVault.purgeExpired(clamped)
        syncMcpServer(clamped)
    }

    fun dismissCheckpoint() {
        _savedCheckpoint.value = null
        preferences.saveCheckpoint(null)
    }

    fun emergencyStopAll() {
        stopAllSessions(saveReport = true)
        runCatching { shizukuSandbox.unbindUserService() }
        dismissCheckpoint()
        AgentForegroundService.stop(context)
    }

    fun resumeFromCheckpoint(profileOverride: AiProfile? = null): String? {
        val cp = _savedCheckpoint.value ?: preferences.loadCheckpoint() ?: return null
        val profiles = preferences.loadProfiles()
        val profile = profileOverride ?: profiles.firstOrNull { it.id == cp.profileId } ?: profiles.firstOrNull() ?: return null
        val target = SpaceItem(
            id = cp.targetId,
            name = cp.targetName,
            type = cp.targetType,
            target = cp.targetAddress,
            componentName = cp.componentName
        )
        val restoredStackEntries = cp.appStackEntries
        val restoredStackIds = cp.appStackIds
        val restoredNotes = cp.taskNotes
        val restoredPlan = cp.taskPlan
        val restoredUrl = cp.exactUrl
        val restoredTab = cp.tabKey
        val restoredVariables = cp.variables
        val restoredStepIdx = cp.nextStepIndex
        val restoredTokens = cp.tokensUsed
        val restoredCost = cp.costUsd
        val restoredDurationMs = cp.elapsedDurationMs
        val restoredHistory = cp.recentHistory
        dismissCheckpoint()
        return startSessionInternal(
            target = target,
            profile = profile,
            goal = cp.goal,
            maxSteps = cp.maxSteps,
            runInParallel = false,
            initialStackIds = restoredStackIds,
            initialStackEntries = restoredStackEntries,
            initialNotes = restoredNotes,
            initialPlan = restoredPlan,
            initialExactUrl = restoredUrl,
            initialTabKey = restoredTab,
            initialVariables = restoredVariables,
            initialStepIndex = restoredStepIdx,
            initialTokens = restoredTokens,
            initialCost = restoredCost,
            initialDurationMs = restoredDurationMs,
            initialHistory = restoredHistory
        )
    }

    fun purgeAllScreenshotsNow() {
        screenshotVault.purgeAllScreenshots(_settings.value)
    }

    fun selectSession(sessionId: String) {
        _selectedSessionId.value = sessionId
        _sessions.value.firstOrNull { it.sessionId == sessionId }?.let { _snapshot.value = it }
    }

    fun getWebSandboxForSession(sessionId: String?): WebSandboxManager {
        if (sessionId == null) return primaryWebSandbox
        return handles[sessionId]?.runState?.webSandbox ?: primaryWebSandbox
    }

    fun startSession(
        target: SpaceItem,
        profile: AiProfile,
        goal: String,
        maxSteps: Int = _settings.value.defaultMaxSteps,
        budget: ExecutionBudget? = null,
        runInParallel: Boolean = false
    ): String = startSessionInternal(
        target = target,
        profile = profile,
        goal = goal,
        maxSteps = maxSteps,
        budget = budget,
        runInParallel = runInParallel
    )

    private fun startSessionInternal(
        target: SpaceItem,
        profile: AiProfile,
        goal: String,
        maxSteps: Int = _settings.value.defaultMaxSteps,
        budget: ExecutionBudget? = null,
        workflow: BotWorkflow? = null,
        initialVariables: Map<String, String> = emptyMap(),
        executionMode: ExecutionMode = workflow?.mode ?: ExecutionMode.AI_ONLY,
        controllerId: String = "local_ui",
        controllerType: String = "UI_USER",
        queuedTaskId: String = "",
        runInParallel: Boolean = false,
        initialStackIds: List<String> = emptyList(),
        initialStackEntries: List<TargetSessionContext> = emptyList(),
        initialNotes: Map<String, String> = emptyMap(),
        initialPlan: List<String> = emptyList(),
        initialExactUrl: String = "",
        initialTabKey: String = "",
        initialStepIndex: Int = 0,
        initialTokens: Int = 0,
        initialCost: Float = 0f,
        initialDurationMs: Long = 0L,
        initialHistory: List<String> = emptyList()
    ): String {
        val mode = resolveSandboxMode(target)
        val existingPhysical = handles.values.any {
            it.job?.isActive == true && it.runState.sandboxMode != SandboxMode.WEB_SANDBOX
        }
        if (!runInParallel) {
            stopAllSessions(saveReport = false)
        } else if (mode != SandboxMode.WEB_SANDBOX && existingPhysical) {
            handles.values
                .filter { it.runState.sandboxMode != SandboxMode.WEB_SANDBOX }
                .forEach { stopSession(it.sessionId, saveReport = true) }
        }

        val sessionId = "agent_${UUID.randomUUID().toString().take(8)}"
        val usesPrimaryWeb = handles.values.none {
            it.job?.isActive == true && it.runState.webSandbox === primaryWebSandbox
        }
        val sessionWebSandbox = when (mode) {
            SandboxMode.WEB_SANDBOX -> if (usesPrimaryWeb) primaryWebSandbox else WebSandboxManager(context)
            else -> null
        }

        val cleanGoal = goal.trim().ifBlank {
            "Inspect ${target.name}, navigate registered targets as needed, complete the workflow, and verify results."
        }

        val effectiveBudget = budget ?: workflow?.budget ?: ExecutionBudget(
            maxSteps = maxSteps.coerceIn(1, 1000),
            maxDurationSeconds = _settings.value.maxSessionDurationSeconds.coerceIn(10, 7200),
            maxTokens = _settings.value.maxTokenBudgetPerSession.coerceIn(1000, 1_000_000),
            maxCostUsd = _settings.value.maxCostBudgetUsd.coerceIn(0.01f, 50f)
        )

        val runState = AutonomousRunState(
            initialTarget = target,
            initialMode = mode,
            webSandbox = sessionWebSandbox
        ).apply {
            currentExactUrl = initialExactUrl.ifBlank { target.target }
            currentTabKey = initialTabKey.ifBlank { target.id }
            this.executionMode = executionMode
            this.controllerId = controllerId
            this.controllerType = controllerType
        }
        if (initialStackEntries.isNotEmpty()) {
            runState.targetStack.addAll(initialStackEntries)
        } else if (initialStackIds.isNotEmpty()) {
            val registered = preferences.loadSpaceItems()
            initialStackIds.mapNotNull { id -> registered.firstOrNull { it.id == id } }.forEach { item ->
                runState.targetStack.add(
                    TargetSessionContext(
                        item = item,
                        exactUrl = item.target,
                        tabKey = item.id
                    )
                )
            }
        }
        runState.taskNotes.putAll(initialNotes)
        runState.taskPlan.addAll(initialPlan)
        runState.variables.putAll(initialVariables)

        val initialSnapshot = AgentUiSnapshot(
            sessionId = sessionId,
            runState = AgentRunState.RUNNING,
            sandboxMode = mode,
            activeTarget = target,
            activeProfileName = profile.name,
            stepIndex = initialStepIndex,
            maxSteps = effectiveBudget.maxSteps,
            currentPhase = "Initializing...",
            taskPlan = runState.taskPlan.toList(),
            appStackNames = runState.targetStack.map { it.item.name },
            taskNotes = runState.taskNotes.toMap(),
            currentUrlOrPackage = runState.currentExactUrl,
            tokensUsed = initialTokens,
            costUsd = initialCost,
            executionMode = executionMode,
            controllerId = controllerId,
            controllerType = controllerType
        )
        upsertSession(initialSnapshot, makeSelected = true)

        val handle = ActiveRunHandle(
            sessionId = sessionId,
            runState = runState,
            budget = effectiveBudget,
            queuedTaskId = queuedTaskId
        )
        handles[sessionId] = handle

        updateForegroundNotification()

        val job = scope.launch {
            if (workflow != null && (executionMode == ExecutionMode.BOT_ONLY || executionMode == ExecutionMode.HYBRID_BOT_AI)) {
                runWorkflowSessionLoop(
                    sessionId = sessionId,
                    handle = handle,
                    workflow = workflow,
                    budget = effectiveBudget,
                    profile = profile,
                    initialVariables = initialVariables,
                    initialStepIndex = initialStepIndex,
                    initialTokens = initialTokens,
                    initialCost = initialCost
                )
            } else {
                runAgentLoop(
                    sessionId = sessionId,
                    handle = handle,
                    profile = profile,
                    cleanGoal = cleanGoal,
                    maxSteps = effectiveBudget.maxSteps,
                    budget = effectiveBudget,
                    initialStepIndex = initialStepIndex,
                    initialTokens = initialTokens,
                    initialCost = initialCost,
                    initialDurationMs = initialDurationMs,
                    initialHistory = initialHistory
                )
            }
        }
        handle.job = job
        return sessionId
    }

    private suspend fun runWorkflowSessionLoop(
        sessionId: String,
        handle: ActiveRunHandle,
        workflow: BotWorkflow,
        budget: ExecutionBudget,
        profile: AiProfile,
        initialVariables: Map<String, String>,
        initialStepIndex: Int,
        initialTokens: Int,
        initialCost: Float
    ) {
        val runState = handle.runState
        val startedAt = System.currentTimeMillis()
        var currentTokens = initialTokens
        var currentCost = initialCost
        var currentSteps = initialStepIndex
        var actionSuccessCount = 0
        val logs = mutableListOf<AgentStepLog>()

        if (runState.sandboxMode == SandboxMode.WEB_SANDBOX) {
            val activeWeb = runState.webSandbox ?: primaryWebSandbox
            AutonomousToolExecutor.applyWebPolicy(activeWeb, runState.currentTarget) { preferences.loadSpaceItems() }
            activeWeb.activateOrSwitchTargetTab(runState.currentTarget.id, runState.currentExactUrl, preserveExistingPage = false)
        }

        try {
            val outcome = botEngine.executeWorkflow(
                workflow = workflow,
                runState = runState,
                budget = budget,
                startedAtMs = startedAt,
                initialVariables = initialVariables,
                isPausedProvider = { handle.isPaused },
                onPausedWait = {
                    updateSession(sessionId) { it.copy(runState = AgentRunState.PAUSED, currentPhase = "Paused") }
                },
                onBudgetDynamicUpdate = { handle.budget },
                onStepLogged = { stepLog, stepIdx, tok, cost ->
                    logs.add(0, stepLog)
                    currentSteps = stepIdx
                    currentTokens = tok
                    currentCost = cost
                    if (!stepLog.status.startsWith("Failed")) {
                        actionSuccessCount++
                    }
                    updateSession(sessionId) {
                        it.copy(
                            stepIndex = stepIdx,
                            logs = logs.toList(),
                            latestThought = stepLog.thought,
                            tokensUsed = tok,
                            costUsd = cost,
                            taskNotes = runState.taskNotes.toMap(),
                            currentUrlOrPackage = runState.currentExactUrl,
                            actionSuccessCount = actionSuccessCount
                        )
                    }
                    broadcastSessionEvent(sessionId, "step", JSONObject().put("step", stepIdx).put("status", stepLog.status))
                },
                onCheckpointSave = { nextStepIdx, tok, cost ->
                    val cp = ActiveSessionCheckpoint(
                        targetId = runState.currentTarget.id,
                        targetName = runState.currentTarget.name,
                        targetType = runState.currentTarget.type,
                        targetAddress = runState.currentTarget.target,
                        componentName = runState.currentTarget.componentName,
                        profileId = profile.id,
                        goal = workflow.name,
                        nextStepIndex = nextStepIdx,
                        maxSteps = budget.maxSteps,
                        recentHistory = logs.take(6).map { "${it.action.name} — ${it.thought.take(60)}" },
                        tokensUsed = tok,
                        costUsd = cost,
                        exactUrl = runState.currentExactUrl,
                        tabKey = runState.currentTabKey,
                        appStackIds = runState.targetStack.map { it.item.id },
                        appStackEntries = runState.targetStack.toList(),
                        variables = runState.variables.toMap(),
                        taskNotes = runState.taskNotes.toMap(),
                        taskPlan = runState.taskPlan.toList()
                    )
                    _savedCheckpoint.value = cp
                    preferences.saveCheckpoint(cp)
                },
                onAiRecovery = { goalPrompt, failureReason, _ ->
                    val uiTree = readUiTree(runState.sandboxMode, runState.webSandbox)
                    var stepsConsumed = 0
                    var recovered = false
                    var recoverySummary = ""
                    val shotBytes = if (profile.visionEnabled) rawCaptureBytes(runState.sandboxMode, runState.webSandbox) else null
                    val aiReq = UnifiedAiRequest(
                        messages = listOf(
                            UnifiedAiMessage(
                                role = "user",
                                text = "RECOVERY: $goalPrompt (reason: $failureReason)"
                            )
                        ),
                        provider = profile.provider,
                        profile = profile,
                        model = profile.modelId,
                        goal = "RECOVERY: $goalPrompt. Reason: $failureReason",
                        targetName = runState.currentTarget.name,
                        stepIndex = currentSteps + 1,
                        uiTree = uiTree,
                        recentHistory = logs.take(5).map { "${it.action.name}: ${it.status}" },
                        screenshotJpeg = shotBytes,
                        autoFallbackEnabled = _settings.value.autoFallbackEnabled,
                        localOfflineOnly = _settings.value.localOfflineOnly,
                        toolExecutor = { dec ->
                            stepsConsumed++
                            if (dec.action == AgentActionType.DONE) {
                                recovered = dec.completionSuccess
                                recoverySummary = dec.thought.ifBlank { "Recovered via AI" }
                                ToolExecutionResult(ok = dec.completionSuccess, status = if (dec.completionSuccess) "Done" else "Failed", message = recoverySummary)
                            } else {
                                val r = AutonomousToolExecutor.executeSemanticOrGestureTool(
                                    context = context,
                                    runState = runState,
                                    decision = dec,
                                    primaryWebSandbox = primaryWebSandbox,
                                    shizukuSandbox = shizukuSandbox,
                                    registeredItemsProvider = { preferences.loadSpaceItems() }
                                )
                                if (r.ok) {
                                    recovered = true
                                    recoverySummary = r.message
                                }
                                r
                            }
                        }
                    )
                    val sendRes = unifiedAiAdapter.sendAIRequest(aiReq)
                    val response = sendRes.getOrNull()
                    if (response != null) {
                        val dec = response.outcome.decision
                        if (stepsConsumed == 0) {
                            stepsConsumed = 1
                            if (dec.action == AgentActionType.DONE) {
                                recovered = dec.completionSuccess
                                recoverySummary = dec.thought.ifBlank { "Recovered via AI" }
                            } else {
                                val r = AutonomousToolExecutor.executeSemanticOrGestureTool(
                                    context = context,
                                    runState = runState,
                                    decision = dec,
                                    primaryWebSandbox = primaryWebSandbox,
                                    shizukuSandbox = shizukuSandbox,
                                    registeredItemsProvider = { preferences.loadSpaceItems() }
                                )
                                recovered = r.ok
                                recoverySummary = r.message
                            }
                        }
                    } else {
                        recoverySummary = sendRes.exceptionOrNull()?.message ?: "AI recovery request failed"
                    }
                    val estTokens = if (response != null) 120 else 0
                    val estCost = if (response != null) 0.0005f else 0f
                    AiRecoveryResult(
                        recovered = recovered,
                        summary = recoverySummary,
                        tokensUsed = estTokens,
                        costUsd = estCost,
                        stepsConsumed = stepsConsumed.coerceAtLeast(1)
                    )
                }
            )

            dismissCheckpoint()
            updateSession(sessionId) {
                it.copy(
                    runState = outcome.finalState,
                    goalAchieved = outcome.goalAchieved,
                    currentPhase = outcome.outcomeMessage,
                    tokensUsed = outcome.tokensUsed,
                    costUsd = outcome.costUsd,
                    stepIndex = outcome.stepsExecuted,
                    actionSuccessCount = outcome.actionSuccessCount,
                    taskNotes = runState.taskNotes.toMap()
                )
            }
            if (handle.queuedTaskId.isNotBlank()) {
                val qStatus = if (outcome.goalAchieved) QueuedTaskStatus.COMPLETED else QueuedTaskStatus.FAILED
                val q = preferences.loadTaskQueue().map {
                    if (it.id == handle.queuedTaskId) it.copy(status = qStatus, resultSummary = outcome.outcomeMessage) else it
                }
                preferences.saveTaskQueue(q)
            }
            prependReport(
                SessionReport(
                    targetName = runState.currentTarget.name,
                    targetType = runState.currentTarget.type,
                    goal = workflow.name,
                    profileName = profile.name,
                    modelId = profile.modelId,
                    sandboxMode = runState.sandboxMode,
                    startedAtMs = startedAt,
                    endedAtMs = System.currentTimeMillis(),
                    outcome = outcome.outcomeMessage,
                    tokensUsed = outcome.tokensUsed,
                    costUsd = outcome.costUsd,
                    bugs = emptyList(),
                    steps = logs.toList().reversed(),
                    goalAchieved = outcome.goalAchieved,
                    actionSuccessCount = outcome.actionSuccessCount
                )
            )
        } finally {
            finishHandle(sessionId)
        }
    }

    private suspend fun runAgentLoop(
        sessionId: String,
        handle: ActiveRunHandle,
        profile: AiProfile,
        cleanGoal: String,
        maxSteps: Int,
        budget: ExecutionBudget,
        initialStepIndex: Int,
        initialTokens: Int,
        initialCost: Float,
        initialDurationMs: Long,
        initialHistory: List<String>
    ) {
        val runState = handle.runState
        var currentProfile = profile
        val activeWeb = runState.webSandbox ?: primaryWebSandbox

        if (runState.sandboxMode == SandboxMode.WEB_SANDBOX) {
            AutonomousToolExecutor.applyWebPolicy(activeWeb, runState.currentTarget) { preferences.loadSpaceItems() }
            activeWeb.activateOrSwitchTargetTab(runState.currentTarget.id, runState.currentExactUrl, preserveExistingPage = false)
        }

        var outcome = "Completed"
        val logs = mutableListOf<AgentStepLog>()
        val bugs = mutableListOf<BugFinding>()
        val recorded = mutableListOf<RecordedAction>()
        var lastShotPath = ""
        var shotsCaptured = 0
        var shotsSkipped = 0
        var lastRegressionDiff: Float? = null
        val recentHistory = initialHistory.toMutableList()
        val trajectories = rememberTrajectoriesFor(runState.currentTarget.name)
        val startedAt = System.currentTimeMillis() - initialDurationMs
        var consecutiveNoProgress = 0
        var queueCaptureNextMoment = false
        var currentTokens = initialTokens
        var currentCost = initialCost
        var actionSuccessCount = 0

        try {
            // Model-Generated Task Planning
            if (runState.taskPlan.isEmpty() && initialStepIndex == 0) {
                updateSession(sessionId) { it.copy(currentPhase = "Generating task plan...") }
                val regSummary = preferences.loadSpaceItems().joinToString(", ") { it.name }
                val uiTree = readUiTree(runState.sandboxMode, runState.webSandbox)
                val modelPlan = runCatching {
                    unifiedAiAdapter.generateTaskPlan(
                        profile = currentProfile,
                        goal = cleanGoal,
                        targetName = runState.currentTarget.name,
                        registeredSummary = regSummary,
                        uiTree = uiTree,
                        fallbackProfiles = emptyList(),
                        autoFallbackEnabled = false,
                        localOfflineOnly = false
                    )
                }.getOrDefault(emptyList())
                if (modelPlan.isNotEmpty()) {
                    runState.taskPlan.clear()
                    runState.taskPlan.addAll(modelPlan)
                    updateSession(sessionId) { it.copy(taskPlan = modelPlan) }
                }
            }

            val startStep = if (initialStepIndex > 0) initialStepIndex else 1
            for (step in startStep..budget.maxSteps) {
                while (handle.isPaused && coroutineContext.isActive) {
                    delay(300L)
                }
                if (!coroutineContext.isActive) {
                    outcome = "Cancelled by user"
                    break
                }

                val currentSettings = _settings.value
                val elapsedSec = (System.currentTimeMillis() - startedAt) / 1000L
                if (elapsedSec >= budget.maxDurationSeconds) {
                    outcome = "Reached session duration budget (${budget.maxDurationSeconds}s)"
                    dismissCheckpoint()
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.INCOMPLETE, goalAchieved = false, currentPhase = "Incomplete (duration budget reached)")
                    }
                    break
                }
                if (currentTokens >= budget.maxTokens || currentCost >= budget.maxCostUsd) {
                    outcome = "Reached token/cost budget limit"
                    dismissCheckpoint()
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.INCOMPLETE, goalAchieved = false, currentPhase = "Incomplete (token budget reached)")
                    }
                    break
                }

                updateSession(sessionId) {
                    it.copy(
                        stepIndex = step,
                        currentPhase = "Observing interface (step $step/$maxSteps)...",
                        runState = AgentRunState.RUNNING,
                        currentUrlOrPackage = runState.currentExactUrl
                    )
                }
                updateForegroundNotification()

                val rawElements = readUiTree(runState.sandboxMode, runState.webSandbox)
                val activeSecrets = preferences.loadProfiles().flatMap { listOf(it.apiKey, it.accountId) }.filter { it.length >= 6 }
                val liveNodes = ObservationRedactor.sanitizeUiNodes(rawElements, activeSecrets)
                val beforeUiSig = liveNodes.take(20).joinToString("|") { "${it.kind}:${it.label}:${it.x},${it.y}" }.hashCode()
                updateSession(sessionId) {
                    it.copy(liveElements = liveNodes.take(40))
                }

                // Complex-screen visual understanding heuristic: capture on first step, explicit request,
                // recovery stall, or sparse DOM (e.g., canvas/image-heavy screens).
                val isComplexScreen = liveNodes.size < 3
                val forceCapture = queueCaptureNextMoment ||
                    (step == 1) ||
                    isComplexScreen ||
                    (consecutiveNoProgress >= currentSettings.maxRecoveryRetries)
                queueCaptureNextMoment = false

                var currentBytes: ByteArray? = null
                var usedScreenshot = false
                if (currentProfile.visionEnabled) {
                    val (canCapture, _) = screenshotVault.canCaptureNow(currentSettings)
                    if (forceCapture || canCapture) {
                        val captureDecision = screenshotVault.evaluateAndCapture(
                            agentKey = sessionId,
                            settings = currentSettings,
                            forceExactMoment = forceCapture,
                            captureFn = { rawCaptureBytes(runState.sandboxMode, runState.webSandbox) }
                        )
                        when (captureDecision) {
                            is CaptureDecision.Captured -> {
                                lastShotPath = captureDecision.filePath
                                currentBytes = captureDecision.bytes
                                shotsCaptured++
                                usedScreenshot = true
                            }
                            is CaptureDecision.SkippedUnchanged -> shotsSkipped++
                            is CaptureDecision.SkippedRateLimit -> shotsSkipped++
                            CaptureDecision.Failed -> shotsSkipped++
                        }
                    } else {
                        shotsSkipped++
                    }
                }

                val baseline = _baselines.value.firstOrNull { it.targetId == runState.currentTarget.id }
                if (baseline != null && currentBytes != null) {
                    screenshotVault.compareWithBaseline(baseline.imagePath, currentBytes)?.let { (diff, _) ->
                        lastRegressionDiff = diff
                        if (diff >= currentSettings.visualRegressionThresholdPercent) {
                            bugs.add(
                                0,
                                BugFinding(
                                    stepIndex = step,
                                    severity = BugSeverity.HIGH,
                                    summary = "Visual regression ${"%.1f".format(diff)}% vs baseline '${baseline.label}'",
                                    detail = "Visual divergence on ${runState.currentTarget.name} exceeds threshold ${currentSettings.visualRegressionThresholdPercent}%.",
                                    screenshotPath = lastShotPath,
                                    stepsToReproduce = recentHistory.takeLast(5)
                                )
                            )
                        }
                    }
                }

                updateSession(sessionId) {
                    it.copy(
                        currentPhase = "Model reasoning...",
                        screenshotsCaptured = shotsCaptured,
                        screenshotsSkipped = shotsSkipped,
                        tokensSavedEstimate = shotsSkipped * 1000,
                        lastScreenshotPath = lastShotPath,
                        lastRegressionDiff = lastRegressionDiff
                    )
                }

                val steeringBatch = mutableListOf<String>()
                while (true) {
                    val h = handle.pendingSteeringHints.poll() ?: break
                    steeringBatch.add(h)
                }
                updateSession(sessionId) { it.copy(pendingSteeringCount = 0) }

                val registeredItems = preferences.loadSpaceItems()
                val registeredSummary = registeredItems.joinToString(", ") { "${it.name} (${it.type.name}: ${it.target})" }
                val stackSummary = runState.targetStack.joinToString(" -> ") { "${it.item.name} (${it.exactUrl})" }
                val notesSummary = if (runState.taskNotes.isNotEmpty()) {
                    runState.taskNotes.entries.joinToString("; ") { "${it.key}=${it.value}" }
                } else ""
                val enrichedGoal = buildString {
                    appendLine(cleanGoal)
                    appendLine("Step: $step/$maxSteps | Target: ${runState.currentTarget.name} (${runState.currentExactUrl})")
                    if (runState.taskPlan.isNotEmpty()) appendLine("Plan: ${runState.taskPlan.joinToString(" -> ")}")
                    if (stackSummary.isNotBlank()) appendLine("App Stack: $stackSummary")
                    if (registeredSummary.isNotBlank()) appendLine("Registered Apps/Sites: $registeredSummary")
                    if (notesSummary.isNotBlank()) appendLine("Task Notes: $notesSummary")
                    if (runState.lastVerifiedSummary.isNotBlank()) appendLine("Last Verified: ${runState.lastVerifiedSummary}")
                    if (steeringBatch.isNotEmpty()) appendLine("User Steering: ${steeringBatch.joinToString(" | ")}")
                }.trim()

                val fallbackProfiles = if (currentSettings.autoFallbackEnabled) {
                    preferences.loadProfiles().filter { it.id != currentProfile.id && it.fallbackEnabled }
                } else emptyList()

                val extraBugSummaries = mutableListOf<String>()
                var toolBugReported = false
                var toolExecutedStatus: String? = null
                var toolExecutedOk = false

                val request = UnifiedAiRequest(
                    messages = listOf(UnifiedAiMessage(role = "user", text = enrichedGoal)),
                    provider = currentProfile.provider,
                    profile = currentProfile,
                    model = currentProfile.modelId,
                    goal = enrichedGoal,
                    targetName = runState.currentTarget.name,
                    stepIndex = step,
                    uiTree = liveNodes,
                    recentHistory = recentHistory,
                    screenshotJpeg = currentBytes,
                    screenshotNote = if (isComplexScreen && currentBytes != null) "Complex/sparse DOM — rely on screenshot vision." else "",
                    fewShotHints = trajectories,
                    fallbackProfiles = fallbackProfiles,
                    autoFallbackEnabled = currentSettings.autoFallbackEnabled,
                    localOfflineOnly = currentSettings.localOfflineOnly,
                    toolExecutor = { toolDecision ->
                        val res = executeToolWithVerification(
                            sessionId = sessionId,
                            handle = handle,
                            step = step,
                            beforeUiSig = beforeUiSig,
                            toolDecision = toolDecision,
                            recentHistory = recentHistory,
                            currentSettings = currentSettings,
                            bugs = bugs,
                            extraBugSummaries = extraBugSummaries,
                            onShotCaptured = { p ->
                                lastShotPath = p
                                shotsCaptured++
                            },
                            onBugReported = { toolBugReported = true },
                            onCaptureMomentQueued = { queueCaptureNextMoment = true },
                            onExecuted = { st, _ -> toolExecutedStatus = st }
                        )
                        toolExecutedOk = res.ok
                        res
                    }
                )

                val sendResult = unifiedAiAdapter.sendAIRequest(request)
                if (sendResult.isFailure) {
                    val errMsg = sendResult.exceptionOrNull()?.message ?: "AI request failed"
                    outcome = "Error: $errMsg"
                    updateSession(sessionId) {
                        it.copy(
                            runState = AgentRunState.FAILED,
                            goalAchieved = false,
                            lastError = errMsg,
                            currentPhase = "Error: ${errMsg.take(80)}"
                        )
                    }
                    break
                }

                val unifiedResponse = sendResult.getOrThrow()
                if (unifiedResponse.answeredByProfile.id != currentProfile.id) {
                    currentProfile = unifiedResponse.answeredByProfile
                    updateSession(sessionId) { it.copy(activeProfileName = currentProfile.name) }
                }

                val toolOutcome = unifiedResponse.outcome
                val decision = toolOutcome.decision
                currentTokens += if (currentBytes != null) 450 else 180
                currentCost += if (currentBytes != null) 0.001f else 0.0004f

                val sig = AutonomousToolExecutor.buildActionSignature(decision, beforeUiSig)
                val wasDuplicate = sig == runState.lastActionSignature
                if (wasDuplicate) {
                    runState.consecutiveDuplicateActions++
                } else {
                    runState.lastActionSignature = sig
                    runState.consecutiveDuplicateActions = 0
                }
                var execStatus: String
                val stepHasRecovery = false

                if (toolOutcome.executedViaTool) {
                    execStatus = toolOutcome.executionResult?.status ?: toolExecutedStatus ?: "Executed"
                    if (toolOutcome.executionResult?.ok == true || toolExecutedOk || decision.action == AgentActionType.DONE) {
                        actionSuccessCount++
                    }
                } else {
                    val singleResult = executeToolWithVerification(
                        sessionId = sessionId,
                        handle = handle,
                        step = step,
                        beforeUiSig = beforeUiSig,
                        toolDecision = decision,
                        recentHistory = recentHistory,
                        currentSettings = currentSettings,
                        bugs = bugs,
                        extraBugSummaries = extraBugSummaries,
                        onShotCaptured = { p ->
                            lastShotPath = p
                            shotsCaptured++
                        },
                        onBugReported = { toolBugReported = true },
                        onCaptureMomentQueued = { queueCaptureNextMoment = true },
                        onExecuted = { _, _ -> }
                    )
                    execStatus = singleResult.status
                    if (singleResult.ok) {
                        actionSuccessCount++
                    }
                }

                if (wasDuplicate && decision.action !in listOf(AgentActionType.WAIT, AgentActionType.DONE, AgentActionType.UPDATE_TASK_PLAN)) {
                    consecutiveNoProgress++
                } else if (execStatus.startsWith("Failed")) {
                    consecutiveNoProgress++
                } else {
                    consecutiveNoProgress = 0
                }

                val nativeToolUsed = toolOutcome.traces.any { it.usedNativeToolCall }
                val baseTargetDesc = formatTargetInfo(runState.sandboxMode, decision)
                val targetDesc = if (nativeToolUsed) {
                    "tool:${decision.action.name.lowercase()} $baseTargetDesc"
                } else {
                    baseTargetDesc
                }
                val combinedThought = ObservationRedactor.redact(
                    buildString {
                        append(decision.thought.ifBlank { toolOutcome.modelFinalReply })
                        if (toolOutcome.modelFinalReply.isNotBlank() &&
                            decision.thought.isNotBlank() &&
                            toolOutcome.modelFinalReply != decision.thought
                        ) {
                            append(" — ")
                            append(toolOutcome.modelFinalReply.take(160))
                        }
                        if (extraBugSummaries.isNotEmpty() && !toolBugReported) {
                            append(" [Bug: ${extraBugSummaries.joinToString(", ")}]")
                        }
                    }.trim(),
                    activeSecrets
                )

                logs.add(
                    0,
                    AgentStepLog(
                        stepIndex = step,
                        action = decision.action,
                        thought = combinedThought,
                        targetInfo = targetDesc,
                        status = execStatus,
                        screenshotUsed = usedScreenshot,
                        isRecovery = stepHasRecovery
                    )
                )
                recentHistory.add("Step $step: ${decision.action.name} $targetDesc — ${combinedThought.take(75)}")

                if (decision.action in RECORDABLE_ACTIONS) {
                    recorded.add(
                        RecordedAction(
                            action = decision.action,
                            x = decision.x,
                            y = decision.y,
                            x2 = decision.x2,
                            y2 = decision.y2,
                            text = ObservationRedactor.redactTextForToolLog(decision.action.name, decision.text, activeSecrets),
                            durationMs = decision.durationMs,
                            delayAfterMs = 850L,
                            note = decision.thought.take(60)
                        )
                    )
                }

                updateSession(sessionId) {
                    it.copy(
                        latestThought = combinedThought,
                        logs = logs.toList(),
                        bugs = bugs.toList(),
                        screenshotsCaptured = shotsCaptured,
                        screenshotsSkipped = shotsSkipped,
                        tokensSavedEstimate = shotsSkipped * 1000,
                        tokensUsed = currentTokens,
                        costUsd = currentCost,
                        lastScreenshotPath = lastShotPath,
                        lastRegressionDiff = lastRegressionDiff,
                        activeTarget = runState.currentTarget,
                        sandboxMode = runState.sandboxMode,
                        appStackNames = runState.targetStack.map { s -> s.item.name },
                        taskNotes = runState.taskNotes.toMap(),
                        taskPlan = runState.taskPlan.toList(),
                        lastVerifiedSummary = runState.lastVerifiedSummary,
                        actionSuccessCount = actionSuccessCount,
                        currentUrlOrPackage = runState.currentExactUrl
                    )
                }

                val currTarget = runState.currentTarget
                val cp = ActiveSessionCheckpoint(
                    targetId = currTarget.id,
                    targetName = currTarget.name,
                    targetType = currTarget.type,
                    targetAddress = currTarget.target,
                    componentName = currTarget.componentName,
                    profileId = currentProfile.id,
                    goal = cleanGoal,
                    nextStepIndex = step + 1,
                    maxSteps = budget.maxSteps,
                    recentHistory = recentHistory.takeLast(6),
                    tokensUsed = currentTokens,
                    costUsd = currentCost,
                    elapsedDurationMs = System.currentTimeMillis() - startedAt,
                    exactUrl = runState.currentExactUrl,
                    tabKey = runState.currentTabKey,
                    appStackIds = runState.targetStack.map { it.item.id },
                    appStackEntries = runState.targetStack.toList(),
                    variables = runState.variables.toMap(),
                    taskNotes = runState.taskNotes.toMap(),
                    taskPlan = runState.taskPlan.toList()
                )
                _savedCheckpoint.value = cp
                preferences.saveCheckpoint(cp)

                if (decision.action == AgentActionType.DONE) {
                    val isSuccess = decision.completionSuccess
                    outcome = if (isSuccess) "Completed: ${decision.thought.ifBlank { "Goal finished" }}" else "Failed: ${decision.thought.ifBlank { "Goal not achieved" }}"
                    if (isSuccess) {
                        preferences.saveTrajectory(
                            TrajectoryMemory(
                                targetName = currTarget.name,
                                goal = cleanGoal,
                                stepSummary = recentHistory.takeLast(5)
                            )
                        )
                    }
                    dismissCheckpoint()
                    val finalRunState = if (isSuccess) AgentRunState.COMPLETED else AgentRunState.FAILED
                    updateSession(sessionId) {
                        it.copy(
                            runState = finalRunState,
                            goalAchieved = isSuccess,
                            currentPhase = if (isSuccess) "Session completed" else "Session failed"
                        )
                    }
                    break
                }

                if (step >= budget.maxSteps) {
                    outcome = "Reached max step limit (${budget.maxSteps})"
                    dismissCheckpoint()
                    updateSession(sessionId) {
                        it.copy(
                            runState = AgentRunState.INCOMPLETE,
                            goalAchieved = false,
                            currentPhase = "Incomplete (step limit reached)"
                        )
                    }
                    break
                }

                delay(Random.nextLong(200L, 500L))
            }
        } finally {
            val finalSnap = _sessions.value.firstOrNull { it.sessionId == sessionId }
            val endTarget = runState.currentTarget
            if (logs.isNotEmpty() || bugs.isNotEmpty() || outcome.startsWith("Error")) {
                prependReport(
                    SessionReport(
                        targetName = endTarget.name,
                        targetType = endTarget.type,
                        goal = cleanGoal,
                        profileName = currentProfile.name,
                        modelId = currentProfile.modelId,
                        sandboxMode = runState.sandboxMode,
                        startedAtMs = startedAt,
                        endedAtMs = System.currentTimeMillis(),
                        outcome = outcome,
                        tokensSavedEstimate = shotsSkipped * 1000,
                        tokensUsed = finalSnap?.tokensUsed ?: currentTokens,
                        costUsd = finalSnap?.costUsd ?: currentCost,
                        screenshotsCaptured = shotsCaptured,
                        screenshotsSkipped = shotsSkipped,
                        regressionDiffPercent = lastRegressionDiff,
                        bugs = bugs.toList(),
                        steps = logs.toList().reversed(),
                        recordedActions = recorded.toList(),
                        goalAchieved = finalSnap?.goalAchieved ?: false,
                        actionSuccessCount = actionSuccessCount
                    )
                )
            }
            finishHandle(sessionId)
        }
    }

    private suspend fun executeToolWithVerification(
        sessionId: String,
        handle: ActiveRunHandle,
        step: Int,
        beforeUiSig: Int,
        toolDecision: AgentDecision,
        recentHistory: List<String>,
        currentSettings: EngineSettings,
        bugs: MutableList<BugFinding>,
        extraBugSummaries: MutableList<String>,
        onShotCaptured: (String) -> Unit,
        onBugReported: () -> Unit,
        onCaptureMomentQueued: () -> Unit,
        onExecuted: (String, Boolean) -> Unit
    ): ToolExecutionResult {
        val runState = handle.runState
        updateSession(sessionId) {
            it.copy(
                currentPhase = "Tool: ${toolDecision.action.name}",
                latestThought = toolDecision.thought,
                lastReticleX = if (toolDecision.action in POINTER_ACTIONS) toolDecision.x else null,
                lastReticleY = if (toolDecision.action in POINTER_ACTIONS) toolDecision.y else null
            )
        }
        return when (toolDecision.action) {
            AgentActionType.CAPTURE_MOMENT -> {
                onCaptureMomentQueued()
                ToolExecutionResult(
                    ok = true,
                    status = "Queued",
                    message = "Fresh exact-moment screenshot queued for the next step."
                )
            }
            AgentActionType.REPORT_BUG -> {
                onBugReported()
                val shot = if (screenshotVault.canCaptureNow(currentSettings).first) {
                    screenshotVault.evaluateAndCapture(
                        agentKey = sessionId,
                        settings = currentSettings,
                        forceExactMoment = true,
                        captureFn = { rawCaptureBytes(runState.sandboxMode, runState.webSandbox) }
                    )
                } else null
                val path = (shot as? CaptureDecision.Captured)?.filePath.orEmpty()
                if (path.isNotBlank()) onShotCaptured(path)
                val summary = toolDecision.bugSummary.ifBlank { toolDecision.thought.take(90) }
                val bug = BugFinding(
                    stepIndex = step,
                    severity = BugSeverity.fromRaw(toolDecision.bugSeverity),
                    summary = summary,
                    detail = toolDecision.thought,
                    screenshotPath = path,
                    stepsToReproduce = recentHistory.takeLast(5)
                )
                bugs.add(0, bug)
                extraBugSummaries.add("${bug.severity.label}: $summary")
                ToolExecutionResult(ok = true, status = "Bug logged", message = "Recorded ${bug.severity.label} bug: $summary")
            }
            AgentActionType.DONE -> {
                ToolExecutionResult(
                    ok = true,
                    status = if (toolDecision.completionSuccess) "Done" else "Done (failed)",
                    message = "Goal finished: ${toolDecision.thought.ifBlank { if (toolDecision.completionSuccess) "success" else "failed" }}"
                )
            }
            else -> {
                val baseResult = AutonomousToolExecutor.executeSemanticOrGestureTool(
                    context = context,
                    runState = runState,
                    decision = toolDecision,
                    primaryWebSandbox = primaryWebSandbox,
                    shizukuSandbox = shizukuSandbox,
                    registeredItemsProvider = { preferences.loadSpaceItems() }
                )
                var status = baseResult.status
                var changed = baseResult.uiChanged
                var afterSummary = baseResult.afterUiSummary

                if (baseResult.ok && toolDecision.action in VERIFY_ACTIONS) {
                    delay(280L)
                    val afterNodes = ObservationRedactor.sanitizeUiNodes(
                        readUiTree(runState.sandboxMode, runState.webSandbox)
                    )
                    val afterUiSig = afterNodes.take(20).joinToString("|") { "${it.kind}:${it.label}:${it.x},${it.y}" }.hashCode()
                    updateSession(sessionId) {
                        it.copy(
                            liveElements = afterNodes.take(40),
                            activeTarget = runState.currentTarget,
                            sandboxMode = runState.sandboxMode,
                            appStackNames = runState.targetStack.map { s -> s.item.name },
                            taskNotes = runState.taskNotes.toMap()
                        )
                    }
                    changed = changed || (afterUiSig != beforeUiSig)
                    if (afterSummary.isBlank()) {
                        afterSummary = afterNodes.take(15)
                            .joinToString("; ") { "[${it.index}] [${it.kind}] \"${it.label.take(30)}\" @(${it.x},${it.y})" }
                    }
                    status = if (changed) "$status • verified" else "$status • no UI change"
                }
                onExecuted(status, changed)
                baseResult.copy(status = status, uiChanged = changed, afterUiSummary = afterSummary)
            }
        }
    }

    // --- McpBridgeDelegate & ControllerBridgeDelegate Implementation ---

    override fun getMachineReadableDocsJson(): JSONObject =
        AuraToolCatalog.buildMachineReadableDocsJson()

    override fun listRegisteredAppsJson(): JSONArray {
        val arr = JSONArray()
        preferences.loadSpaceItems().forEach { item ->
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("type", item.type.name)
                    .put("target", item.target)
            )
        }
        return arr
    }

    override fun getStatusJson(): JSONObject = getFullStateJson()

    override fun getFullStateJson(sessionId: String?): JSONObject {
        val targetSessionId = sessionId ?: _selectedSessionId.value ?: _sessions.value.firstOrNull()?.sessionId
        val snap = _sessions.value.firstOrNull { it.sessionId == targetSessionId } ?: _snapshot.value
        return JSONObject().apply {
            put("sessionId", snap.sessionId)
            put("runState", snap.runState.name)
            put("sandboxMode", snap.sandboxMode.name)
            put("activeTarget", snap.activeTarget?.name.orEmpty())
            put("currentUrlOrPackage", snap.currentUrlOrPackage)
            put("stepIndex", snap.stepIndex)
            put("maxSteps", snap.maxSteps)
            put("currentPhase", snap.currentPhase)
            put("latestThought", snap.latestThought)
            put("tokensUsed", snap.tokensUsed)
            put("costUsd", snap.costUsd.toDouble())
            put("goalAchieved", snap.goalAchieved)
            put("actionSuccessCount", snap.actionSuccessCount)
            put("executionMode", snap.executionMode.name)
            put("controllerId", snap.controllerId)
            put("controllerType", snap.controllerType)
            put("appStack", JSONArray(snap.appStackNames))
            put("taskPlan", JSONArray(snap.taskPlan))
            put("taskNotes", JSONObject(snap.taskNotes))
            val els = JSONArray()
            snap.liveElements.take(30).forEach { n ->
                els.put(
                    JSONObject()
                        .put("index", n.index)
                        .put("kind", n.kind)
                        .put("label", n.label)
                        .put("x", n.x)
                        .put("y", n.y)
                )
            }
            put("liveElements", els)
        }
    }

    override suspend fun captureScreenshotBase64Json(): JSONObject {
        val activeHandle = _selectedSessionId.value?.let { handles[it] } ?: handles.values.firstOrNull()
        val mode = activeHandle?.runState?.sandboxMode ?: SandboxMode.WEB_SANDBOX
        val web = activeHandle?.runState?.webSandbox ?: primaryWebSandbox
        val bytes = rawCaptureBytes(mode, web)
        return if (bytes != null && bytes.isNotEmpty()) {
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            JSONObject().put("ok", true).put("mimeType", "image/jpeg").put("base64", b64)
        } else {
            JSONObject().put("ok", false).put("error", "Screenshot capture returned empty bytes")
        }
    }

    override fun startTask(targetQuery: String, goal: String, maxSteps: Int): JSONObject {
        val items = preferences.loadSpaceItems()
        val route = ApplicationRouter.resolveTarget(targetQuery, items, context.packageManager)
        val matched = when (route) {
            is RouteResolution.MatchedWeb -> route.item
            is RouteResolution.MatchedApp -> route.item
            is RouteResolution.BlockedUnregistered -> {
                return JSONObject().put("ok", false).put("error", route.reason)
            }
        }
        val profiles = preferences.loadProfiles()
        val profile = preferences.getSelectedProfileId()?.let { id -> profiles.firstOrNull { it.id == id } }
            ?: profiles.firstOrNull()
            ?: return JSONObject().put("ok", false).put("error", "No AI profile configured")
        val sid = startSession(matched, profile, goal, maxSteps.coerceIn(3, 1000))
        return JSONObject()
            .put("ok", true)
            .put("sessionId", sid)
            .put("target", matched.name)
    }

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
    ): JSONObject {
        if (enqueueOnly) {
            val task = QueuedTask(
                controllerId = controllerId,
                controllerType = ControllerType.fromRaw(controllerType),
                mode = mode,
                targetQuery = targetQuery,
                goal = goal,
                workflowId = workflowId,
                variables = variables,
                budget = budget
            )
            val q = preferences.loadTaskQueue() + task
            preferences.saveTaskQueue(q)
            return JSONObject().put("ok", true).put("enqueued", true).put("taskId", task.id)
        }
        val items = preferences.loadSpaceItems()
        val route = ApplicationRouter.resolveTarget(targetQuery, items, context.packageManager)
        val matched = when (route) {
            is RouteResolution.MatchedWeb -> route.item
            is RouteResolution.MatchedApp -> route.item
            is RouteResolution.BlockedUnregistered -> {
                return JSONObject().put("ok", false).put("error", route.reason)
            }
        }
        val workflow = if (workflowId.isNotBlank()) {
            preferences.loadWorkflows().firstOrNull { it.id == workflowId }
        } else null
        val profiles = preferences.loadProfiles()
        val profile = preferences.getSelectedProfileId()?.let { id -> profiles.firstOrNull { it.id == id } }
            ?: profiles.firstOrNull()
            ?: AiProfile(id = "default_gemini", name = "Gemini", provider = AiProvider.GEMINI)

        val sid = startSessionInternal(
            target = matched,
            profile = profile,
            goal = goal.ifBlank { workflow?.name ?: "Execute controlled task" },
            budget = budget,
            workflow = workflow,
            initialVariables = variables,
            executionMode = mode,
            controllerId = controllerId,
            controllerType = controllerType
        )
        return JSONObject().put("ok", true).put("sessionId", sid).put("target", matched.name)
    }

    override suspend fun executeToolCall(toolName: String, args: JSONObject): JSONObject =
        executeControlledCommand("mcp_client", "MCP_CLIENT", toolName, args)

    override suspend fun executeControlledCommand(
        controllerId: String,
        controllerType: String,
        toolName: String,
        args: JSONObject
    ): JSONObject {
        val (allowed, holder) = coordinator.verifyMutationAllowed(controllerId)
        if (!allowed && AuraToolCatalog.isMutatingAction(toolName)) {
            return JSONObject()
                .put("ok", false)
                .put("error", "Action blocked: active controller lease held by ${holder?.controllerId}")
        }
        val decision = AuraToolCatalog.parseDecisionFromToolArgs(toolName, args)
        val activeHandle = _selectedSessionId.value?.let { handles[it] } ?: handles.values.firstOrNull()
        val runState = activeHandle?.runState ?: run {
            val fallbackTarget = preferences.loadSpaceItems().firstOrNull()
                ?: return JSONObject().put("ok", false).put("error", "No registered Space items available")
            AutonomousRunState(fallbackTarget, resolveSandboxMode(fallbackTarget), primaryWebSandbox)
        }
        val res = AutonomousToolExecutor.executeSemanticOrGestureTool(
            context = context,
            runState = runState,
            decision = decision,
            primaryWebSandbox = primaryWebSandbox,
            shizukuSandbox = shizukuSandbox,
            registeredItemsProvider = { preferences.loadSpaceItems() }
        )
        return AuraToolCatalog.toRestResponseObject(res)
    }

    override fun listWorkflowsJson(): JSONArray {
        val arr = JSONArray()
        preferences.loadWorkflows().forEach { arr.put(it.toJson()) }
        return arr
    }

    override fun saveWorkflowJson(workflowJson: JSONObject): JSONObject {
        val workflow = BotWorkflow.fromJson(workflowJson)
        val current = preferences.loadWorkflows().filterNot { it.id == workflow.id }
        val updated = current + workflow
        preferences.saveWorkflows(updated)
        return JSONObject().put("ok", true).put("workflowId", workflow.id).put("name", workflow.name)
    }

    override fun deleteWorkflowJson(workflowId: String): JSONObject {
        val current = preferences.loadWorkflows()
        val updated = current.filterNot { it.id == workflowId }
        preferences.saveWorkflows(updated)
        return JSONObject().put("ok", true).put("workflowId", workflowId)
    }

    override fun runWorkflowNow(
        workflowId: String,
        controllerId: String,
        controllerType: String,
        variablesOverride: Map<String, String>
    ): JSONObject {
        val workflow = preferences.loadWorkflows().firstOrNull { it.id == workflowId }
            ?: return JSONObject().put("ok", false).put("error", "Workflow not found: $workflowId")
        val items = preferences.loadSpaceItems()
        val route = ApplicationRouter.resolveTarget(workflow.targetQuery, items, context.packageManager)
        val matched = when (route) {
            is RouteResolution.MatchedWeb -> route.item
            is RouteResolution.MatchedApp -> route.item
            is RouteResolution.BlockedUnregistered -> {
                return JSONObject().put("ok", false).put("error", route.reason)
            }
        }
        val profiles = preferences.loadProfiles()
        val profile = preferences.getSelectedProfileId()?.let { id -> profiles.firstOrNull { it.id == id } }
            ?: profiles.firstOrNull()
            ?: AiProfile(id = "default_gemini", name = "Gemini", provider = AiProvider.GEMINI)

        val mergedVars = workflow.variables + variablesOverride
        val sid = startSessionInternal(
            target = matched,
            profile = profile,
            goal = workflow.name,
            budget = workflow.budget,
            workflow = workflow,
            initialVariables = mergedVars,
            executionMode = workflow.mode,
            controllerId = controllerId,
            controllerType = controllerType
        )
        return JSONObject().put("ok", true).put("sessionId", sid).put("workflowId", workflow.id)
    }

    override fun listQueueJson(): JSONArray {
        val arr = JSONArray()
        preferences.loadTaskQueue().forEach { arr.put(it.toJson()) }
        return arr
    }

    override fun enqueueTaskJson(taskJson: JSONObject): JSONObject {
        val task = QueuedTask.fromJson(taskJson)
        val current = preferences.loadTaskQueue().filterNot { it.id == task.id }
        val updated = current + task
        preferences.saveTaskQueue(updated)
        processTaskQueue()
        return JSONObject().put("ok", true).put("taskId", task.id).put("queueSize", updated.size)
    }

    override fun cancelQueuedOrActiveTask(taskOrSessionId: String, controllerId: String): JSONObject {
        val queue = preferences.loadTaskQueue()
        val inQueue = queue.firstOrNull { it.id == taskOrSessionId }
        if (inQueue != null) {
            val updated = queue.map { if (it.id == taskOrSessionId) it.copy(status = QueuedTaskStatus.CANCELLED) else it }
            preferences.saveTaskQueue(updated)
            return JSONObject().put("ok", true).put("type", "queue_task_cancelled")
        }
        val handle = handles[taskOrSessionId]
        if (handle != null) {
            stopSession(taskOrSessionId, saveReport = true)
            return JSONObject().put("ok", true).put("type", "active_session_stopped")
        }
        return JSONObject().put("ok", false).put("error", "Task or session not found: $taskOrSessionId")
    }

    override fun pauseControlledSession(sessionId: String?, controllerId: String): JSONObject {
        val sid = sessionId ?: _selectedSessionId.value ?: return JSONObject().put("ok", false).put("error", "No active session")
        pauseSession(sid)
        return JSONObject().put("ok", true).put("sessionId", sid).put("status", "paused")
    }

    override fun resumeControlledSession(sessionId: String?, controllerId: String): JSONObject {
        val sid = sessionId ?: _selectedSessionId.value ?: return JSONObject().put("ok", false).put("error", "No active session")
        resumeSession(sid)
        return JSONObject().put("ok", true).put("sessionId", sid).put("status", "resumed")
    }

    override fun cancelControlledSession(sessionId: String?, controllerId: String): JSONObject {
        val sid = sessionId ?: _selectedSessionId.value ?: return JSONObject().put("ok", false).put("error", "No active session")
        stopSession(sid, saveReport = true)
        return JSONObject().put("ok", true).put("sessionId", sid).put("status", "cancelled")
    }

    override fun modifyControlledSession(sessionId: String?, patchJson: JSONObject, controllerId: String): JSONObject {
        val sid = sessionId ?: _selectedSessionId.value ?: return JSONObject().put("ok", false).put("error", "No active session")
        val handle = handles[sid] ?: return JSONObject().put("ok", false).put("error", "Session handle not active")
        if (patchJson.has("maxSteps")) {
            val newSteps = patchJson.optInt("maxSteps")
            updateSession(sid) { it.copy(maxSteps = newSteps) }
        }
        if (patchJson.has("goal")) {
            val newGoal = patchJson.optString("goal")
            handle.runState.taskPlan.add("Modified goal: $newGoal")
        }
        if (patchJson.has("variables")) {
            val varsObj = patchJson.optJSONObject("variables")
            varsObj?.keys()?.forEach { k -> handle.runState.variables[k] = varsObj.optString(k) }
        }
        return JSONObject().put("ok", true).put("sessionId", sid)
    }

    override fun acquireControllerLease(
        controllerId: String,
        controllerType: String,
        sessionId: String,
        ttlMs: Long
    ): JSONObject {
        val ctype = ControllerType.fromRaw(controllerType)
        val result = coordinator.acquireLease(controllerId, ctype, sessionId, ttlMs)
        return when (result) {
            is LeaseAcquireResult.Acquired -> JSONObject().put("ok", true).put("lease", result.lease.toJson())
            is LeaseAcquireResult.Conflict -> JSONObject().put("ok", false).put("error", "Lease held by ${result.activeLease.controllerId}").put("activeLease", result.activeLease.toJson())
        }
    }

    override fun releaseControllerLease(controllerId: String): JSONObject {
        val ok = coordinator.releaseLease(controllerId)
        return JSONObject().put("ok", ok)
    }

    override fun getControllerLeaseJson(): JSONObject {
        val current = coordinator.currentLease()
        return if (current != null) {
            JSONObject().put("ok", true).put("hasLease", true).put("lease", current.toJson())
        } else {
            JSONObject().put("ok", true).put("hasLease", false)
        }
    }

    override fun dispatchExternalEvent(eventName: String, payload: JSONObject): JSONObject {
        val workflows = preferences.loadWorkflows().filter { wf ->
            wf.enabled && wf.triggers.any { trig ->
                trig.enabled && trig.type == com.auraspace.app.model.TriggerType.WEBHOOK_EVENT &&
                    (trig.eventName.equals(eventName, ignoreCase = true) || trig.matchPattern.equals(eventName, ignoreCase = true))
            }
        }
        val queuedIds = JSONArray()
        val vars = buildMap {
            payload.keys().forEach { k -> put(k, payload.optString(k)) }
        }
        workflows.forEach { wf ->
            val task = QueuedTask(
                controllerId = "webhook_event",
                controllerType = ControllerType.REST_BOT,
                mode = wf.mode,
                targetQuery = wf.targetQuery,
                goal = wf.name,
                workflowId = wf.id,
                variables = wf.variables + vars,
                budget = wf.budget
            )
            val current = preferences.loadTaskQueue()
            preferences.saveTaskQueue(current + task)
            queuedIds.put(task.id)
        }
        processTaskQueue()
        return JSONObject()
            .put("ok", true)
            .put("triggeredWorkflows", workflows.size)
            .put("queuedTaskIds", queuedIds)
    }

    override fun registerDynamicProviderJson(providerJson: JSONObject): JSONObject {
        val id = providerJson.optString("id").ifBlank { "prov_${UUID.randomUUID().toString().take(6)}" }
        val name = providerJson.optString("name", "Custom Provider")
        val rawProvider = providerJson.optString("provider", "OPENAI").trim().uppercase()
        val providerType = AiProvider.values().firstOrNull {
            it.name == rawProvider || it.displayName.equals(rawProvider, ignoreCase = true)
        } ?: AiProvider.OPENAI
        val modelId = providerJson.optString("modelId", "default")
        val baseUrl = providerJson.optString("baseUrl", "")
        val apiKey = providerJson.optString("apiKey", "")
        val newProfile = AiProfile(
            id = id,
            name = name,
            provider = providerType,
            modelId = modelId,
            baseUrl = baseUrl,
            apiKey = apiKey
        )
        preferences.saveOrUpdateProfile(newProfile)
        return JSONObject().put("ok", true).put("profileId", id)
    }

    fun replayScript(script: ReplayScript): String {
        val target = SpaceItem(
            id = script.targetId.ifBlank { "replay_${script.id}" },
            name = script.targetName,
            type = script.targetType,
            target = script.targetAddress,
            componentName = script.componentName
        )
        val workflow = BotWorkflow(
            id = "replay_${script.id}",
            name = script.name,
            targetQuery = target.name,
            mode = ExecutionMode.BOT_ONLY,
            steps = script.actions.map { act ->
                com.auraspace.app.model.WorkflowNode.ActionStep(
                    label = act.note.ifBlank { act.action.name },
                    action = act.action,
                    text = act.text,
                    x = act.x,
                    y = act.y,
                    x2 = act.x2,
                    y2 = act.y2,
                    durationMs = act.durationMs
                )
            },
            budget = ExecutionBudget(
                maxSteps = script.actions.size.coerceAtLeast(1) + 5,
                maxDurationSeconds = _settings.value.maxSessionDurationSeconds
            )
        )
        val profile = preferences.loadProfiles().firstOrNull()
            ?: AiProfile(id = "replay_bot", name = "Replay Bot", provider = AiProvider.OFFLINE_HEURISTIC)
        return startSessionInternal(
            target = target,
            profile = profile,
            goal = "Replay ${script.name}",
            budget = workflow.budget,
            workflow = workflow,
            executionMode = ExecutionMode.BOT_ONLY,
            controllerId = "local_replay",
            controllerType = "UI_USER"
        )
    }

    override fun registerEventSink(id: String, sink: (JSONObject) -> Unit) {
        eventSinks[id] = sink
    }

    override fun unregisterEventSink(id: String) {
        eventSinks.remove(id)
    }

    private fun broadcastSessionEvent(sessionId: String, eventType: String, payload: JSONObject) {
        val evt = JSONObject()
            .put("sessionId", sessionId)
            .put("event", eventType)
            .put("timestamp", System.currentTimeMillis())
            .put("payload", payload)
        eventSinks.values.forEach { sink ->
            runCatching { sink(evt) }
        }
    }

    private fun rememberTrajectoriesFor(targetName: String): List<String> =
        preferences.loadTrajectories(targetName)
            .take(2)
            .map { "${it.goal.take(40)}: ${it.stepSummary.joinToString(" -> ").take(120)}" }

    fun captureBaseline(target: SpaceItem, label: String = "Default") {
        val mode = resolveSandboxMode(target)
        scope.launch {
            if (mode == SandboxMode.WEB_SANDBOX) {
                AutonomousToolExecutor.applyWebPolicy(primaryWebSandbox, target) { preferences.loadSpaceItems() }
                primaryWebSandbox.loadUrl(target.target)
            }
            val bytes = rawCaptureBytes(mode, primaryWebSandbox) ?: return@launch
            val savedPath = screenshotVault.saveBaselineImage(target.id, bytes) ?: return@launch
            val entry = VisualBaseline(
                targetId = target.id,
                targetName = target.name,
                label = label.ifBlank { "Baseline" },
                imagePath = savedPath
            )
            val updated = listOf(entry) + _baselines.value.filterNot { it.targetId == target.id }
            _baselines.value = updated
            preferences.saveBaselines(updated)
        }
    }

    fun runManualRegressionCheck(target: SpaceItem) {
        val baseline = _baselines.value.firstOrNull { it.targetId == target.id } ?: return
        val mode = resolveSandboxMode(target)
        scope.launch {
            if (mode == SandboxMode.WEB_SANDBOX) {
                AutonomousToolExecutor.applyWebPolicy(primaryWebSandbox, target) { preferences.loadSpaceItems() }
                primaryWebSandbox.loadUrl(target.target)
            }
            val currBytes = rawCaptureBytes(mode, primaryWebSandbox) ?: return@launch
            screenshotVault.compareWithBaseline(baseline.imagePath, currBytes)?.let { (diff, diffPath) ->
                _lastRegressionResult.value = RegressionCheckResult(
                    baselineId = baseline.id,
                    targetName = target.name,
                    baselineLabel = baseline.label,
                    diffPercent = diff,
                    exceededThreshold = diff >= _settings.value.visualRegressionThresholdPercent,
                    diffImagePath = diffPath
                )
            }
        }
    }

    fun deleteBaseline(id: String) {
        val target = _baselines.value.firstOrNull { it.id == id }
        target?.let { screenshotVault.deleteFileIfConfined(it.imagePath) }
        val updated = _baselines.value.filterNot { it.id == id }
        _baselines.value = updated
        preferences.saveBaselines(updated)
    }

    fun saveReportAsScript(report: SessionReport, name: String): ReplayScript? {
        if (report.recordedActions.isEmpty()) return null
        val matchedSpace = preferences.loadSpaceItems().firstOrNull { it.name == report.targetName }
        val script = ReplayScript(
            name = name.ifBlank { "${report.targetName} Flow" },
            targetId = matchedSpace?.id.orEmpty(),
            targetName = report.targetName,
            targetType = report.targetType,
            targetAddress = matchedSpace?.target.orEmpty(),
            componentName = matchedSpace?.componentName.orEmpty(),
            actions = report.recordedActions
        )
        val updated = listOf(script) + _scripts.value
        _scripts.value = updated
        preferences.saveScripts(updated)
        return script
    }

    fun deleteScript(id: String) {
        val updated = _scripts.value.filterNot { it.id == id }
        _scripts.value = updated
        preferences.saveScripts(updated)
    }

    fun sendSteeringHint(hint: String, sessionId: String? = _selectedSessionId.value): Boolean {
        val clean = hint.trim()
        if (clean.isEmpty()) return false
        val handle = sessionId?.let { handles[it] } ?: return false
        handle.pendingSteeringHints.offer(clean)
        updateSession(handle.sessionId) {
            it.copy(
                pendingSteeringCount = handle.pendingSteeringHints.size,
                currentPhase = "Steering queued..."
            )
        }
        return true
    }

    fun pauseSession(sessionId: String? = _selectedSessionId.value) {
        val handle = sessionId?.let { handles[it] } ?: return
        handle.isPaused = true
        updateSession(handle.sessionId) {
            it.copy(runState = AgentRunState.PAUSED, currentPhase = "Paused — Take over manually")
        }
        updateForegroundNotification()
    }

    fun resumeSession(sessionId: String? = _selectedSessionId.value) {
        val handle = sessionId?.let { handles[it] } ?: return
        handle.isPaused = false
        updateSession(handle.sessionId) {
            it.copy(runState = AgentRunState.RUNNING, currentPhase = "Resuming AI agent...")
        }
        updateForegroundNotification()
    }

    fun pauseAllSessions() {
        handles.keys.toList().forEach { pauseSession(it) }
    }

    fun resumeAllSessions() {
        handles.keys.toList().forEach { resumeSession(it) }
    }

    fun stopSession(sessionId: String? = _selectedSessionId.value, saveReport: Boolean = true) {
        val id = sessionId ?: return
        val handle = handles.remove(id)
        handle?.isPaused = false
        handle?.job?.cancel()
        val ws = handle?.runState?.webSandbox
        if (ws != null && ws !== primaryWebSandbox) {
            ws.detachFromHost(context)
            ws.destroy()
        }
        if (saveReport) {
            updateSession(id) { it.copy(runState = AgentRunState.STOPPED, currentPhase = "Stopped") }
        }
        updateForegroundNotification()
    }

    fun stopAllSessions(saveReport: Boolean = true) {
        handles.keys.toList().forEach { stopSession(it, saveReport = saveReport) }
        AgentForegroundService.stop(context)
    }

    fun clearReports() {
        _reports.value = emptyList()
        preferences.saveReports(emptyList())
    }

    fun resolveSandboxMode(target: SpaceItem): SandboxMode =
        AutonomousToolExecutor.resolveSandboxMode(target, shizukuSandbox)

    private suspend fun rawCaptureBytes(mode: SandboxMode, web: WebSandboxManager?): ByteArray? {
        return when (mode) {
            SandboxMode.WEB_SANDBOX -> (web ?: primaryWebSandbox).captureScreenJpeg(72)
            SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.captureScreenJpeg(72)
            SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.captureScreenJpeg(72)
            SandboxMode.REPLAY_ENGINE, SandboxMode.IDLE -> null
        }
    }

    private suspend fun readUiTree(mode: SandboxMode, web: WebSandboxManager?): List<UiNodeSummary> {
        return when (mode) {
            SandboxMode.WEB_SANDBOX -> (web ?: primaryWebSandbox).extractDomNodes()
            SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.dumpUiNodes()
            SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.extractUiNodes().orEmpty()
            SandboxMode.REPLAY_ENGINE, SandboxMode.IDLE -> emptyList()
        }
    }

    private fun formatTargetInfo(mode: SandboxMode, decision: AgentDecision): String = when (decision.action) {
        AgentActionType.CLICK_ELEMENT -> decision.elementLabel.ifBlank { decision.selector.ifBlank { "#${decision.elementIndex}" } }
        AgentActionType.FILL_FIELD -> "${decision.elementLabel.ifBlank { "#${decision.elementIndex}" }}=${ObservationRedactor.redact(decision.text).take(20)}"
        AgentActionType.OPEN_LINK, AgentActionType.SWITCH_APP -> decision.targetUrlOrApp.take(36)
        AgentActionType.NAVIGATE, AgentActionType.MANAGE_TABS_DIALOG -> decision.direction
        AgentActionType.VERIFY_STATE, AgentActionType.WAIT_FOR_CONTENT -> decision.expectedText.take(28)
        AgentActionType.RECORD_TASK_NOTE -> decision.noteKey
        AgentActionType.TAP,
        AgentActionType.DOUBLE_TAP,
        AgentActionType.LONG_PRESS,
        AgentActionType.PINCH_IN,
        AgentActionType.PINCH_OUT -> "(${decision.x.toInt()}, ${decision.y.toInt()})"
        AgentActionType.SWIPE,
        AgentActionType.FLING,
        AgentActionType.LONG_PRESS_DRAG -> "(${decision.x.toInt()},${decision.y.toInt()})→(${decision.x2.toInt()},${decision.y2.toInt()})"
        AgentActionType.SMART_SCROLL -> "${decision.direction} (${(decision.scrollAmountRatio * 100).toInt()}%)"
        AgentActionType.ELEVATED_ACTION -> "elevated:${decision.elevatedOp.ifBlank { decision.direction }}"
        AgentActionType.UPDATE_TASK_PLAN -> "plan:${decision.steps.size} steps"
        AgentActionType.TYPE_TEXT -> "\"${ObservationRedactor.redact(decision.text).take(24)}\""
        AgentActionType.REPORT_BUG -> decision.bugSeverity.uppercase()
        else -> mode.label
    }

    private fun upsertSession(snapshot: AgentUiSnapshot, makeSelected: Boolean) {
        synchronized(sessionsLock) {
            val current = _sessions.value.toMutableList()
            val idx = current.indexOfFirst { it.sessionId == snapshot.sessionId }
            if (idx >= 0) current[idx] = snapshot else current.add(0, snapshot)
            _sessions.value = current.take(MAX_VISIBLE_SESSIONS)
            if (makeSelected || _selectedSessionId.value == null) {
                _selectedSessionId.value = snapshot.sessionId
                _snapshot.value = snapshot
            }
        }
    }

    private fun updateSession(sessionId: String, transform: (AgentUiSnapshot) -> AgentUiSnapshot) {
        synchronized(sessionsLock) {
            val current = _sessions.value.toMutableList()
            val idx = current.indexOfFirst { it.sessionId == sessionId }
            if (idx < 0) return
            val updated = transform(current[idx])
            current[idx] = updated
            _sessions.value = current
            if (_selectedSessionId.value == sessionId) {
                _snapshot.value = updated
            }
        }
    }

    private fun prependReport(report: SessionReport) {
        val updated = synchronized(reportsLock) {
            val next = listOf(report) + _reports.value
            _reports.value = next
            next
        }
        preferences.saveReports(updated)
    }

    private fun finishHandle(sessionId: String) {
        val handle = handles.remove(sessionId)
        val ws = handle?.runState?.webSandbox
        if (ws != null && ws !== primaryWebSandbox) {
            ws.detachFromHost(context)
            ws.destroy()
        }
        updateSession(sessionId) { snap ->
            if (snap.runState == AgentRunState.RUNNING || snap.runState == AgentRunState.PAUSED) {
                snap.copy(runState = AgentRunState.STOPPED, currentPhase = "Stopped")
            } else {
                snap
            }
        }
        updateForegroundNotification()
    }

    private fun updateForegroundNotification() {
        val active = synchronized(sessionsLock) {
            _sessions.value.filter { it.runState == AgentRunState.RUNNING || it.runState == AgentRunState.PAUSED }
        }
        if (active.isEmpty()) {
            AgentForegroundService.stop(context)
        } else {
            val allPaused = active.all { it.runState == AgentRunState.PAUSED }
            if (active.size == 1) {
                val s = active.first()
                val label = if (s.runState == AgentRunState.PAUSED) {
                    "Paused • Step ${s.stepIndex}/${s.maxSteps}"
                } else {
                    "Step ${s.stepIndex}/${s.maxSteps} • ${s.sandboxMode.label}"
                }
                AgentForegroundService.startOrUpdate(
                    context,
                    s.activeTarget?.name ?: "Sandbox",
                    label,
                    isPaused = allPaused
                )
            } else {
                val statusText = (if (allPaused) "Paused • " else "") +
                    active.joinToString(", ") { it.activeTarget?.name ?: "App" }.take(60)
                AgentForegroundService.startOrUpdate(
                    context,
                    "${active.size} Agents",
                    statusText,
                    isPaused = allPaused
                )
            }
        }
    }

    companion object {
        private const val MAX_VISIBLE_SESSIONS = 8
        private val POINTER_ACTIONS = setOf(
            AgentActionType.TAP,
            AgentActionType.DOUBLE_TAP,
            AgentActionType.LONG_PRESS,
            AgentActionType.LONG_PRESS_DRAG,
            AgentActionType.SWIPE,
            AgentActionType.FLING,
            AgentActionType.PINCH_IN,
            AgentActionType.PINCH_OUT,
            AgentActionType.TYPE_TEXT
        )
        private val RECORDABLE_ACTIONS = setOf(
            AgentActionType.CLICK_ELEMENT,
            AgentActionType.FILL_FIELD,
            AgentActionType.OPEN_LINK,
            AgentActionType.SWITCH_APP,
            AgentActionType.RETURN_TO_PREVIOUS_APP,
            AgentActionType.NAVIGATE,
            AgentActionType.TAP,
            AgentActionType.DOUBLE_TAP,
            AgentActionType.LONG_PRESS,
            AgentActionType.LONG_PRESS_DRAG,
            AgentActionType.SWIPE,
            AgentActionType.FLING,
            AgentActionType.PINCH_IN,
            AgentActionType.PINCH_OUT,
            AgentActionType.SMART_SCROLL,
            AgentActionType.ELEVATED_ACTION,
            AgentActionType.TYPE_TEXT,
            AgentActionType.PRESS_BACK,
            AgentActionType.PRESS_HOME,
            AgentActionType.WAIT
        )
        private val VERIFY_ACTIONS = setOf(
            AgentActionType.CLICK_ELEMENT,
            AgentActionType.FILL_FIELD,
            AgentActionType.OPEN_LINK,
            AgentActionType.SWITCH_APP,
            AgentActionType.RETURN_TO_PREVIOUS_APP,
            AgentActionType.NAVIGATE,
            AgentActionType.MANAGE_TABS_DIALOG,
            AgentActionType.TAP,
            AgentActionType.DOUBLE_TAP,
            AgentActionType.LONG_PRESS,
            AgentActionType.LONG_PRESS_DRAG,
            AgentActionType.SWIPE,
            AgentActionType.FLING,
            AgentActionType.SMART_SCROLL,
            AgentActionType.ELEVATED_ACTION,
            AgentActionType.TYPE_TEXT,
            AgentActionType.PRESS_BACK
        )
    }
}
