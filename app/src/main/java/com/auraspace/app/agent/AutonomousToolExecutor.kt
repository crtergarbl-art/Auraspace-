package com.auraspace.app.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import com.auraspace.app.ai.ObservationRedactor
import com.auraspace.app.ai.ToolExecutionResult
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentDecision
import com.auraspace.app.model.ExecutionMode
import com.auraspace.app.model.SandboxMode
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import com.auraspace.app.model.TargetSessionContext
import com.auraspace.app.model.UiNodeSummary
import com.auraspace.app.sandbox.AuraAccessibilityService
import com.auraspace.app.sandbox.ShizukuSandboxManager
import com.auraspace.app.sandbox.WebNavigationCheck
import com.auraspace.app.sandbox.WebNavigationVerdict
import com.auraspace.app.sandbox.WebSandboxManager
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * Mutable per-session runtime state supporting multi-app task execution,
 * navigation stack return, cross-app task memory, and duplicate-action protection.
 */
internal class AutonomousRunState(
    initialTarget: SpaceItem,
    initialMode: SandboxMode,
    var webSandbox: WebSandboxManager?
) {
    @Volatile
    var currentTarget: SpaceItem = initialTarget

    @Volatile
    var sandboxMode: SandboxMode = initialMode

    @Volatile
    var currentExactUrl: String = initialTarget.target

    @Volatile
    var currentTabKey: String = initialTarget.id

    var executionMode: ExecutionMode = ExecutionMode.AI_ONLY
    var controllerId: String = ""
    var controllerType: String = ""

    val targetStack: MutableList<TargetSessionContext> = mutableListOf()
    val taskNotes: LinkedHashMap<String, String> = LinkedHashMap()
    val variables: LinkedHashMap<String, String> = LinkedHashMap()
    val taskPlan: MutableList<String> = mutableListOf()

    var lastActionSignature: String = ""
    var consecutiveDuplicateActions: Int = 0
    var securityPauseReason: String? = null
    var lastVerifiedSummary: String = ""
}

internal object AutonomousToolExecutor {

    fun buildInitialPlan(target: SpaceItem, goal: String): List<String> {
        val lower = goal.lowercase()
        val steps = mutableListOf("Inspect ${target.name} screen & extract task details")
        if ("link" in lower || "open" in lower || "switch" in lower || "app" in lower) {
            steps.add("Route destination links via registered apps/sites")
        } else {
            steps.add("Locate controls & perform authorized actions")
        }
        steps.add("Verify result & update task state")
        if (steps.size < 4 && ("return" in lower || "back" in lower || "continue" in lower)) {
            steps.add("Return to ${target.name} and continue workflow")
        }
        return steps
    }

    fun buildActionSignature(decision: AgentDecision, beforeUiSig: Int): String {
        val qx = (decision.x / 25f).toInt()
        val qy = (decision.y / 25f).toInt()
        return listOf(
            decision.action.name,
            decision.elementIndex.toString(),
            decision.selector,
            decision.elementLabel.lowercase(),
            decision.targetUrlOrApp.lowercase(),
            decision.text.take(24),
            "$qx,$qy",
            beforeUiSig.toString()
        ).joinToString("#")
    }

    fun applyWebPolicy(
        web: WebSandboxManager?,
        activeTarget: SpaceItem,
        registeredItemsProvider: () -> List<SpaceItem>
    ) {
        web?.setNavigationPolicy { candidateUrl ->
            val allowed = ApplicationRouter.isWebNavigationAllowed(
                candidateUrl = candidateUrl,
                activeTarget = activeTarget,
                registeredItems = registeredItemsProvider()
            )
            if (allowed) {
                WebNavigationCheck(WebNavigationVerdict.ALLOW)
            } else {
                WebNavigationCheck(
                    WebNavigationVerdict.BLOCK,
                    "Blocked unregistered external domain"
                )
            }
        }
    }

