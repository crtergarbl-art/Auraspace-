package com.auraspace.app.agent

import android.content.Context
import com.auraspace.app.ai.AiClient
import com.auraspace.app.ai.AuraToolCatalog
import com.auraspace.app.ai.ConnectionTestResult
import com.auraspace.app.ai.ObservationRedactor
import com.auraspace.app.ai.ToolExecutionResult
import com.auraspace.app.ai.UnifiedAiAdapter
import com.auraspace.app.ai.UnifiedAiMessage
import com.auraspace.app.ai.UnifiedAiRequest
import com.auraspace.app.data.CaptureDecision
import com.auraspace.app.data.ScreenshotVaultManager
import com.auraspace.app.data.SpacePreferences
import com.auraspace.app.mcp.LocalMcpServer
import com.auraspace.app.mcp.McpBridgeDelegate
import com.auraspace.app.model.ActiveSessionCheckpoint
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.AgentRunState
import com.auraspace.app.model.AgentStepLog
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.BugFinding
import com.auraspace.app.model.BugSeverity
import com.auraspace.app.model.EngineSettings
import com.auraspace.app.model.RecordedAction
import com.auraspace.app.model.RegressionCheckResult
import com.auraspace.app.model.ReplayScript
import com.auraspace.app.model.SandboxMode
import com.auraspace.app.model.SessionReport
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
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
    val lastVerifiedSummary: String = ""
)

private class ActiveRunHandle(
    val sessionId: String,
    val runState: AutonomousRunState,
    @Volatile var isPaused: Boolean = false,
    @Volatile var job: Job? = null,
    val pendingSteeringHints: ConcurrentLinkedQueue<String> = ConcurrentLinkedQueue()
)

