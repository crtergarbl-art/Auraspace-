package com.auraspace.app.agent

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import com.auraspace.app.ai.AiClient
import com.auraspace.app.ai.ConnectionTestResult
import com.auraspace.app.ai.ToolExecutionResult
import com.auraspace.app.ai.UnifiedAiAdapter
import com.auraspace.app.ai.UnifiedAiMessage
import com.auraspace.app.ai.UnifiedAiRequest
import com.auraspace.app.data.CaptureDecision
import com.auraspace.app.data.ScreenshotVaultManager
import com.auraspace.app.data.SpacePreferences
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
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
    val pendingSteeringCount: Int = 0
)

private class ActiveRunHandle(
    val sessionId: String,
    val sandboxMode: SandboxMode,
    val webSandbox: WebSandboxManager?,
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
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val aiClient = AiClient()
    private val unifiedAiAdapter = UnifiedAiAdapter(aiClient)
    private val handles = ConcurrentHashMap<String, ActiveRunHandle>()
    private val sessionsLock = Any()
    private val reportsLock = Any()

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
    val savedCheckpoint: StateFlow<com.auraspace.app.model.ActiveSessionCheckpoint?> = _savedCheckpoint.asStateFlow()

    init {
        screenshotVault.purgeExpired(_settings.value)
        scope.launch {
            while (isActive) {
                delay(5 * 60_000L)
                screenshotVault.purgeExpired(_settings.value)
            }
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
            maxCostBudgetUsd = next.maxCostBudgetUsd.coerceIn(0.05f, 25f)
        )
        _settings.value = clamped
        preferences.saveEngineSettings(clamped)
        screenshotVault.purgeExpired(clamped)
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
        dismissCheckpoint()
        startSession(target = target, profile = profile, goal = cp.goal, maxSteps = cp.maxSteps)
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
        return handles[sessionId]?.webSandbox ?: primaryWebSandbox
    }

    fun startSession(
        target: SpaceItem,
        profile: AiProfile,
        goal: String,
        maxSteps: Int = 25,
        runInParallel: Boolean = false
    ): String {
        val mode = resolveSandboxMode(target)
        val existingPhysical = handles.values.any {
            it.job?.isActive == true && it.sandboxMode != SandboxMode.WEB_SANDBOX
        }
        if (!runInParallel) {
            stopAllSessions(saveReport = false)
        } else if (mode != SandboxMode.WEB_SANDBOX && existingPhysical) {
            // Only one agent can control the physical screen at a time; auto-fallback stop old physical run
            handles.values
                .filter { it.sandboxMode != SandboxMode.WEB_SANDBOX }
                .forEach { stopSession(it.sessionId, saveReport = true) }
        }

        val sessionId = "agent_${UUID.randomUUID().toString().take(8)}"
        val usesPrimaryWeb = mode == SandboxMode.WEB_SANDBOX &&
            handles.values.none { it.job?.isActive == true && it.webSandbox === primaryWebSandbox }
        val sessionWebSandbox = when (mode) {
            SandboxMode.WEB_SANDBOX -> if (usesPrimaryWeb) primaryWebSandbox else WebSandboxManager(context)
            else -> null
        }

        val cleanGoal = goal.trim().ifBlank {
            "Explore ${target.name} like a human user, verify primary flows, and report any visual or functional bugs."
        }

        val handle = ActiveRunHandle(sessionId = sessionId, sandboxMode = mode, webSandbox = sessionWebSandbox)
        handles[sessionId] = handle

        val initial = AgentUiSnapshot(
            sessionId = sessionId,
            runState = AgentRunState.RUNNING,
            sandboxMode = mode,
            activeTarget = target,
            activeProfileName = profile.name,
            stepIndex = 0,
            maxSteps = maxSteps.coerceIn(3, 60),
            currentPhase = "Initializing ${mode.label}..."
        )
        upsertSession(initial, makeSelected = true)
        updateForegroundNotification()

        handle.job = scope.launch {
            runAgentLoop(handle, target, profile, cleanGoal, maxSteps.coerceIn(3, 60))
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
        val handle = ActiveRunHandle(sessionId = sessionId, sandboxMode = mode, webSandbox = sessionWeb)
        handles[sessionId] = handle

        val initial = AgentUiSnapshot(
            sessionId = sessionId,
            runState = AgentRunState.RUNNING,
            sandboxMode = SandboxMode.REPLAY_ENGINE,
            activeTarget = target,
            activeProfileName = "Replay: ${script.name}",
            stepIndex = 0,
            maxSteps = script.actions.size,
            currentPhase = "Replaying ${script.name} (0 tokens)..."
        )
        upsertSession(initial, makeSelected = true)
        updateForegroundNotification()

        handle.job = scope.launch {
            val startedAt = System.currentTimeMillis()
            val logs = mutableListOf<AgentStepLog>()
            var outcome = "Replay completed"
            try {
                if (mode == SandboxMode.WEB_SANDBOX) {
                    sessionWeb?.loadUrl(target.target)
                } else if (mode == SandboxMode.SHIZUKU_VIRTUAL_DISPLAY) {
                    val comp = target.componentName.ifBlank { resolveLaunchComponent(target.target) }
                    if (comp.isNotBlank()) shizukuSandbox.launchComponent(comp)
                    delay(1400L)
                } else if (mode == SandboxMode.ACCESSIBILITY_FOREGROUND) {
                    launchAppOnDefaultDisplay(target.target)
                    delay(1500L)
                }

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
                    val status = executeDecision(mode, sessionWeb, decision)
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
        target: SpaceItem,
        profile: AiProfile,
        cleanGoal: String,
        maxSteps: Int
    ) {
        val sessionId = handle.sessionId
        val mode = handle.sandboxMode
        val sessionWeb = handle.webSandbox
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
            if (mode == SandboxMode.WEB_SANDBOX) {
                sessionWeb?.loadUrl(target.target)
            } else if (mode == SandboxMode.SHIZUKU_VIRTUAL_DISPLAY) {
                val component = target.componentName.ifBlank { resolveLaunchComponent(target.target) }
                if (component.isNotBlank()) shizukuSandbox.launchComponent(component)
                delay(1400L)
            } else if (mode == SandboxMode.ACCESSIBILITY_FOREGROUND) {
                if (AuraAccessibilityService.instance == null) {
                    outcome = "Enable AuraSpace Accessibility Service or bind Shizuku first."
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.ERROR, currentPhase = "Accessibility required", lastError = outcome)
                    }
                    return
                }
                launchAppOnDefaultDisplay(target.target)
                delay(1500L)
            }

            for (step in 1..maxSteps) {
                while (handle.isPaused && kotlin.coroutines.coroutineContext.isActive) {
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.PAUSED, currentPhase = "Paused — Manual takeover active")
                    }
                    delay(280L)
                }
                if (!kotlin.coroutines.coroutineContext.isActive) break

                val currentSettings = _settings.value
                updateSession(sessionId) {
                    it.copy(runState = AgentRunState.RUNNING, stepIndex = step, currentPhase = "Observing screen...")
                }
                updateForegroundNotification()

                val uiNodes = readUiTree(mode, sessionWeb)
                var screenshotBytes: ByteArray? = null
                var screenshotNote = ""
                var usedScreenshot = false

                if ((profile.visionEnabled && profile.provider != com.auraspace.app.model.AiProvider.OFFLINE_HEURISTIC) || (profile.visionEnabled && forceNextExactScreenshot)) {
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

                            // Visual regression check against target baseline if one exists
                            val baseline = _baselines.value.firstOrNull { it.targetId == target.id }
                            if (baseline != null && decision.isFirstForAgent) {
                                screenshotVault.compareWithBaseline(baseline.imagePath, decision.bytes)?.let { (diff, diffPath) ->
                                    lastRegressionDiff = diff
                                    val exceeded = diff >= currentSettings.visualRegressionThresholdPercent
                                    _lastRegressionResult.value = RegressionCheckResult(
                                        baselineId = baseline.id,
                                        targetName = target.name,
                                        baselineLabel = baseline.label,
                                        diffPercent = diff,
                                        exceededThreshold = exceeded,
                                        diffImagePath = diffPath
                                    )
                                    if (exceeded) {
                                        val regBug = BugFinding(
                                            stepIndex = step,
                                            severity = BugSeverity.HIGH,
                                            summary = "Visual regression ${"%.1f".format(diff)}% vs baseline \"${baseline.label}\"",
                                            detail = "Exceeded threshold (${currentSettings.visualRegressionThresholdPercent}%). Diff image generated.",
                                            screenshotPath = diffPath,
                                            stepsToReproduce = recentHistory.takeLast(3)
                                        )
                                        bugs.add(0, regBug)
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
                            screenshotNote = "Rate limit (${currentSettings.maxScreenshotsPerMinute}/min) reached; next allowed in ${decision.retryInSeconds}s. Rely on UI tree."
                        }
                        CaptureDecision.Failed -> {
                            screenshotNote = "Screenshot unavailable; rely on UI tree."
                        }
                    }
                } else if (!profile.visionEnabled) {
                    screenshotNote = "Vision disabled — operate via UI tree."
                }

                val foregroundPkg = if (mode == SandboxMode.ACCESSIBILITY_FOREGROUND) {
                    AuraAccessibilityService.instance?.getActivePackageName().orEmpty()
                } else {
                    ""
                }
                if (mode == SandboxMode.ACCESSIBILITY_FOREGROUND &&
                    step == 1 &&
                    foregroundPkg == context.packageName &&
                    target.target.isNotBlank()
                ) {
                    launchAppOnDefaultDisplay(target.target)
                    delay(1200L)
                }
                val fgContextNote = if (foregroundPkg.isNotBlank()) {
                    "Foreground app: $foregroundPkg (target: ${target.target})."
                } else {
                    ""
                }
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
                val enrichedNote = listOf(steeringNote, fgContextNote, screenshotNote)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")

                val beforeUiSig = uiNodes.take(20).joinToString("|") { "${it.kind}:${it.label}:${it.x},${it.y}" }.hashCode()
                val fewShotHints = rememberTrajectoriesFor(target.name)

                updateSession(sessionId) {
                    it.copy(
                        currentPhase = "Thinking with ${profile.modelId}...",
                        screenshotsCaptured = shotsCaptured,
                        screenshotsSkipped = shotsSkipped,
                        tokensSavedEstimate = shotsSkipped * 1000,
                        lastScreenshotPath = lastShotPath,
                        lastRegressionDiff = lastRegressionDiff,
                        liveElements = uiNodes.take(40),
                        logs = logs.toList(),
                        bugs = bugs.toList(),
                        pendingSteeringCount = handle.pendingSteeringHints.size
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
                        targetName = target.name,
                        stepIndex = step,
                        uiTree = uiNodes,
                        recentHistory = recentHistory,
                        screenshotJpeg = screenshotBytes,
                        screenshotNote = enrichedNote,
                        fewShotHints = fewShotHints,
                        fallbackProfiles = preferences.loadProfiles(),
                        autoFallbackEnabled = currentSettings.autoFallbackEnabled,
                        localOfflineOnly = currentSettings.localOfflineOnly,
                        toolExecutor = { toolDecision ->
                        updateSession(sessionId) {
                            it.copy(
                                currentPhase = "Tool: ${toolDecision.action.name}",
                                latestThought = toolDecision.thought,
                                lastReticleX = if (toolDecision.action in POINTER_ACTIONS) toolDecision.x else null,
                                lastReticleY = if (toolDecision.action in POINTER_ACTIONS) toolDecision.y else null
                            )
                        }
                        when (toolDecision.action) {
                            AgentActionType.CAPTURE_MOMENT -> {
                                forceNextExactScreenshot = true
                                toolQueuedCaptureMoment = true
                                ToolExecutionResult(
                                    ok = true,
                                    status = "Queued",
                                    message = "Fresh exact-moment screenshot queued for the next step."
                                )
                            }
                            AgentActionType.REPORT_BUG -> {
                                toolBugReported = true
                                if (lastShotPath.isBlank() || screenshotVault.canCaptureNow(currentSettings).first) {
                                    val shot = screenshotVault.evaluateAndCapture(
                                        agentKey = sessionId,
                                        settings = currentSettings,
                                        forceExactMoment = true,
                                        captureFn = { rawCaptureBytes(mode, sessionWeb) }
                                    )
                                    if (shot is CaptureDecision.Captured) {
                                        lastShotPath = shot.filePath
                                        shotsCaptured++
                                    }
                                }
                                val summary = toolDecision.bugSummary.ifBlank { toolDecision.thought.take(90) }
                                val bug = BugFinding(
                                    stepIndex = step,
                                    severity = BugSeverity.fromRaw(toolDecision.bugSeverity),
                                    summary = summary,
                                    detail = toolDecision.thought,
                                    screenshotPath = lastShotPath,
                                    stepsToReproduce = recentHistory.takeLast(5)
                                )
                                bugs.add(0, bug)
                                extraBugSummaries.add("${bug.severity.label}: $summary")
                                ToolExecutionResult(
                                    ok = true,
                                    status = "Bug logged",
                                    message = "Recorded ${bug.severity.label} bug: $summary"
                                )
                            }
                            AgentActionType.DONE -> {
                                ToolExecutionResult(
                                    ok = true,
                                    status = "Done",
                                    message = "Goal marked complete: ${toolDecision.thought.ifBlank { "finished" }}"
                                )
                            }
                            else -> {
                                var status = executeDecision(mode, sessionWeb, toolDecision)
                                var changed = false
                                var afterSummary = ""
                                if (toolDecision.action in VERIFY_ACTIONS && status != "Failed") {
                                    delay(320L)
                                    val afterNodes = readUiTree(mode, sessionWeb)
                                    val afterUiSig = afterNodes.take(20).joinToString("|") { "${it.kind}:${it.label}:${it.x},${it.y}" }.hashCode()
                                    updateSession(sessionId) { it.copy(liveElements = afterNodes.take(40)) }
                                    changed = afterUiSig != beforeUiSig
                                    afterSummary = afterNodes.take(15)
                                        .joinToString("; ") { "[${it.kind}] \"${it.label.take(30)}\" @(${it.x},${it.y})" }
                                    status = if (changed) "$status • verified" else "$status • no UI change"
                                }
                                executedStatusFromTool = status
                                executedUiChanged = changed
                                ToolExecutionResult(
                                    ok = !status.startsWith("Failed"),
                                    status = status,
                                    message = "Executed ${toolDecision.action.name} (${formatTargetInfo(mode, toolDecision)}): $status",
                                    uiChanged = changed,
                                    afterUiSummary = afterSummary
                                )
                            }
                        }
                    }
                    )
                )

                if (unifiedResult.isFailure) {
                    val msg = unifiedResult.exceptionOrNull()?.message ?: "AI request failed"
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
                if (unifiedResponse.fallbackUsed && unifiedResponse.fallbackBanner != null) {
                    updateSession(sessionId) {
                        it.copy(
                            activeProfileName = "${answeredBy.name} (fallback)",
                            currentPhase = unifiedResponse.fallbackBanner
                        )
                    }
                } else {
                    updateSession(sessionId) {
                        it.copy(activeProfileName = answeredBy.name)
                    }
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
                            thought = toolOutcome.modelFinalReply.ifBlank {
                                decision.thought.ifBlank { "Requested exact-moment screenshot for next step." }
                            },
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
                        } else if (!execStatus.startsWith("Failed")) {
                            consecutiveNoProgress++
                        }
                    }
                } else {
                    updateSession(sessionId) {
                        it.copy(
                            currentPhase = "Acting: ${decision.action.name}",
                            latestThought = decision.thought,
                            lastReticleX = if (decision.action in POINTER_ACTIONS) decision.x else null,
                            lastReticleY = if (decision.action in POINTER_ACTIONS) decision.y else null
                        )
                    }
                    execStatus = executeDecision(mode, sessionWeb, decision)
                    if (decision.action in VERIFY_ACTIONS && execStatus != "Failed") {
                        delay(320L)
                        val afterNodes = readUiTree(mode, sessionWeb)
                        val afterUiSig = afterNodes.take(20).joinToString("|") { "${it.kind}:${it.label}:${it.x},${it.y}" }.hashCode()
                        updateSession(sessionId) { it.copy(liveElements = afterNodes.take(40)) }
                        execStatus = if (afterUiSig != beforeUiSig) {
                            "$execStatus • verified"
                        } else {
                            consecutiveNoProgress++
                            "$execStatus • no UI change"
                        }
                    }
                }

                // Token & cost estimate per step
                val stepTokens = if (profile.provider == com.auraspace.app.model.AiProvider.OFFLINE_HEURISTIC) 0
                else (600 + uiNodes.size * 18 + (if (usedScreenshot) 1050 else 0))
                val stepCostUsd = if (profile.provider.isLocalOnly || profile.provider.isFreeTier) 0f else (stepTokens / 1_000_000f) * 1.25f
                val prevTokens = _sessions.value.firstOrNull { it.sessionId == sessionId }?.tokensUsed ?: 0
                val prevCost = _sessions.value.firstOrNull { it.sessionId == sessionId }?.costUsd ?: 0f
                val nextTokens = prevTokens + stepTokens
                val nextCost = prevCost + stepCostUsd

                // Automatic failure recovery: scroll or back if an action fails or stalls
                if (currentSettings.autoRecoveryEnabled &&
                    (execStatus.startsWith("Failed") || consecutiveNoProgress >= currentSettings.maxRecoveryRetries) &&
                    decision.action != AgentActionType.DONE &&
                    decision.action != AgentActionType.REPORT_BUG
                ) {
                    stepHasRecovery = true
                    val recoveryAction = if (consecutiveNoProgress % 2 == 0) {
                        executeDecision(
                            mode,
                            sessionWeb,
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
                        executeDecision(
                            mode,
                            sessionWeb,
                            AgentDecision(thought = "Auto-recovery back", action = AgentActionType.PRESS_BACK)
                        )
                        "Recovered (back)"
                    }
                    execStatus = recoveryAction
                    consecutiveNoProgress = 0
                } else if (execStatus == "Failed") {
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
                            captureFn = { rawCaptureBytes(mode, sessionWeb) }
                        )
                        if (shot is CaptureDecision.Captured) {
                            lastShotPath = shot.filePath
                            shotsCaptured++
                        }
                    }
                    val bug = BugFinding(
                        stepIndex = step,
                        severity = BugSeverity.fromRaw(decision.bugSeverity),
                        summary = decision.bugSummary.ifBlank { decision.thought.take(90) },
                        detail = decision.thought,
                        screenshotPath = lastShotPath,
                        stepsToReproduce = recentHistory.takeLast(5)
                    )
                    bugs.add(0, bug)
                }

                val nativeToolUsed = toolOutcome.traces.any { it.usedNativeToolCall }
                val baseTargetDesc = formatTargetInfo(mode, decision)
                val targetDesc = if (nativeToolUsed) {
                    "tool:${decision.action.name.lowercase()} $baseTargetDesc"
                } else {
                    baseTargetDesc
                }
                val combinedThought = buildString {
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
                }.trim()

                val stepLog = AgentStepLog(
                    stepIndex = step,
                    action = decision.action,
                    thought = combinedThought,
                    targetInfo = targetDesc,
                    status = execStatus,
                    screenshotUsed = usedScreenshot,
                    isRecovery = stepHasRecovery
                )
                logs.add(0, stepLog)
                recentHistory.add("${decision.action.name} $targetDesc — ${combinedThought.take(75)}")

                if (decision.action in RECORDABLE_ACTIONS) {
                    recorded.add(
                        RecordedAction(
                            action = decision.action,
                            x = decision.x,
                            y = decision.y,
                            x2 = decision.x2,
                            y2 = decision.y2,
                            text = decision.text,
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
                        lastRegressionDiff = lastRegressionDiff
                    )
                }

                // Persist crash/reboot resume checkpoint after every step
                val cp = com.auraspace.app.model.ActiveSessionCheckpoint(
                    targetId = target.id,
                    targetName = target.name,
                    targetType = target.type,
                    targetAddress = target.target,
                    componentName = target.componentName,
                    profileId = profile.id,
                    goal = cleanGoal,
                    nextStepIndex = step + 1,
                    maxSteps = maxSteps,
                    recentHistory = recentHistory.takeLast(6),
                    tokensUsed = nextTokens,
                    costUsd = nextCost
                )
                _savedCheckpoint.value = cp
                preferences.saveCheckpoint(cp)

                // Budget limit safety stop
                if (nextTokens >= currentSettings.maxTokenBudgetPerSession || nextCost >= currentSettings.maxCostBudgetUsd) {
                    outcome = "Paused: budget limit reached (${nextTokens} tok / $${"%.3f".format(nextCost)})"
                    updateSession(sessionId) {
                        it.copy(runState = AgentRunState.PAUSED, currentPhase = outcome)
                    }
                    handle.isPaused = true
                }

                if (decision.action == AgentActionType.DONE) {
                    outcome = "Completed: ${decision.thought.ifBlank { "Goal finished" }}"
                    preferences.saveTrajectory(
                        com.auraspace.app.model.TrajectoryMemory(
                            targetName = target.name,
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

                delay(Random.nextLong(650L, 1300L))
            }
        } finally {
            val finalSnap = _sessions.value.firstOrNull { it.sessionId == sessionId }
            if (logs.isNotEmpty() || bugs.isNotEmpty() || outcome.startsWith("Error")) {
                val report = SessionReport(
                    targetName = target.name,
                    targetType = target.type,
                    goal = cleanGoal,
                    profileName = profile.name,
                    modelId = profile.modelId,
                    sandboxMode = mode,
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
                prependReport(report)
            }
            finishHandle(sessionId)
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
            if (mode == SandboxMode.WEB_SANDBOX) primaryWebSandbox.loadUrl(target.target)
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
        val script = ReplayScript(
            name = name.ifBlank { "${report.targetName} Flow" },
            targetId = "",
            targetName = report.targetName,
            targetType = report.targetType,
            targetAddress = if (report.targetType == SpaceItemType.WEB_APP) {
                preferences.loadSpaceItems().firstOrNull { it.name == report.targetName }?.target.orEmpty()
            } else {
                preferences.loadSpaceItems().firstOrNull { it.name == report.targetName }?.target.orEmpty()
            },
            componentName = preferences.loadSpaceItems().firstOrNull { it.name == report.targetName }?.componentName.orEmpty(),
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
        if (handle?.webSandbox != null && handle.webSandbox !== primaryWebSandbox) {
            handle.webSandbox.detachFromHost(context)
            handle.webSandbox.destroy()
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

    fun resolveSandboxMode(target: SpaceItem): SandboxMode {
        return when (target.type) {
            SpaceItemType.WEB_APP -> SandboxMode.WEB_SANDBOX
            SpaceItemType.INSTALLED_APP -> if (shizukuSandbox.isReady()) {
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY
            } else {
                SandboxMode.ACCESSIBILITY_FOREGROUND
            }
        }
    }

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

    private suspend fun executeDecision(mode: SandboxMode, web: WebSandboxManager?, decision: AgentDecision): String {
        val activeWeb = web ?: primaryWebSandbox
        return when (decision.action) {
            AgentActionType.WAIT -> {
                delay(decision.durationMs.coerceIn(250L, 2500L))
                "Waited"
            }
            AgentActionType.CAPTURE_MOMENT -> "Queued"
            AgentActionType.REPORT_BUG -> "Bug logged"
            AgentActionType.DONE -> "Done"
            AgentActionType.TAP -> when (mode) {
                SandboxMode.WEB_SANDBOX -> { activeWeb.performHumanTap(decision.x, decision.y); "Tapped" }
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> if (shizukuSandbox.tap(decision.x, decision.y, Random.nextInt(50, 95))) "Tapped" else "Failed"
                SandboxMode.ACCESSIBILITY_FOREGROUND -> if (AuraAccessibilityService.instance?.performHumanTap(decision.x, decision.y, Random.nextLong(50L, 95L)) == true) "Tapped" else "Failed"
                else -> "Idle"
            }
            AgentActionType.DOUBLE_TAP -> {
                when (mode) {
                    SandboxMode.WEB_SANDBOX -> {
                        activeWeb.performHumanTap(decision.x, decision.y, 55L)
                        delay(Random.nextLong(70L, 120L))
                        activeWeb.performHumanTap(decision.x, decision.y, 55L)
                    }
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> {
                        shizukuSandbox.tap(decision.x, decision.y, 55)
                        delay(Random.nextLong(70L, 120L))
                        shizukuSandbox.tap(decision.x, decision.y, 55)
                    }
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> {
                        AuraAccessibilityService.instance?.performHumanTap(decision.x, decision.y, 55L)
                        delay(Random.nextLong(70L, 120L))
                        AuraAccessibilityService.instance?.performHumanTap(decision.x, decision.y, 55L)
                    }
                    else -> Unit
                }
                "Double-tapped"
            }
            AgentActionType.LONG_PRESS -> {
                val hold = decision.durationMs.coerceIn(500L, 1600L)
                when (mode) {
                    SandboxMode.WEB_SANDBOX -> activeWeb.performHumanTap(decision.x, decision.y, hold)
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.tap(decision.x, decision.y, hold.toInt())
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.performHumanTap(decision.x, decision.y, hold)
                    else -> Unit
                }
                "Long-pressed"
            }
            AgentActionType.LONG_PRESS_DRAG -> when (mode) {
                SandboxMode.WEB_SANDBOX -> { activeWeb.performLongPressDrag(decision.x, decision.y, decision.x2, decision.y2); "Dragged" }
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> if (shizukuSandbox.longPressDrag(decision.x, decision.y, decision.x2, decision.y2)) "Dragged" else "Failed"
                SandboxMode.ACCESSIBILITY_FOREGROUND -> if (AuraAccessibilityService.instance?.performLongPressDrag(decision.x, decision.y, decision.x2, decision.y2) == true) "Dragged" else "Failed"
                else -> "Idle"
            }
            AgentActionType.SWIPE -> when (mode) {
                SandboxMode.WEB_SANDBOX -> { activeWeb.performHumanSwipe(decision.x, decision.y, decision.x2, decision.y2, decision.durationMs); "Swiped" }
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> if (shizukuSandbox.swipe(decision.x, decision.y, decision.x2, decision.y2, decision.durationMs.toInt())) "Swiped" else "Failed"
                SandboxMode.ACCESSIBILITY_FOREGROUND -> if (AuraAccessibilityService.instance?.performHumanSwipe(decision.x, decision.y, decision.x2, decision.y2, decision.durationMs) == true) "Swiped" else "Failed"
                else -> "Idle"
            }
            AgentActionType.FLING -> when (mode) {
                SandboxMode.WEB_SANDBOX -> { activeWeb.performFling(decision.x, decision.y, decision.x2, decision.y2); "Flinged" }
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> if (shizukuSandbox.fling(decision.x, decision.y, decision.x2, decision.y2)) "Flinged" else "Failed"
                SandboxMode.ACCESSIBILITY_FOREGROUND -> if (AuraAccessibilityService.instance?.performFling(decision.x, decision.y, decision.x2, decision.y2) == true) "Flinged" else "Failed"
                else -> "Idle"
            }
            AgentActionType.PINCH_IN, AgentActionType.PINCH_OUT -> {
                val pinchOut = decision.action == AgentActionType.PINCH_OUT
                when (mode) {
                    SandboxMode.WEB_SANDBOX -> { activeWeb.performPinch(decision.x, decision.y, pinchOut); if (pinchOut) "Zoomed in" else "Zoomed out" }
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> if (shizukuSandbox.pinch(pinchOut)) "Pinched" else "Failed"
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> if (AuraAccessibilityService.instance?.performPinch(decision.x, decision.y, pinchOut) == true) "Pinched" else "Failed"
                    else -> "Idle"
                }
            }
            AgentActionType.TYPE_TEXT -> when (mode) {
                SandboxMode.WEB_SANDBOX -> { activeWeb.typeTextAt(decision.x, decision.y, decision.text); "Typed" }
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> if (shizukuSandbox.typeText(decision.x, decision.y, decision.text)) "Typed" else "Failed"
                SandboxMode.ACCESSIBILITY_FOREGROUND -> if (AuraAccessibilityService.instance?.typeTextAt(decision.x, decision.y, decision.text) == true) "Typed" else "Failed"
                else -> "Idle"
            }
            AgentActionType.PRESS_BACK -> when (mode) {
                SandboxMode.WEB_SANDBOX -> if (activeWeb.goBack()) "Back" else "At root"
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> if (shizukuSandbox.pressKey(KeyEvent.KEYCODE_BACK)) "Back" else "Failed"
                SandboxMode.ACCESSIBILITY_FOREGROUND -> if (AuraAccessibilityService.instance?.pressBack() == true) "Back" else "Failed"
                else -> "Idle"
            }
            AgentActionType.PRESS_HOME -> when (mode) {
                SandboxMode.WEB_SANDBOX -> "Skipped"
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> if (shizukuSandbox.pressKey(KeyEvent.KEYCODE_HOME)) "Home" else "Failed"
                SandboxMode.ACCESSIBILITY_FOREGROUND -> if (AuraAccessibilityService.instance?.pressHome() == true) "Home" else "Failed"
                else -> "Idle"
            }
        }
    }

    private fun formatTargetInfo(mode: SandboxMode, decision: AgentDecision): String = when (decision.action) {
        AgentActionType.TAP,
        AgentActionType.DOUBLE_TAP,
        AgentActionType.LONG_PRESS,
        AgentActionType.PINCH_IN,
        AgentActionType.PINCH_OUT -> "(${decision.x.toInt()}, ${decision.y.toInt()})"
        AgentActionType.SWIPE,
        AgentActionType.FLING,
        AgentActionType.LONG_PRESS_DRAG -> "(${decision.x.toInt()},${decision.y.toInt()})→(${decision.x2.toInt()},${decision.y2.toInt()})"
        AgentActionType.TYPE_TEXT -> "\"${decision.text.take(28)}\""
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
        if (handle?.webSandbox != null && handle.webSandbox !== primaryWebSandbox) {
            handle.webSandbox.detachFromHost(context)
            handle.webSandbox.destroy()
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
                val label = if (s.runState == AgentRunState.PAUSED) "Paused • Step ${s.stepIndex}/${s.maxSteps}" else "Step ${s.stepIndex}/${s.maxSteps} • ${s.sandboxMode.label}"
                AgentForegroundService.startOrUpdate(
                    context,
                    s.activeTarget?.name ?: "Sandbox",
                    label,
                    isPaused = allPaused
                )
            } else {
                val statusText = (if (allPaused) "Paused • " else "") + active.joinToString(", ") { it.activeTarget?.name ?: "App" }.take(60)
                AgentForegroundService.startOrUpdate(
                    context,
                    "${active.size} Agents",
                    statusText,
                    isPaused = allPaused
                )
            }
        }
    }

    private fun resolveLaunchComponent(packageName: String): String {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return ""
        return intent.component?.flattenToShortString().orEmpty()
    }

    private fun launchAppOnDefaultDisplay(packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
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