    fun resolveSandboxMode(target: SpaceItem, shizukuSandbox: ShizukuSandboxManager): SandboxMode {
        return when (target.type) {
            SpaceItemType.WEB_APP -> SandboxMode.WEB_SANDBOX
            SpaceItemType.INSTALLED_APP -> if (shizukuSandbox.isReady()) {
                SandboxMode.SHIZUKU_VIRTUAL_DISPLAY
            } else {
                SandboxMode.ACCESSIBILITY_FOREGROUND
            }
        }
    }

    suspend fun activateTarget(
        context: Context,
        target: SpaceItem,
        explicitUrl: String?,
        mode: SandboxMode,
        web: WebSandboxManager?,
        shizukuSandbox: ShizukuSandboxManager,
        registeredItemsProvider: () -> List<SpaceItem>,
        tabKey: String = target.id,
        preserveExistingPage: Boolean = false
    ): Pair<Boolean, String> {
        return when (mode) {
            SandboxMode.WEB_SANDBOX -> {
                val activeWeb = web ?: return false to "Web sandbox unavailable"
                applyWebPolicy(activeWeb, target, registeredItemsProvider)
                val urlToLoad = explicitUrl?.takeIf { it.startsWith("http", ignoreCase = true) } ?: target.target
                val res = activeWeb.activateOrSwitchTargetTab(tabKey, urlToLoad, preserveExistingPage)
                if (res.first) {
                    true to "Loaded ${target.name} ($urlToLoad)"
                } else {
                    val blocked = activeWeb.lastBlockedNavigation
                    false to (if (blocked.isNotBlank()) "Blocked navigation: $blocked" else "Failed to load $urlToLoad: ${res.second}")
                }
            }
            SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> {
                val comp = target.componentName.ifBlank { resolveLaunchComponent(context, target.target) }
                val ok = if (comp.isNotBlank()) shizukuSandbox.launchComponent(comp) else false
                delay(1200L)
                ok to if (ok) "Launched ${target.name} in Shizuku display" else "Failed to launch ${target.name}"
            }
            SandboxMode.ACCESSIBILITY_FOREGROUND -> {
                val ok = launchAppOnDefaultDisplay(context, target.target, explicitUrl)
                delay(1300L)
                ok to if (ok) "Opened registered app ${target.name}" else "Failed to open ${target.name} (${target.target})"
            }
            SandboxMode.REPLAY_ENGINE, SandboxMode.IDLE -> false to "Unsupported mode $mode"
        }
    }