class AgentOrchestrator(
    private val context: Context,
    private val preferences: SpacePreferences,
    val screenshotVault: ScreenshotVaultManager,
    private val primaryWebSandbox: WebSandboxManager,
    private val shizukuSandbox: ShizukuSandboxManager
) : McpBridgeDelegate {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val aiClient = AiClient()
    private val unifiedAiAdapter = UnifiedAiAdapter(aiClient)
    private val handles = ConcurrentHashMap<String, ActiveRunHandle>()
    private val sessionsLock = Any()
    private val reportsLock = Any()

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
            delegate = this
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
            mcpPort = next.mcpPort.coerceIn(1024, 65535)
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

    fun resumeFromCheckpoint(profileOverride: AiProfile? = null) {
        val cp = _savedCheckpoint.value ?: return
        val profiles = preferences.loadProfiles()
        val profile = profileOverride ?: profiles.firstOrNull { it.id == cp.profileId } ?: profiles.firstOrNull() ?: return
        val target = SpaceItem(
            id = cp.targetId,
            name = cp.targetName,
            type = cp.targetType,
            target = cp.targetAddress,
            componentName = cp.componentName
        )
        val restoredStackIds = cp.appStackIds
        val restoredNotes = cp.taskNotes
        val restoredPlan = cp.taskPlan
        dismissCheckpoint()
        startSessionInternal(
            target = target,
            profile = profile,
            goal = cp.goal,
            maxSteps = cp.maxSteps,
            runInParallel = false,
            initialStackIds = restoredStackIds,
            initialNotes = restoredNotes,
            initialPlan = restoredPlan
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
        maxSteps: Int = 25,
        runInParallel: Boolean = false
    ): String = startSessionInternal(
        target = target,
        profile = profile,
        goal = goal,
        maxSteps = maxSteps,
        runInParallel = runInParallel
    )

    private fun startSessionInternal(
        target: SpaceItem,
        profile: AiProfile,
        goal: String,
        maxSteps: Int = 25,
        runInParallel: Boolean = false,
        initialStackIds: List<String> = emptyList(),
        initialNotes: Map<String, String> = emptyMap(),
        initialPlan: List<String> = emptyList()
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

        val runState = AutonomousRunState(
            initialTarget = target,
            initialMode = mode,
            webSandbox = sessionWebSandbox
        ).apply {
            val registeredById = preferences.loadSpaceItems().associateBy { it.id }
            initialStackIds.mapNotNullTo(targetStack) { registeredById[it] }
            taskNotes.putAll(initialNotes)
            taskPlan.addAll(
                initialPlan.ifEmpty { AutonomousToolExecutor.buildInitialPlan(target, cleanGoal) }
            )
        }

        val handle = ActiveRunHandle(sessionId = sessionId, runState = runState)
        handles[sessionId] = handle

        val initial = AgentUiSnapshot(
            sessionId = sessionId,
            runState = AgentRunState.RUNNING,
            sandboxMode = mode,
            activeTarget = target,
            activeProfileName = profile.name,
            stepIndex = 0,
            maxSteps = maxSteps.coerceIn(3, 60),
            currentPhase = "Initializing ${mode.label}...",
            taskPlan = runState.taskPlan.toList(),
            appStackNames = runState.targetStack.map { it.name },
            taskNotes = runState.taskNotes.toMap(),
            currentUrlOrPackage = target.target
        )
        upsertSession(initial, makeSelected = true)
        updateForegroundNotification()

        handle.job = scope.launch {
            runAgentLoop(handle, profile, cleanGoal, maxSteps.coerceIn(3, 60))
        }
        return sessionId
    }

    fun replayScript(script: ReplayScript): String {
        val target = SpaceItem(
            id = script.targetId.ifBlank { script.id },
            name = script.targetName,
            type = script.targetType,
            target = script.targetAddress,
            componentName = script.componentName
        )
        val mode = resolveSandboxMode(target)
        val sessionId = "replay_${UUID.randomUUID().toString().take(8)}"
        val sessionWeb = if (mode == SandboxMode.WEB_SANDBOX) primaryWebSandbox else null
        val runState = AutonomousRunState(target, mode, sessionWeb)
        val handle = ActiveRunHandle(sessionId = sessionId, runState = runState)
        handles[sessionId] = handle

        val initial = AgentUiSnapshot(
            sessionId = sessionId,
            runState = AgentRunState.RUNNING,
            sandboxMode = SandboxMode.REPLAY_ENGINE,
            activeTarget = target,
            activeProfileName = "Replay: ${script.name}",
            stepIndex = 0,
            maxSteps = script.actions.size,
            currentPhase = "Replaying ${script.name} (0 tokens)...",
            currentUrlOrPackage = target.target
        )
        upsertSession(initial, makeSelected = true)
        updateForegroundNotification()

        handle.job = scope.launch {
            val startedAt = System.currentTimeMillis()
            val logs = mutableListOf<AgentStepLog>()
            var outcome = "Replay completed"
            try {
                AutonomousToolExecutor.activateTarget(
                    context = context,
                    target = target,
                    explicitUrl = null,
                    mode = mode,
                    web = sessionWeb,
                    shizukuSandbox = shizukuSandbox,
                    registeredItemsProvider = { preferences.loadSpaceItems() }
                )

                script.actions.forEachIndexed { idx, rec ->
                    val step = idx + 1
                    while (handle.isPaused && isActive) {
                        updateSession(sessionId) { it.copy(runState = AgentRunState.PAUSED, currentPhase = "Replay paused") }
                        delay(250L)
                    }
                    if (!isActive) return@launch

                    val decision = AgentDecision(
                        thought = rec.note.ifBlank { "Replayed step $step" },
                        action = rec.action,
                        x = rec.x,
                        y = rec.y,
                        x2 = rec.x2,
                        y2 = rec.y2,
                        text = rec.text,
                        durationMs = rec.durationMs
                    )
                    updateSession(sessionId) {
                        it.copy(
                            runState = AgentRunState.RUNNING,
                            stepIndex = step,
                            currentPhase = "Replaying ${rec.action.name}...",
                            lastReticleX = if (rec.action in POINTER_ACTIONS) rec.x else null,
                            lastReticleY = if (rec.action in POINTER_ACTIONS) rec.y else null
                        )
                    }
                    val status = AutonomousToolExecutor.executeLegacyGesture(
                        mode = mode,
                        activeWeb = sessionWeb ?: primaryWebSandbox,
                        shizukuSandbox = shizukuSandbox,
                        decision = decision
                    )
                    val log = AgentStepLog(
                        stepIndex = step,
                        action = rec.action,
                        thought = decision.thought,
                        targetInfo = formatTargetInfo(mode, decision),
                        status = status
                    )
                    logs.add(0, log)
                    updateSession(sessionId) { it.copy(logs = logs.toList()) }
                    delay(rec.delayAfterMs.coerceIn(200L, 4000L))
                }

                updateSession(sessionId) {
                    it.copy(runState = AgentRunState.COMPLETED, currentPhase = "Replay completed")
                }
            } catch (e: Exception) {
                outcome = "Replay stopped: ${e.message ?: "cancelled"}"
            } finally {
                val report = SessionReport(
                    targetName = target.name,
                    targetType = target.type,
                    goal = "Replay script: ${script.name}",
                    profileName = "Script Replay",
                    modelId = "0-token-replay",
                    sandboxMode = SandboxMode.REPLAY_ENGINE,
                    startedAtMs = startedAt,
                    endedAtMs = System.currentTimeMillis(),
                    outcome = outcome,
                    tokensSavedEstimate = script.actions.size * 1200,
                    bugs = emptyList(),
                    steps = logs.toList().reversed(),
                    recordedActions = script.actions
                )
                prependReport(report)
                finishHandle(sessionId)
            }
        }
        return sessionId
    }

    private suspend fun runAgentLoop(
        handle: ActiveRunHandle,
        profile: AiProfile,
        cleanGoal: String,
        maxSteps: Int
    ) {
        val sessionId = handle.sessionId
        val runState = handle.runState
        val startedAt = System.currentTimeMillis()
        val logs = mutableListOf<AgentStepLog>()
        val bugs = mutableListOf<BugFinding>()
        val recorded = mutableListOf<RecordedAction>()
        val recentHistory = mutableListOf<String>()
        var outcome = "Stopped"
        var shotsCaptured = 0
        var shotsSkipped = 0
        var lastShotPath = ""
        var lastRegressionDiff: Float? = null
        var consecutiveNoProgress = 0
        var forceNextExactScreenshot = false

        try {
            val initialMode = runState.sandboxMode
            if (initialMode == SandboxMode.ACCESSIBILITY_FOREGROUND && AuraAccessibilityService.instance == null) {
                outcome = "Enable AuraSpace Accessibility Service or bind Shizuku first."
                updateSession(sessionId) {
                    it.copy(runState = AgentRunState.ERROR, currentPhase = "Accessibility required", lastError = outcome)
                }
                return
            }

            AutonomousToolExecutor.activateTarget(
                context = context,
                target = runState.currentTarget,
                explicitUrl = null,
                mode = initialMode,
                web = runState.webSandbox,
                shizukuSandbox = shizukuSandbox,
                registeredItemsProvider = { preferences.loadSpaceItems() }
            )

            for (step in 1..maxSteps) {
                while (handle.isPaused && coroutineContext.isActive) {
                    updateSession(sessionId) {
                        it.copy(
                            runState = AgentRunState.PAUSED,
                            currentPhase = runState.securityPauseReason ?: "Paused — Manual takeover active"
                        )
                    }
                    delay(280L)
                }
                if (!coroutineContext.isActive) break
                runState.securityPauseReason = null

                val currentSettings = _settings.value
                val activeTarget = runState.currentTarget
                val mode = runState.sandboxMode
                val sessionWeb = runState.webSandbox

                if (mode == SandboxMode.WEB_SANDBOX) {
                    AutonomousToolExecutor.applyWebPolicy(sessionWeb, activeTarget) {
                        preferences.loadSpaceItems()
                    }
                }

                updateSession(sessionId) {
                    it.copy(
                        runState = AgentRunState.RUNNING,
                        sandboxMode = mode,
                        activeTarget = activeTarget,
                        stepIndex = step,
                        currentPhase = "Observing ${activeTarget.name}...",
                        appStackNames = runState.targetStack.map { s -> s.name },
                        taskNotes = runState.taskNotes.toMap(),
                        taskPlan = runState.taskPlan.toList()
                    )
                }
                updateForegroundNotification()

                val uiNodes = readUiTree(mode, sessionWeb)
                var screenshotBytes: ByteArray? = null
                var screenshotNote = ""
                var usedScreenshot = false

                if ((profile.visionEnabled && profile.provider != com.auraspace.app.model.AiProvider.OFFLINE_HEURISTIC) ||
                    (profile.visionEnabled && forceNextExactScreenshot)
                ) {
                    val decision = screenshotVault.evaluateAndCapture(
                        agentKey = sessionId,
                        settings = currentSettings,
                        forceExactMoment = forceNextExactScreenshot,
                        captureFn = { rawCaptureBytes(mode, sessionWeb) }
                    )
                    forceNextExactScreenshot = false
                    when (decision) {
                        is CaptureDecision.Captured -> {
                            screenshotBytes = decision.bytes
                            lastShotPath = decision.filePath
                            shotsCaptured++
                            usedScreenshot = true
                            screenshotNote = "Fresh screenshot captured (${"%.1f".format(decision.diffPercent)}% change)."

                            val baseline = _baselines.value.firstOrNull { it.targetId == activeTarget.id }
                            if (baseline != null && decision.isFirstForAgent) {
                                screenshotVault.compareWithBaseline(baseline.imagePath, decision.bytes)?.let { (diff, diffPath) ->
                                    lastRegressionDiff = diff
                                    val exceeded = diff >= currentSettings.visualRegressionThresholdPercent
                                    _lastRegressionResult.value = RegressionCheckResult(
                                        baselineId = baseline.id,
                                        targetName = activeTarget.name,
                                        baselineLabel = baseline.label,
                                        diffPercent = diff,
                                        exceededThreshold = exceeded,
                                        diffImagePath = diffPath
                                    )
                                    if (exceeded) {
                                        bugs.add(
                                            0,
                                            BugFinding(
                                                stepIndex = step,
                                                severity = BugSeverity.HIGH,
                                                summary = "Visual regression ${"%.1f".format(diff)}% vs baseline \"${baseline.label}\"",
                                                detail = "Exceeded threshold (${currentSettings.visualRegressionThresholdPercent}%). Diff image generated.",
                                                screenshotPath = diffPath,
                                                stepsToReproduce = recentHistory.takeLast(3)
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        is CaptureDecision.SkippedUnchanged -> {
                            shotsSkipped++
                            screenshotNote = "Skipped image: screen unchanged (${"%.1f".format(decision.diffPercent)}% diff). Use UI tree."
                        }
                        is CaptureDecision.SkippedRateLimit -> {
                            shotsSkipped++
                            screenshotNote = "Rate limit (${currentSettings.maxScreenshotsPerMinute}/min) reached; next in ${decision.retryInSeconds}s."
                        }
                        CaptureDecision.Failed -> {
                            screenshotNote = "Screenshot unavailable; rely on UI tree."
                        }
                    }
                } else if (!profile.visionEnabled) {
                    screenshotNote = "Vision disabled — operate via UI tree/DOM."
                }

                val foregroundPkg = if (mode == SandboxMode.ACCESSIBILITY_FOREGROUND) {
                    AuraAccessibilityService.instance?.getActivePackageName().orEmpty()
                } else {
                    ""
                }
                if (mode == SandboxMode.ACCESSIBILITY_FOREGROUND &&
                    step == 1 &&
                    foregroundPkg == context.packageName &&
                    activeTarget.target.isNotBlank()
                ) {
                    AutonomousToolExecutor.launchAppOnDefaultDisplay(context, activeTarget.target)
                    delay(1100L)
                }

                val currentAddress = when (mode) {
                    SandboxMode.WEB_SANDBOX -> (sessionWeb ?: primaryWebSandbox).currentUrl.value.ifBlank { activeTarget.target }
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> foregroundPkg.ifBlank { activeTarget.target }
                    else -> activeTarget.target
                }

                val registeredSummary = preferences.loadSpaceItems()
                    .take(12)
                    .joinToString(", ") { "${it.name} (${if (it.type == SpaceItemType.WEB_APP) "web" else "app"}:${it.target.take(40)})" }

                val workflowContext = buildString {
                    appendLine("Active Address: $currentAddress")
                    if (registeredSummary.isNotBlank()) appendLine("Registered Apps/Sites: $registeredSummary")
                    if (runState.targetStack.isNotEmpty()) {
                        appendLine("Return App Stack: ${runState.targetStack.joinToString(" -> ") { it.name }}")
                    }
                    if (runState.taskNotes.isNotEmpty()) {
                        val notesJoined = runState.taskNotes.entries.joinToString("; ") { "${it.key}=${it.value.take(80)}" }
                        appendLine("Saved Task Notes: $notesJoined")
                    }
                    if (runState.lastVerifiedSummary.isNotBlank()) {
                        appendLine("Last Verified: ${runState.lastVerifiedSummary}")
                    }
                    if (mode == SandboxMode.WEB_SANDBOX) {
                        val activeWeb = sessionWeb ?: primaryWebSandbox
                        val dlg = activeWeb.getPendingDialogSummary()
                        if (dlg.isNotBlank()) appendLine("Pending JS Dialog: $dlg")
                        if (activeWeb.lastBlockedNavigation.isNotBlank()) {
                            appendLine("Last Blocked Unregistered Nav: ${activeWeb.lastBlockedNavigation}")
                        }
                    }
                }.trim()

                val drainedHints = mutableListOf<String>()
                while (true) {
                    val hint = handle.pendingSteeringHints.poll() ?: break
                    drainedHints.add(hint)
                }
                val steeringNote = if (drainedHints.isNotEmpty()) {
                    val joined = drainedHints.joinToString(" | ")
                    recentHistory.add("USER STEERING: $joined")
                    logs.add(
                        0,
                        AgentStepLog(
                            stepIndex = step,
                            action = AgentActionType.WAIT,
                            thought = "Applied steering: $joined",
                            targetInfo = "User",
                            status = "Steered"
                        )
                    )
                    "URGENT USER STEERING (follow this right now): $joined."
                } else {
                    ""
                }

                val activeSecrets = listOf(profile.apiKey, profile.accountId).filter { it.isNotBlank() }
                val safeUiNodes = ObservationRedactor.sanitizeUiNodes(uiNodes, activeSecrets)
                val enrichedNote = ObservationRedactor.redact(
                    listOf(steeringNote, workflowContext, screenshotNote)
                        .filter { it.isNotBlank() }
                        .joinToString("\n"),
                    activeSecrets
                )

                val beforeUiSig = safeUiNodes.take(20).joinToString("|") { "${it.kind}:${it.label}:${it.x},${it.y}" }.hashCode()
                val fewShotHints = rememberTrajectoriesFor(activeTarget.name)

                updateSession(sessionId) {
                    it.copy(
                        currentPhase = "Thinking (${activeTarget.name})...",
                        screenshotsCaptured = shotsCaptured,
                        screenshotsSkipped = shotsSkipped,
                        tokensSavedEstimate = shotsSkipped * 1000,
                        lastScreenshotPath = lastShotPath,
                        lastRegressionDiff = lastRegressionDiff,
                        liveElements = safeUiNodes.take(40),
                        logs = logs.toList(),
                        bugs = bugs.toList(),
                        pendingSteeringCount = handle.pendingSteeringHints.size,
                        currentUrlOrPackage = currentAddress
                    )
                }

                var executedStatusFromTool = ""
                var executedUiChanged = false
                var toolBugReported = false
                var toolQueuedCaptureMoment = false
                var stepHasRecovery = false
                val extraBugSummaries = mutableListOf<String>()

                val unifiedResult = unifiedAiAdapter.sendAIRequest(
                    UnifiedAiRequest(
                        messages = listOf(UnifiedAiMessage(role = "user", text = cleanGoal)),
                        provider = profile.provider,
                        profile = profile,
                        model = profile.modelId,
                        goal = cleanGoal,
                        targetName = activeTarget.name,
                        stepIndex = step,
                        uiTree = safeUiNodes,
                        recentHistory = recentHistory.map { ObservationRedactor.redact(it, activeSecrets) },
                        screenshotJpeg = screenshotBytes,
                        screenshotNote = enrichedNote,
                        fewShotHints = fewShotHints,
                        fallbackProfiles = preferences.loadProfiles(),
                        autoFallbackEnabled = currentSettings.autoFallbackEnabled,
                        localOfflineOnly = currentSettings.localOfflineOnly,
                        toolExecutor = { toolDecision ->
                            executeToolWithVerification(
                                sessionId = sessionId,
                                handle = handle,
                                step = step,
                                beforeUiSig = beforeUiSig,
                                toolDecision = toolDecision,
                                recentHistory = recentHistory,
                                currentSettings = currentSettings,
                                bugs = bugs,
                                extraBugSummaries = extraBugSummaries,
                                onShotCaptured = { path -> lastShotPath = path; shotsCaptured++ },
                                onBugReported = { toolBugReported = true },
                                onCaptureMomentQueued = { forceNextExactScreenshot = true; toolQueuedCaptureMoment = true },
                                onExecuted = { status, changed ->
                                    executedStatusFromTool = status
                                    executedUiChanged = changed
                                }
                            )
                        }
                    )
                )

                if (unifiedResult.isFailure) {
                    val msg = ObservationRedactor.redact(
                        unifiedResult.exceptionOrNull()?.message ?: "AI request failed",
                        activeSecrets
                    )
                    logs.add(
                        0,
                        AgentStepLog(
                            stepIndex = step,
                            action = AgentActionType.WAIT,
                            thought = msg,
                            targetInfo = profile.provider.displayName,
                            status = "Error"
                        )
                    )
                    outcome = "Error: $msg"
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.ERROR, currentPhase = "AI Error", lastError = msg, logs = logs.toList())
                    }
                    break
                }

                val unifiedResponse = unifiedResult.getOrThrow()
                val toolOutcome = unifiedResponse.outcome
                val decision = toolOutcome.decision
                val answeredBy = unifiedResponse.answeredByProfile

                updateSession(sessionId) {
                    it.copy(
                        activeProfileName = if (unifiedResponse.fallbackUsed) "${answeredBy.name} (fallback)" else answeredBy.name,
                        activeTarget = runState.currentTarget,
                        sandboxMode = runState.sandboxMode,
                        appStackNames = runState.targetStack.map { s -> s.name },
                        taskNotes = runState.taskNotes.toMap(),
                        lastVerifiedSummary = runState.lastVerifiedSummary
                    )
                }

                if (runState.securityPauseReason != null) {
                    handle.isPaused = true
                    updateSession(sessionId) {
                        it.copy(
                            runState = AgentRunState.PAUSED,
                            currentPhase = runState.securityPauseReason ?: "Paused: user verification required"
                        )
                    }
                    updateForegroundNotification()
                }

                if (decision.action == AgentActionType.CAPTURE_MOMENT && !toolQueuedCaptureMoment) {
                    forceNextExactScreenshot = true
                    logs.add(
                        0,
                        AgentStepLog(
                            stepIndex = step,
                            action = decision.action,
                            thought = decision.thought.ifBlank { "Requested exact-moment screenshot for next step." },
                            targetInfo = "Next frame",
                            status = "Queued",
                            screenshotUsed = true
                        )
                    )
                    updateSession(sessionId) { it.copy(logs = logs.toList()) }
                    delay(450L)
                    continue
                } else if (toolQueuedCaptureMoment && decision.action == AgentActionType.CAPTURE_MOMENT) {
                    logs.add(
                        0,
                        AgentStepLog(
                            stepIndex = step,
                            action = decision.action,
                            thought = toolOutcome.modelFinalReply.ifBlank { decision.thought.ifBlank { "Screenshot queued." } },
                            targetInfo = "tool:capture_moment",
                            status = "Queued",
                            screenshotUsed = true
                        )
                    )
                    updateSession(sessionId) { it.copy(logs = logs.toList(), latestThought = toolOutcome.modelFinalReply.ifBlank { decision.thought }) }
                    delay(450L)
                    continue
                }

                var execStatus: String
                if (toolOutcome.executedViaTool) {
                    execStatus = toolOutcome.executionResult?.status ?: executedStatusFromTool.ifBlank { "Executed" }
                    if (decision.action in VERIFY_ACTIONS) {
                        if (executedUiChanged || toolOutcome.executionResult?.uiChanged == true) {
                            consecutiveNoProgress = 0
                        } else if (!execStatus.startsWith("Failed") && !execStatus.startsWith("Blocked")) {
                            consecutiveNoProgress++
                        }
                    }
                } else {
                    val fallbackRes = executeToolWithVerification(
                        sessionId = sessionId,
                        handle = handle,
                        step = step,
                        beforeUiSig = beforeUiSig,
                        toolDecision = decision,
                        recentHistory = recentHistory,
                        currentSettings = currentSettings,
                        bugs = bugs,
                        extraBugSummaries = extraBugSummaries,
                        onShotCaptured = { path -> lastShotPath = path; shotsCaptured++ },
                        onBugReported = { toolBugReported = true },
                        onCaptureMomentQueued = { forceNextExactScreenshot = true; toolQueuedCaptureMoment = true },
                        onExecuted = { status, changed ->
                            executedStatusFromTool = status
                            executedUiChanged = changed
                        }
                    )
                    execStatus = fallbackRes.status
                    if (decision.action in VERIFY_ACTIONS) {
                        if (fallbackRes.uiChanged) consecutiveNoProgress = 0 else consecutiveNoProgress++
                    }
                }

                // Duplicate-action loop guard
                val actionSig = AutonomousToolExecutor.buildActionSignature(decision, beforeUiSig)
                val isMutating = AuraToolCatalog.isMutatingAction(decision.action.name.lowercase())
                if (isMutating && actionSig == runState.lastActionSignature) {
                    runState.consecutiveDuplicateActions++
                } else {
                    runState.lastActionSignature = actionSig
                    runState.consecutiveDuplicateActions = 0
                }

                // Token & cost estimate per step
                val stepTokens = if (profile.provider == com.auraspace.app.model.AiProvider.OFFLINE_HEURISTIC) 0
                else (600 + safeUiNodes.size * 18 + (if (usedScreenshot) 1050 else 0))
                val stepCostUsd = if (profile.provider.isLocalOnly || profile.provider.isFreeTier) 0f else (stepTokens / 1_000_000f) * 1.25f
                val prevSnap = _sessions.value.firstOrNull { it.sessionId == sessionId }
                val nextTokens = (prevSnap?.tokensUsed ?: 0) + stepTokens
                val nextCost = (prevSnap?.costUsd ?: 0f) + stepCostUsd

                // Automatic failure / loop recovery
                val shouldRecover = currentSettings.autoRecoveryEnabled &&
                    (execStatus.startsWith("Failed") ||
                        consecutiveNoProgress >= currentSettings.maxRecoveryRetries ||
                        runState.consecutiveDuplicateActions >= 2) &&
                    decision.action != AgentActionType.DONE &&
                    decision.action != AgentActionType.REPORT_BUG

                if (shouldRecover) {
                    stepHasRecovery = true
                    val activeWeb = runState.webSandbox ?: primaryWebSandbox
                    execStatus = if (consecutiveNoProgress % 2 == 0) {
                        AutonomousToolExecutor.executeLegacyGesture(
                            runState.sandboxMode,
                            activeWeb,
                            shizukuSandbox,
                            AgentDecision(
                                thought = "Auto-recovery scroll",
                                action = AgentActionType.SWIPE,
                                x = 500f,
                                y = 760f,
                                x2 = 500f,
                                y2 = 280f,
                                durationMs = 340L
                            )
                        )
                        "Recovered (scroll)"
                    } else {
                        AutonomousToolExecutor.executeLegacyGesture(
                            runState.sandboxMode,
                            activeWeb,
                            shizukuSandbox,
                            AgentDecision(thought = "Auto-recovery back", action = AgentActionType.PRESS_BACK)
                        )
                        "Recovered (back)"
                    }
                    consecutiveNoProgress = 0
                    runState.consecutiveDuplicateActions = 0
                } else if (execStatus.startsWith("Failed")) {
                    consecutiveNoProgress++
                } else {
                    consecutiveNoProgress = 0
                }

                if (decision.action == AgentActionType.REPORT_BUG && !toolBugReported) {
                    if (lastShotPath.isBlank() || screenshotVault.canCaptureNow(currentSettings).first) {
                        val shot = screenshotVault.evaluateAndCapture(
                            agentKey = sessionId,
                            settings = currentSettings,
                            forceExactMoment = true,
                            captureFn = { rawCaptureBytes(runState.sandboxMode, runState.webSandbox) }
                        )
                        if (shot is CaptureDecision.Captured) {
                            lastShotPath = shot.filePath
                            shotsCaptured++
                        }
                    }
                    bugs.add(
                        0,
                        BugFinding(
                            stepIndex = step,
                            severity = BugSeverity.fromRaw(decision.bugSeverity),
                            summary = decision.bugSummary.ifBlank { decision.thought.take(90) },
                            detail = decision.thought,
                            screenshotPath = lastShotPath,
                            stepsToReproduce = recentHistory.takeLast(5)
                        )
                    )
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
                        if (extraBugSummaries.isNotEmpty() && decision.action != AgentActionType.REPORT_BUG) {
                            append(" [Bug: ${extraBugSummaries.joinToString(", ")}]")
                        }
                        if (unifiedResponse.fallbackUsed && unifiedResponse.fallbackBanner != null) {
                            append(" [Fallback: ${unifiedResponse.fallbackBanner}]")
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
                recentHistory.add("${decision.action.name} $targetDesc — ${combinedThought.take(75)}")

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
                        tokensUsed = nextTokens,
                        costUsd = nextCost,
                        lastScreenshotPath = lastShotPath,
                        lastRegressionDiff = lastRegressionDiff,
                        activeTarget = runState.currentTarget,
                        sandboxMode = runState.sandboxMode,
                        appStackNames = runState.targetStack.map { s -> s.name },
                        taskNotes = runState.taskNotes.toMap(),
                        taskPlan = runState.taskPlan.toList(),
                        lastVerifiedSummary = runState.lastVerifiedSummary
                    )
                }

                val currTarget = runState.currentTarget
                val cp = ActiveSessionCheckpoint(
                    targetId = currTarget.id,
                    targetName = currTarget.name,
                    targetType = currTarget.type,
                    targetAddress = currTarget.target,
                    componentName = currTarget.componentName,
                    profileId = profile.id,
                    goal = cleanGoal,
                    nextStepIndex = step + 1,
                    maxSteps = maxSteps,
                    recentHistory = recentHistory.takeLast(6),
                    tokensUsed = nextTokens,
                    costUsd = nextCost,
                    appStackIds = runState.targetStack.map { it.id },
                    taskNotes = runState.taskNotes.toMap(),
                    taskPlan = runState.taskPlan.toList()
                )
                _savedCheckpoint.value = cp
                preferences.saveCheckpoint(cp)

                if (nextTokens >= currentSettings.maxTokenBudgetPerSession || nextCost >= currentSettings.maxCostBudgetUsd) {
                    outcome = "Paused: budget limit reached ($nextTokens tok / $${"%.3f".format(nextCost)})"
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.PAUSED, currentPhase = outcome)
                    }
                    handle.isPaused = true
                }

                if (decision.action == AgentActionType.DONE) {
                    outcome = "Completed: ${decision.thought.ifBlank { "Goal finished" }}"
                    preferences.saveTrajectory(
                        TrajectoryMemory(
                            targetName = currTarget.name,
                            goal = cleanGoal,
                            stepSummary = recentHistory.takeLast(5)
                        )
                    )
                    dismissCheckpoint()
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.COMPLETED, currentPhase = "Session completed")
                    }
                    break
                }

                if (step == maxSteps) {
                    outcome = "Reached max step limit ($maxSteps)"
                    dismissCheckpoint()
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.COMPLETED, currentPhase = "Completed (step limit)")
                    }
                    break
                }

                delay(Random.nextLong(550L, 1150L))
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
                        profileName = profile.name,
                        modelId = profile.modelId,
                        sandboxMode = runState.sandboxMode,
                        startedAtMs = startedAt,
                        endedAtMs = System.currentTimeMillis(),
                        outcome = outcome,
                        tokensSavedEstimate = shotsSkipped * 1000,
                        tokensUsed = finalSnap?.tokensUsed ?: 0,
                        costUsd = finalSnap?.costUsd ?: 0f,
                        screenshotsCaptured = shotsCaptured,
                        screenshotsSkipped = shotsSkipped,
                        regressionDiffPercent = lastRegressionDiff,
                        bugs = bugs.toList(),
                        steps = logs.toList().reversed(),
                        recordedActions = recorded.toList()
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
                    status = "Done",
                    message = "Goal marked complete: ${toolDecision.thought.ifBlank { "finished" }}"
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
                            appStackNames = runState.targetStack.map { s -> s.name },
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

    // --- MCP Bridge Delegate ---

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

    override fun getStatusJson(): JSONObject {
        val snap = _snapshot.value
        return JSONObject().apply {
            put("sessionId", snap.sessionId)
            put("runState", snap.runState.name)
            put("sandboxMode", snap.sandboxMode.name)
            put("activeTarget", snap.activeTarget?.name.orEmpty())
            put("currentUrlOrPackage", snap.currentUrlOrPackage)
            put("stepIndex", snap.stepIndex)
            put("maxSteps", snap.maxSteps)
            put("currentPhase", snap.currentPhase)
            put("appStack", JSONArray(snap.appStackNames))
            put("taskPlan", JSONArray(snap.taskPlan))
            put("taskNotes", JSONObject(snap.taskNotes))
            val els = JSONArray()
            snap.liveElements.take(25).forEach { n ->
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
        val sid = startSession(matched, profile, goal, maxSteps.coerceIn(3, 60))
        return JSONObject()
            .put("ok", true)
            .put("sessionId", sid)
            .put("target", matched.name)
    }

    override suspend fun executeToolCall(toolName: String, args: JSONObject): JSONObject {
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
            AgentActionType.TYPE_TEXT,
            AgentActionType.PRESS_BACK
        )
    }
}