    suspend fun executeSemanticOrGestureTool(
        context: Context,
        runState: AutonomousRunState,
        decision: AgentDecision,
        primaryWebSandbox: WebSandboxManager,
        shizukuSandbox: ShizukuSandboxManager,
        registeredItemsProvider: () -> List<SpaceItem>
    ): ToolExecutionResult {
        val mode = runState.sandboxMode
        val activeWeb = runState.webSandbox ?: primaryWebSandbox

        return when (decision.action) {
            AgentActionType.READ_PAGE -> executeReadPage(runState, activeWeb, shizukuSandbox)
            AgentActionType.EXTRACT_LINKS -> executeExtractLinks(mode, activeWeb, shizukuSandbox)
            AgentActionType.CLICK_ELEMENT -> {
                val (ok, msg) = when (mode) {
                    SandboxMode.WEB_SANDBOX -> activeWeb.clickElement(decision.elementIndex, decision.selector, decision.elementLabel)
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.clickElement(decision.elementIndex, decision.selector, decision.elementLabel)
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.clickElement(
                        decision.elementIndex,
                        decision.selector,
                        decision.elementLabel
                    ) ?: (false to "Accessibility service not active")
                    else -> false to "No active target"
                }
                ToolExecutionResult(ok = ok, status = if (ok) "Clicked" else "Failed", message = msg, uiChanged = ok)
            }
            AgentActionType.FILL_FIELD -> {
                val (ok, msg) = when (mode) {
                    SandboxMode.WEB_SANDBOX -> activeWeb.fillField(
                        decision.elementIndex,
                        decision.selector,
                        decision.elementLabel,
                        decision.text,
                        decision.submit
                    )
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.fillField(
                        decision.elementIndex,
                        decision.selector,
                        decision.elementLabel,
                        decision.text,
                        decision.submit
                    )
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.fillField(
                        decision.elementIndex,
                        decision.selector,
                        decision.elementLabel,
                        decision.text,
                        decision.submit
                    ) ?: (false to "Accessibility service not active")
                    else -> false to "No active target"
                }
                val safeMsg = ObservationRedactor.redactTextForToolLog("fill_field", msg)
                ToolExecutionResult(ok = ok, status = if (ok) "Filled" else "Failed", message = safeMsg, uiChanged = ok)
            }
            AgentActionType.UPDATE_TASK_PLAN -> {
                if (decision.steps.isNotEmpty()) {
                    runState.taskPlan.clear()
                    runState.taskPlan.addAll(decision.steps)
                }
                ToolExecutionResult(
                    ok = true,
                    status = "Plan updated",
                    message = "Updated task plan (${runState.taskPlan.size} milestones)"
                )
            }
            AgentActionType.SMART_SCROLL -> {
                when (mode) {
                    SandboxMode.WEB_SANDBOX -> {
                        val (ok, msg) = activeWeb.smartScroll(decision.direction, decision.scrollAmountRatio, decision.selector)
                        ToolExecutionResult(ok = ok, status = if (ok) "Scrolled" else "Failed", message = msg, uiChanged = ok)
                    }
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> {
                        val dy = (decision.scrollAmountRatio * 400).toInt()
                        val (sx, sy, ex, ey) = when (decision.direction.lowercase()) {
                            "up" -> listOf(500f, 300f, 500f, 300f + dy)
                            else -> listOf(500f, 700f, 500f, (700f - dy).coerceAtLeast(100f))
                        }
                        val ok = shizukuSandbox.swipe(sx, sy, ex, ey, 250)
                        ToolExecutionResult(ok = ok, status = if (ok) "Scrolled" else "Failed", message = "Shizuku smart scroll ${decision.direction}", uiChanged = ok)
                    }
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> {
                        val ok = if (decision.direction.lowercase() == "up") {
                            AuraAccessibilityService.instance?.performHumanSwipe(500f, 300f, 500f, 700f, 250L) == true
                        } else {
                            AuraAccessibilityService.instance?.performHumanSwipe(500f, 700f, 500f, 300f, 250L) == true
                        }
                        ToolExecutionResult(ok = ok, status = if (ok) "Scrolled" else "Failed", message = "Accessibility smart scroll ${decision.direction}", uiChanged = ok)
                    }
                    else -> ToolExecutionResult(ok = false, status = "Idle", message = "No active sandbox")
                }
            }
            AgentActionType.ELEVATED_ACTION -> {
                val op = decision.elevatedOp.lowercase().trim().ifBlank { decision.direction.lowercase().trim() }
                val targetArg = decision.targetUrlOrApp.ifBlank { runState.currentTarget.target }.trim()
                if (!shizukuSandbox.isReady()) {
                    ToolExecutionResult(
                        ok = false,
                        status = "Shizuku required",
                        message = "Elevated system action '$op' requires an active, authorized Shizuku binder connection."
                    )
                } else {
                    val ok = shizukuSandbox.executeElevatedAction(op, targetArg)
                    val msg = when (op) {
                        "force_stop", "clear_data", "app_info", "open_settings", "install_apk" -> {
                            if (ok) "Executed elevated action '$op' on '$targetArg' via Shizuku."
                            else "Shizuku rejected or failed elevated action '$op' on '$targetArg'."
                        }
                        else -> "Unsupported elevated action '$op'."
                    }
                    ToolExecutionResult(ok = ok, status = if (ok) "Elevated ok" else "Failed", message = msg, uiChanged = ok)
                }
            }
            AgentActionType.OPEN_LINK, AgentActionType.SWITCH_APP -> {
                executeSwitchOrOpenLink(
                    context = context,
                    runState = runState,
                    rawQueryOrUrl = decision.targetUrlOrApp.ifBlank { decision.text },
                    primaryWebSandbox = primaryWebSandbox,
                    shizukuSandbox = shizukuSandbox,
                    registeredItemsProvider = registeredItemsProvider
                )
            }
            AgentActionType.RETURN_TO_PREVIOUS_APP -> {
                if (runState.targetStack.isEmpty()) {
                    ToolExecutionResult(
                        ok = false,
                        status = "No previous app",
                        message = "App navigation stack is empty; already on initial app '${runState.currentTarget.name}'."
                    )
                } else {
                    val prevContext = runState.targetStack.removeAt(runState.targetStack.lastIndex)
                    val prev = prevContext.item
                    val nextMode = resolveSandboxMode(prev, shizukuSandbox)
                    if (nextMode == SandboxMode.WEB_SANDBOX && runState.webSandbox == null) {
                        runState.webSandbox = primaryWebSandbox
                    }
                    val (ok, msg) = activateTarget(
                        context = context,
                        target = prev,
                        explicitUrl = prevContext.exactUrl,
                        mode = nextMode,
                        web = runState.webSandbox ?: primaryWebSandbox,
                        shizukuSandbox = shizukuSandbox,
                        registeredItemsProvider = registeredItemsProvider,
                        tabKey = prevContext.tabKey,
                        preserveExistingPage = true
                    )
                    if (ok) {
                        runState.currentTarget = prev
                        runState.sandboxMode = nextMode
                        runState.currentExactUrl = prevContext.exactUrl
                        runState.currentTabKey = prevContext.tabKey
                    }
                    ToolExecutionResult(
                        ok = ok,
                        status = if (ok) "Returned" else "Failed",
                        message = "Returned to ${prev.name}: $msg",
                        uiChanged = ok
                    )
                }
            }
            AgentActionType.NAVIGATE -> executeNavigate(mode, activeWeb, shizukuSandbox, decision.direction)
            AgentActionType.MANAGE_TABS_DIALOG -> executeTabsOrDialog(mode, activeWeb, decision)
            AgentActionType.WAIT_FOR_CONTENT -> {
                val timeout = decision.durationMs.coerceIn(500L, 10_000L)
                val (ok, msg) = when (mode) {
                    SandboxMode.WEB_SANDBOX -> activeWeb.waitForContent(decision.expectedText, timeout)
                    SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> shizukuSandbox.waitForContent(decision.expectedText, timeout)
                    SandboxMode.ACCESSIBILITY_FOREGROUND -> AuraAccessibilityService.instance?.waitForContent(decision.expectedText, timeout)
                        ?: (false to "Accessibility service unavailable")
                    else -> false to "Idle"
                }
                ToolExecutionResult(ok = ok, status = if (ok) "Ready" else "Timed out", message = msg)
            }
            AgentActionType.VERIFY_STATE -> executeVerifyState(runState, activeWeb, shizukuSandbox, decision.expectedText)
            AgentActionType.RECORD_TASK_NOTE -> {
                val key = decision.noteKey.ifBlank { "note_${runState.taskNotes.size + 1}" }
                val value = ObservationRedactor.redact(decision.text.trim())
                if (value.isBlank()) {
                    ToolExecutionResult(ok = false, status = "Failed", message = "Note value is empty.")
                } else {
                    runState.taskNotes[key] = value
                    ToolExecutionResult(
                        ok = true,
                        status = "Note saved",
                        message = "Saved task note '$key' = '${value.take(120)}'"
                    )
                }
            }
            else -> {
                val status = executeLegacyGesture(mode, activeWeb, shizukuSandbox, decision)
                ToolExecutionResult(
                    ok = !status.startsWith("Failed"),
                    status = status,
                    message = "Executed ${decision.action.name}: $status",
                    uiChanged = status != "Failed" && decision.action != AgentActionType.WAIT
                )
            }
        }
    }

    private suspend fun executeReadPage(
        runState: AutonomousRunState,
        activeWeb: WebSandboxManager,
        shizukuSandbox: ShizukuSandboxManager
    ): ToolExecutionResult {
        return when (runState.sandboxMode) {
            SandboxMode.WEB_SANDBOX -> {
                val snap = activeWeb.readPageSnapshot(2400)
                if (snap.securityOrSessionAlert.contains("CAPTCHA", ignoreCase = true)) {
                    runState.securityPauseReason = snap.securityOrSessionAlert
                }
                val summary = buildString {
                    appendLine("URL: ${snap.url}")
                    appendLine("Title: ${snap.title} (readyState=${snap.readyState}, tabs=${snap.tabCount}, activeTab=${snap.activeTabIndex})")
                    if (snap.pendingDialogSummary.isNotBlank()) appendLine("Pending Dialog: ${snap.pendingDialogSummary}")
                    if (snap.blockedNavigationUrl.isNotBlank()) appendLine("Blocked Nav: ${snap.blockedNavigationUrl}")
                    if (snap.securityOrSessionAlert.isNotBlank()) appendLine("Security/Session Alert: ${snap.securityOrSessionAlert}")
                    appendLine("Visible Text:")
                    appendLine(snap.textContent.ifBlank { "(empty)" })
                }
                ToolExecutionResult(
                    ok = true,
                    status = "Read page",
                    message = "Read webpage '${snap.title.take(40)}' (${snap.textContent.length} chars)",
                    afterUiSummary = ObservationRedactor.redact(summary)
                )
            }
            SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> {
                val (text, alert) = shizukuSandbox.extractVisiblePageText(2400)
                if (alert.contains("CAPTCHA", ignoreCase = true)) runState.securityPauseReason = alert
                val summary = buildString {
                    appendLine("App: ${runState.currentTarget.name} (${runState.currentTarget.target})")
                    if (alert.isNotBlank()) appendLine("Alert: $alert")
                    appendLine(text.ifBlank { "(no visible text)" })
                }
                ToolExecutionResult(ok = true, status = "Read screen", message = "Extracted screen text", afterUiSummary = summary)
            }
            SandboxMode.ACCESSIBILITY_FOREGROUND -> {
                val a11y = AuraAccessibilityService.instance
                    ?: return ToolExecutionResult(ok = false, status = "Failed", message = "Accessibility service not active")
                val (text, alert) = a11y.extractVisiblePageText(2400)
                if (alert.contains("CAPTCHA", ignoreCase = true)) runState.securityPauseReason = alert
                val summary = buildString {
                    appendLine("Foreground Package: ${a11y.getActivePackageName()}")
                    if (alert.isNotBlank()) appendLine("Alert: $alert")
                    appendLine(text.ifBlank { "(no visible text)" })
                }
                ToolExecutionResult(ok = true, status = "Read screen", message = "Extracted screen text", afterUiSummary = summary)
            }
            else -> ToolExecutionResult(ok = false, status = "Failed", message = "No active sandbox")
        }
    }

    private suspend fun executeExtractLinks(
        mode: SandboxMode,
        activeWeb: WebSandboxManager,
        shizukuSandbox: ShizukuSandboxManager
    ): ToolExecutionResult {
        return when (mode) {
            SandboxMode.WEB_SANDBOX -> {
                val snap = activeWeb.readPageSnapshot(800)
                val formatted = if (snap.links.isEmpty()) {
                    "No links found on ${snap.url}"
                } else {
                    snap.links.take(25).mapIndexed { idx, link ->
                        "${idx + 1}. \"${link.label}\" -> ${link.href} @ (${link.x},${link.y})"
                    }.joinToString("\n")
                }
                ToolExecutionResult(
                    ok = true,
                    status = "${snap.links.size} links",
                    message = "Extracted ${snap.links.size} links from page",
                    afterUiSummary = formatted
                )
            }
            SandboxMode.SHIZUKU_VIRTUAL_DISPLAY, SandboxMode.ACCESSIBILITY_FOREGROUND -> {
                val nodes: List<UiNodeSummary> = if (mode == SandboxMode.SHIZUKU_VIRTUAL_DISPLAY) {
                    shizukuSandbox.dumpUiNodes()
                } else {
                    AuraAccessibilityService.instance?.extractUiNodes().orEmpty()
                }
                val linkLike = nodes.filter {
                    it.clickable || it.href.isNotBlank() || it.label.contains("http", ignoreCase = true)
                }.take(25)
                val formatted = linkLike.joinToString("\n") {
                    "[${it.index}] \"${it.label}\" ${it.href} @ (${it.x},${it.y})"
                }.ifBlank { "No links/clickable destinations visible" }
                ToolExecutionResult(
                    ok = true,
                    status = "${linkLike.size} items",
                    message = "Extracted ${linkLike.size} clickable items",
                    afterUiSummary = formatted
                )
            }
            else -> ToolExecutionResult(ok = false, status = "Failed", message = "Idle")
        }
    }

    private suspend fun executeSwitchOrOpenLink(
        context: Context,
        runState: AutonomousRunState,
        rawQueryOrUrl: String,
        primaryWebSandbox: WebSandboxManager,
        shizukuSandbox: ShizukuSandboxManager,
        registeredItemsProvider: () -> List<SpaceItem>
    ): ToolExecutionResult {
        val registered = registeredItemsProvider()
        return when (val route = ApplicationRouter.resolveTarget(rawQueryOrUrl, registered, context.packageManager)) {
            is RouteResolution.BlockedUnregistered -> {
                ToolExecutionResult(
                    ok = false,
                    status = "Blocked (unregistered)",
                    message = route.reason
                )
            }
            is RouteResolution.MatchedWeb -> {
                val prevItem = runState.currentTarget
                val activeWeb = runState.webSandbox ?: primaryWebSandbox
                val prevContext = if (runState.sandboxMode == SandboxMode.WEB_SANDBOX) {
                    activeWeb.captureCurrentTargetContext(
                        item = prevItem,
                        fallbackExactUrl = runState.currentExactUrl,
                        fallbackTabKey = runState.currentTabKey
                    )
                } else {
                    TargetSessionContext(
                        item = prevItem,
                        exactUrl = runState.currentExactUrl,
                        tabKey = runState.currentTabKey
                    )
                }
                if (runState.webSandbox == null) {
                    runState.webSandbox = primaryWebSandbox
                }
                val (ok, msg) = activateTarget(
                    context = context,
                    target = route.item,
                    explicitUrl = route.resolvedUrl,
                    mode = SandboxMode.WEB_SANDBOX,
                    web = runState.webSandbox,
                    shizukuSandbox = shizukuSandbox,
                    registeredItemsProvider = registeredItemsProvider,
                    tabKey = route.item.id,
                    preserveExistingPage = false
                )
                if (ok) {
                    if (prevItem.id != route.item.id) {
                        runState.targetStack.add(prevContext)
                    }
                    runState.currentTarget = route.item
                    runState.sandboxMode = SandboxMode.WEB_SANDBOX
                    runState.currentExactUrl = route.resolvedUrl
                    runState.currentTabKey = route.item.id
                }
                ToolExecutionResult(
                    ok = ok,
                    status = if (ok) "Opened ${route.item.name}" else "Blocked",
                    message = msg,
                    uiChanged = ok
                )
            }
            is RouteResolution.MatchedApp -> {
                val prevItem = runState.currentTarget
                val prevContext = if (runState.sandboxMode == SandboxMode.WEB_SANDBOX) {
                    (runState.webSandbox ?: primaryWebSandbox).captureCurrentTargetContext(
                        item = prevItem,
                        fallbackExactUrl = runState.currentExactUrl,
                        fallbackTabKey = runState.currentTabKey
                    )
                } else {
                    TargetSessionContext(
                        item = prevItem,
                        exactUrl = runState.currentExactUrl,
                        tabKey = runState.currentTabKey
                    )
                }
                val nextMode = resolveSandboxMode(route.item, shizukuSandbox)
                val (ok, msg) = activateTarget(
                    context = context,
                    target = route.item,
                    explicitUrl = route.launchUrl,
                    mode = nextMode,
                    web = runState.webSandbox,
                    shizukuSandbox = shizukuSandbox,
                    registeredItemsProvider = registeredItemsProvider,
                    tabKey = route.item.id,
                    preserveExistingPage = false
                )
                if (ok) {
                    if (prevItem.id != route.item.id) {
                        runState.targetStack.add(prevContext)
                    }
                    runState.currentTarget = route.item
                    runState.sandboxMode = nextMode
                    runState.currentExactUrl = route.launchUrl.orEmpty().ifBlank { route.item.target }
                    runState.currentTabKey = route.item.id
                }
                ToolExecutionResult(
                    ok = ok,
                    status = if (ok) "Switched to ${route.item.name}" else "Failed",
                    message = msg,
                    uiChanged = ok
                )
            }
        }
    }

    private suspend fun executeNavigate(
        mode: SandboxMode,
        activeWeb: WebSandboxManager,
        shizukuSandbox: ShizukuSandboxManager,
        direction: String
    ): ToolExecutionResult {
        val dir = direction.trim().lowercase().ifBlank { "back" }
        return when (mode) {
            SandboxMode.WEB_SANDBOX -> when (dir) {
                "back" -> {
                    val ok = activeWeb.goBack()
                    delay(400L)
                    ToolExecutionResult(ok = ok, status = if (ok) "Back" else "At root", message = if (ok) "Navigated back" else "Already at first page", uiChanged = ok)
                }
                "forward" -> {
                    val ok = activeWeb.goForward()
                    delay(400L)
                    ToolExecutionResult(ok = ok, status = if (ok) "Forward" else "No forward history", message = if (ok) "Navigated forward" else "No forward page", uiChanged = ok)
                }
                "reload" -> {
                    activeWeb.reload()
                    activeWeb.waitForPageStable(3500L)
                    ToolExecutionResult(ok = true, status = "Reloaded", message = "Reloaded ${activeWeb.currentUrl.value}", uiChanged = true)
                }
                else -> ToolExecutionResult(ok = false, status = "Skipped", message = "Home not applicable inside WebView")
            }
            SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> {
                val key = if (dir == "home") KeyEvent.KEYCODE_HOME else KeyEvent.KEYCODE_BACK
                val ok = shizukuSandbox.pressKey(key)
                ToolExecutionResult(ok = ok, status = if (ok) dir.replaceFirstChar { it.uppercase() } else "Failed", message = "Shizuku navigate $dir", uiChanged = ok)
            }
            SandboxMode.ACCESSIBILITY_FOREGROUND -> {
                val a11y = AuraAccessibilityService.instance
                val ok = if (dir == "home") a11y?.pressHome() == true else a11y?.pressBack() == true
                ToolExecutionResult(ok = ok, status = if (ok) dir.replaceFirstChar { it.uppercase() } else "Failed", message = "Accessibility navigate $dir", uiChanged = ok)
            }
            else -> ToolExecutionResult(ok = false, status = "Idle", message = "No active sandbox")
        }
    }

    private suspend fun executeTabsOrDialog(
        mode: SandboxMode,
        activeWeb: WebSandboxManager,
        decision: AgentDecision
    ): ToolExecutionResult {
        val op = decision.direction.lowercase()
        if (mode == SandboxMode.WEB_SANDBOX) {
            return when (op) {
                "list_tabs" -> {
                    val tabs = activeWeb.listTabs()
                    val summary = tabs.joinToString("\n") { (idx, title) -> "Tab $idx: $title" }
                    ToolExecutionResult(ok = true, status = "${tabs.size} tab(s)", message = "Listed ${tabs.size} tabs", afterUiSummary = summary)
                }
                "switch_tab" -> {
                    val ok = activeWeb.switchTab(decision.tabIndex)
                    ToolExecutionResult(ok = ok, status = if (ok) "Switched tab" else "Invalid tab", message = "switchTab(${decision.tabIndex})", uiChanged = ok)
                }
                "close_tab" -> {
                    val ok = activeWeb.closeTab(decision.tabIndex)
                    ToolExecutionResult(ok = ok, status = if (ok) "Closed tab" else "Cannot close", message = "closeTab(${decision.tabIndex})", uiChanged = ok)
                }
                "accept_dialog", "prompt_dialog" -> {
                    val ok = activeWeb.resolvePendingDialog(accept = true, promptInput = decision.text)
                    ToolExecutionResult(ok = ok, status = if (ok) "Accepted dialog" else "No dialog", message = "resolvePendingDialog(accept=true)", uiChanged = ok)
                }
                "dismiss_dialog" -> {
                    val ok = activeWeb.resolvePendingDialog(accept = false)
                    ToolExecutionResult(ok = ok, status = if (ok) "Dismissed dialog" else "No dialog", message = "resolvePendingDialog(accept=false)", uiChanged = ok)
                }
                else -> ToolExecutionResult(ok = false, status = "Failed", message = "Unknown tab/dialog operation '$op'")
            }
        }
        val accept = op in setOf("accept_dialog", "prompt_dialog")
        val (ok, msg) = AuraAccessibilityService.instance?.handleAlertDialog(accept)
            ?: (false to "Accessibility service inactive")
        return ToolExecutionResult(ok = ok, status = if (ok) "Handled dialog" else "Failed", message = msg, uiChanged = ok)
    }

    private suspend fun executeVerifyState(
        runState: AutonomousRunState,
        activeWeb: WebSandboxManager,
        shizukuSandbox: ShizukuSandboxManager,
        expectedText: String
    ): ToolExecutionResult {
        val needle = expectedText.trim()
        if (needle.isEmpty()) {
            return ToolExecutionResult(ok = false, status = "Failed", message = "expectedText is required for verify_state.")
        }
        val lowerNeedle = needle.lowercase()
        val matched = when (runState.sandboxMode) {
            SandboxMode.WEB_SANDBOX -> {
                val snap = activeWeb.readPageSnapshot(3000)
                val haystack = "${snap.url}\n${snap.title}\n${snap.textContent}".lowercase()
                lowerNeedle in haystack
            }
            SandboxMode.SHIZUKU_VIRTUAL_DISPLAY -> {
                val (txt, _) = shizukuSandbox.extractVisiblePageText(3000)
                lowerNeedle in txt.lowercase()
            }
            SandboxMode.ACCESSIBILITY_FOREGROUND -> {
                val (txt, _) = AuraAccessibilityService.instance?.extractVisiblePageText(3000) ?: ("" to "")
                lowerNeedle in txt.lowercase()
            }
            else -> false
        }
        if (matched) {
            runState.lastVerifiedSummary = "Verified '$needle' in ${runState.currentTarget.name}"
        }
        return ToolExecutionResult(
            ok = matched,
            status = if (matched) "Verified" else "Not found",
            message = if (matched) "Confirmed '$needle' is present on screen." else "Expected text '$needle' is not currently visible."
        )
    }

    suspend fun executeLegacyGesture(
        mode: SandboxMode,
        activeWeb: WebSandboxManager,
        shizukuSandbox: ShizukuSandboxManager,
        decision: AgentDecision
    ): String {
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
            else -> "Executed"
        }
    }

    fun resolveLaunchComponent(context: Context, packageName: String): String {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return ""
        return intent.component?.flattenToShortString().orEmpty()
    }

    fun launchAppOnDefaultDisplay(context: Context, packageName: String, deepLinkUrl: String? = null): Boolean {
        if (!deepLinkUrl.isNullOrBlank()) {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
                setPackage(packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val started = runCatching { context.startActivity(viewIntent); true }.getOrDefault(false)
            if (started) return true
        }
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }
}
