package com.auraspace.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SpaceItemType {
    INSTALLED_APP,
    WEB_APP
}

data class SpaceItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: SpaceItemType,
    val target: String, // packageName for INSTALLED_APP, https:// URL for WEB_APP
    val componentName: String = "", // optional package/.Activity for INSTALLED_APP
    val addedAtMs: Long = System.currentTimeMillis()
)

enum class AiProvider(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val requiresApiKey: Boolean = true,
    val isLocalOnly: Boolean = false,
    val isFreeTier: Boolean = false,
    val accessHint: String = "API key required"
) {
    GEMINI_BUILTIN(
        displayName = "Gemini (Built-in)",
        defaultBaseUrl = "firebase-ai://builtin",
        defaultModel = "gemini-4-hydrogen",
        requiresApiKey = false,
        isLocalOnly = false,
        isFreeTier = true,
        accessHint = "Built-in • Free • No key needed"
    ),
    OFFLINE_HEURISTIC(
        displayName = "On-Device Offline",
        defaultBaseUrl = "local://on-device",
        defaultModel = "auraspace-heuristic-v1",
        requiresApiKey = false,
        isLocalOnly = true,
        isFreeTier = true,
        accessHint = "100% on-device • Free • Zero data leaves phone"
    ),
    OLLAMA_CUSTOM(
        displayName = "Ollama / Local Endpoint",
        defaultBaseUrl = "http://127.0.0.1:11434/v1",
        defaultModel = "qwen2.5vl:7b",
        requiresApiKey = false,
        isLocalOnly = true,
        isFreeTier = true,
        accessHint = "Local server • Free • Key optional"
    ),
    OPENROUTER_FREE(
        displayName = "OpenRouter Free",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "openrouter/free",
        requiresApiKey = true,
        isFreeTier = true,
        accessHint = "Free router key • openrouter.ai"
    ),
    GROQ_DEEPSEEK(
        displayName = "Groq Free Tier",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "meta-llama/llama-4-scout-17b-16e-instruct",
        requiresApiKey = true,
        isFreeTier = true,
        accessHint = "Free tier key • console.groq.com"
    ),
    CLOUDFLARE_WORKERS_AI(
        displayName = "Cloudflare Workers AI",
        defaultBaseUrl = "https://api.cloudflare.com/client/v4",
        defaultModel = "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
        requiresApiKey = true,
        isFreeTier = true,
        accessHint = "10k Neurons/day free • Account ID + Token"
    ),
    GITHUB_MODELS(
        displayName = "GitHub Models",
        defaultBaseUrl = "https://models.inference.ai.azure.com",
        defaultModel = "gpt-4o-mini",
        requiresApiKey = true,
        isFreeTier = true,
        accessHint = "Free GitHub token • models"
    ),
    HUGGINGFACE_FREE(
        displayName = "Hugging Face Router",
        defaultBaseUrl = "https://router.huggingface.co/v1",
        defaultModel = "Qwen/Qwen2.5-VL-7B-Instruct",
        requiresApiKey = true,
        isFreeTier = true,
        accessHint = "Free HF token • huggingface.co"
    ),
    CEREBRAS_FREE(
        displayName = "Cerebras Free Tier",
        defaultBaseUrl = "https://api.cerebras.ai/v1",
        defaultModel = "llama-3.3-70b",
        requiresApiKey = true,
        isFreeTier = true,
        accessHint = "Free tier key • cloud.cerebras.ai"
    ),
    GEMINI(
        displayName = "Google AI Studio (Gemini)",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-3.8-flash",
        isFreeTier = true,
        accessHint = "Free tier key • aistudio.google.com"
    ),
    OPENAI(
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        accessHint = "Own API key encrypted"
    ),
    ANTHROPIC(
        displayName = "Anthropic Claude",
        defaultBaseUrl = "https://api.anthropic.com/v1",
        defaultModel = "claude-sonnet-4-20250514",
        accessHint = "Own API key encrypted"
    ),
    OPENROUTER(
        displayName = "OpenRouter (All Models)",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemma-3-27b-it:free",
        accessHint = "Own API key encrypted"
    )
}

data class AiProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val provider: AiProvider,
    val baseUrl: String = provider.defaultBaseUrl,
    val modelId: String = provider.defaultModel,
    val apiKey: String = "",
    val accountId: String = "",
    val persona: String = DEFAULT_QA_PERSONA,
    val visionEnabled: Boolean = true,
    val fallbackEnabled: Boolean = true
) {
    fun hasRequiredCredentials(): Boolean {
        if (!provider.requiresApiKey) return true
        if (provider == AiProvider.CLOUDFLARE_WORKERS_AI) {
            return apiKey.isNotBlank() && accountId.isNotBlank()
        }
        return apiKey.isNotBlank()
    }

    fun missingCredentialReason(): String? {
        if (!provider.requiresApiKey) return null
        if (provider == AiProvider.CLOUDFLARE_WORKERS_AI) {
            if (accountId.isBlank() && apiKey.isBlank()) return "Missing Cloudflare Account ID and API token"
            if (accountId.isBlank()) return "Missing Cloudflare Account ID"
            if (apiKey.isBlank()) return "Missing Cloudflare API token"
            return null
        }
        return if (apiKey.isBlank()) "Missing API key for ${provider.displayName}" else null
    }

    companion object {
        const val DEFAULT_QA_PERSONA =
            "Careful, human-like Android user and QA tester. Explore systematically, verify visible states, check for layout glitches, dead buttons, or crashes, and move at a natural human pace."

        val GEMINI_FREE_MODELS = listOf(
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemini-4-hydrogen",
            "gemma-4"
        )
    }
}

enum class AgentActionType {
    TAP,
    DOUBLE_TAP,
    LONG_PRESS,
    LONG_PRESS_DRAG,
    SWIPE,
    FLING,
    PINCH_IN,
    PINCH_OUT,
    TYPE_TEXT,
    PRESS_BACK,
    PRESS_HOME,
    CAPTURE_MOMENT,
    WAIT,
    REPORT_BUG,
    DONE,
    CLICK_ELEMENT,
    FILL_FIELD,
    OPEN_LINK,
    SWITCH_APP,
    RETURN_TO_PREVIOUS_APP,
    READ_PAGE,
    EXTRACT_LINKS,
    NAVIGATE,
    MANAGE_TABS_DIALOG,
    WAIT_FOR_CONTENT,
    VERIFY_STATE,
    RECORD_TASK_NOTE,
    UPDATE_TASK_PLAN,
    SMART_SCROLL,
    ELEVATED_ACTION;

    companion object {
        fun fromRaw(raw: String?): AgentActionType {
            return when (raw?.trim()?.lowercase()) {
                "tap", "click" -> TAP
                "double_tap", "doubleclick" -> DOUBLE_TAP
                "long_press", "longpress" -> LONG_PRESS
                "long_press_drag", "drag", "longpressdrag" -> LONG_PRESS_DRAG
                "swipe", "scroll" -> SWIPE
                "smart_scroll", "scroll_to", "scroll_page" -> SMART_SCROLL
                "fling", "flick" -> FLING
                "pinch_in", "pinchin", "zoom_out" -> PINCH_IN
                "pinch_out", "pinchout", "zoom_in" -> PINCH_OUT
                "type_text", "type", "input" -> TYPE_TEXT
                "press_back", "back" -> PRESS_BACK
                "press_home", "home" -> PRESS_HOME
                "capture_moment", "screenshot", "capture" -> CAPTURE_MOMENT
                "wait", "sleep" -> WAIT
                "report_bug", "bug" -> REPORT_BUG
                "done", "finish", "complete" -> DONE
                "click_element", "click_dom", "tap_element" -> CLICK_ELEMENT
                "fill_field", "fill", "type_into_element" -> FILL_FIELD
                "open_link", "open_url", "goto" -> OPEN_LINK
                "switch_app", "open_app", "launch_app" -> SWITCH_APP
                "return_to_previous_app", "return_app", "back_to_previous_app" -> RETURN_TO_PREVIOUS_APP
                "read_page", "read_screen", "inspect_page" -> READ_PAGE
                "extract_links", "get_links", "list_links" -> EXTRACT_LINKS
                "navigate", "browser_navigate" -> NAVIGATE
                "manage_tabs_or_dialog", "manage_tabs", "handle_dialog" -> MANAGE_TABS_DIALOG
                "wait_for_content", "wait_for" -> WAIT_FOR_CONTENT
                "verify_state", "verify" -> VERIFY_STATE
                "record_task_note", "save_note", "note" -> RECORD_TASK_NOTE
                "update_task_plan", "task_plan", "plan" -> UPDATE_TASK_PLAN
                "elevated_action", "system_action", "shizuku_action" -> ELEVATED_ACTION
                else -> WAIT
            }
        }
    }
}

data class AgentDecision(
    val thought: String,
    val action: AgentActionType,
    val x: Float = 500f,
    val y: Float = 500f,
    val x2: Float = 500f,
    val y2: Float = 300f,
    val text: String = "",
    val durationMs: Long = 350L,
    val bugSeverity: String = "medium",
    val bugSummary: String = "",
    val elementIndex: Int = -1,
    val selector: String = "",
    val elementLabel: String = "",
    val targetUrlOrApp: String = "",
    val direction: String = "",
    val submit: Boolean = false,
    val noteKey: String = "",
    val expectedText: String = "",
    val tabIndex: Int = -1,
    val completionSuccess: Boolean = true,
    val steps: List<String> = emptyList(),
    val currentStepIndex: Int = -1,
    val scrollAmountRatio: Float = 0.75f,
    val elevatedOp: String = ""
)

data class UiNodeSummary(
    val label: String,
    val kind: String,
    val x: Int,
    val y: Int,
    val bounds: String,
    val index: Int = 0,
    val resourceId: String = "",
    val selector: String = "",
    val href: String = "",
    val clickable: Boolean = true,
    val editable: Boolean = false,
    val checked: Boolean? = null
)

enum class BugSeverity(val label: String) {
    CRITICAL("CRITICAL"),
    HIGH("HIGH"),
    MEDIUM("MEDIUM"),
    LOW("LOW");

    companion object {
        fun fromRaw(raw: String?): BugSeverity {
            return when (raw?.trim()?.lowercase()) {
                "critical", "blocker" -> CRITICAL
                "high", "major" -> HIGH
                "low", "minor" -> LOW
                else -> MEDIUM
            }
        }
    }
}

data class BugFinding(
    val id: String = UUID.randomUUID().toString(),
    val stepIndex: Int,
    val severity: BugSeverity,
    val summary: String,
    val detail: String,
    val screenshotPath: String = "",
    val stepsToReproduce: List<String> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun toGitHubMarkdown(targetName: String): String = buildString {
        appendLine("### [${severity.label}] $summary")
        appendLine()
        appendLine("- **Target:** $targetName")
        appendLine("- **Step Detected:** $stepIndex")
        appendLine("- **Severity:** `${severity.label}`")
        if (screenshotPath.isNotBlank()) {
            appendLine("- **Screenshot:** `${screenshotPath.substringAfterLast('/')}` (saved on device)")
        }
        appendLine()
        appendLine("#### Description")
        appendLine(detail.ifBlank { summary })
        if (stepsToReproduce.isNotEmpty()) {
            appendLine()
            appendLine("#### Steps to Reproduce")
            stepsToReproduce.forEachIndexed { idx, s -> appendLine("${idx + 1}. $s") }
        }
    }

    fun toJiraMarkup(targetName: String): String = buildString {
        appendLine("h3. [${severity.label}] $summary")
        appendLine("*Target:* $targetName")
        appendLine("*Severity:* ${severity.label}")
        appendLine("*Step Detected:* $stepIndex")
        if (screenshotPath.isNotBlank()) {
            appendLine("*Attachment:* ${screenshotPath.substringAfterLast('/')}")
        }
        appendLine()
        appendLine("h4. Description")
        appendLine(detail.ifBlank { summary })
        if (stepsToReproduce.isNotEmpty()) {
            appendLine()
            appendLine("h4. Steps to Reproduce")
            stepsToReproduce.forEach { s -> appendLine("# $s") }
        }
    }
}

data class AgentStepLog(
    val stepIndex: Int,
    val action: AgentActionType,
    val thought: String,
    val targetInfo: String,
    val status: String,
    val screenshotUsed: Boolean = false,
    val isRecovery: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

data class RecordedAction(
    val action: AgentActionType,
    val x: Float = 500f,
    val y: Float = 500f,
    val x2: Float = 500f,
    val y2: Float = 300f,
    val text: String = "",
    val durationMs: Long = 350L,
    val delayAfterMs: Long = 700L,
    val note: String = ""
)

data class ReplayScript(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val targetId: String,
    val targetName: String,
    val targetType: SpaceItemType,
    val targetAddress: String,
    val componentName: String = "",
    val actions: List<RecordedAction>,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun toExportJson(): String {
        val actionsArr = JSONArray()
        actions.forEach { act ->
            actionsArr.put(
                JSONObject().apply {
                    put("action", act.action.name)
                    put("x", act.x.toDouble())
                    put("y", act.y.toDouble())
                    put("x2", act.x2.toDouble())
                    put("y2", act.y2.toDouble())
                    put("text", act.text)
                    put("durationMs", act.durationMs)
                    put("delayAfterMs", act.delayAfterMs)
                    put("note", act.note)
                }
            )
        }
        return JSONObject().apply {
            put("name", name)
            put("targetName", targetName)
            put("targetType", targetType.name)
            put("targetAddress", targetAddress)
            put("actions", actionsArr)
        }.toString(2)
    }
}

data class VisualBaseline(
    val id: String = UUID.randomUUID().toString(),
    val targetId: String,
    val targetName: String,
    val label: String,
    val imagePath: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class RegressionCheckResult(
    val baselineId: String,
    val targetName: String,
    val baselineLabel: String,
    val diffPercent: Float,
    val exceededThreshold: Boolean,
    val diffImagePath: String = "",
    val checkedAtMs: Long = System.currentTimeMillis()
)

enum class ExecutionMode {
    AI_ONLY,
    BOT_ONLY,
    HYBRID_BOT_AI
}

data class ExecutionBudget(
    val maxSteps: Int = 25,
    val maxDurationSeconds: Long = 900L,
    val maxTokens: Int = 50_000,
    val maxCostUsd: Float = 0.50f
)

data class TargetSessionContext(
    val item: SpaceItem,
    val exactUrl: String = item.target,
    val tabKey: String = item.id,
    val scrollX: Int = 0,
    val scrollY: Int = 0
)

data class EngineSettings(
    val maxScreenshotsPerMinute: Int = 1,
    val screenshotRetentionMinutes: Int = 120,
    val changeDetectionEnabled: Boolean = true,
    val changeThresholdPercent: Float = 2.0f,
    val autoRecoveryEnabled: Boolean = true,
    val maxRecoveryRetries: Int = 2,
    val visualRegressionThresholdPercent: Float = 5.0f,
    val localOfflineOnly: Boolean = false,
    val autoFallbackEnabled: Boolean = true,
    val maxTokenBudgetPerSession: Int = 50_000,
    val maxCostBudgetUsd: Float = 0.50f,
    val githubRepoUrl: String = "",
    val jiraBaseUrl: String = "",
    val mcpBridgeEnabled: Boolean = false,
    val mcpPort: Int = 3847,
    val mcpRemoteAccessEnabled: Boolean = false,
    val defaultMaxSteps: Int = 25,
    val maxSessionDurationSeconds: Long = 900L
)

data class ActiveSessionCheckpoint(
    val targetId: String,
    val targetName: String,
    val targetType: SpaceItemType,
    val targetAddress: String,
    val componentName: String,
    val profileId: String,
    val goal: String,
    val nextStepIndex: Int,
    val maxSteps: Int,
    val recentHistory: List<String>,
    val tokensUsed: Int,
    val costUsd: Float,
    val savedAtMs: Long = System.currentTimeMillis(),
    val appStackIds: List<String> = emptyList(),
    val taskNotes: Map<String, String> = emptyMap(),
    val taskPlan: List<String> = emptyList(),
    val exactUrl: String = targetAddress,
    val tabKey: String = targetId,
    val scrollX: Int = 0,
    val scrollY: Int = 0,
    val elapsedDurationMs: Long = 0L,
    val appStackEntries: List<TargetSessionContext> = emptyList(),
    val variables: Map<String, String> = emptyMap(),
    val lastVerifiedSummary: String = ""
)

data class TrajectoryMemory(
    val id: String = UUID.randomUUID().toString(),
    val targetName: String,
    val goal: String,
    val stepSummary: List<String>,
    val timestampMs: Long = System.currentTimeMillis()
)

data class SpaceTemplate(
    val id: String,
    val title: String,
    val description: String,
    val goalPrompt: String,
    val recommendedSteps: Int = 18,
    val targetId: String = "", // empty = global, otherwise scoped to a specific SpaceItem id
    val isCustom: Boolean = false
) {
    companion object {
        val BUILT_INS = listOf(
            SpaceTemplate(
                id = "tpl_smoke",
                title = "Smoke QA",
                description = "Tap main actions, verify navigation & scroll",
                goalPrompt = "Perform a fast smoke test: verify the screen renders cleanly, tap 2-3 primary items, test back navigation and scrolling, and report broken or unresponsive elements.",
                recommendedSteps = 12
            ),
            SpaceTemplate(
                id = "tpl_layout",
                title = "Layout Audit",
                description = "Spot overlapping text, clipped buttons, contrast bugs",
                goalPrompt = "Audit mobile UI layout carefully: scroll top to bottom, inspect typography, alignment, clipped buttons, or overlapping overlays, and log any visual bugs with severity.",
                recommendedSteps = 14
            ),
            SpaceTemplate(
                id = "tpl_forms",
                title = "Search & Forms",
                description = "Test inputs, empty states, submit & error handling",
                goalPrompt = "Locate search or form inputs, enter sample queries, verify results or validation feedback appear cleanly, and report any dead inputs or crashes.",
                recommendedSteps = 15
            ),
            SpaceTemplate(
                id = "tpl_regression",
                title = "Visual Sweep",
                description = "Verify screen matches baseline & inspect changes",
                goalPrompt = "Capture the initial screen, compare against visual baseline expectations, scroll slowly to inspect major sections, and flag unexpected visual regressions.",
                recommendedSteps = 10
            )
        )
    }
}

enum class SandboxMode(val label: String) {
    WEB_SANDBOX("Web Sandbox"),
    SHIZUKU_VIRTUAL_DISPLAY("Shizuku Display"),
    ACCESSIBILITY_FOREGROUND("Accessibility"),
    REPLAY_ENGINE("Replay"),
    IDLE("Idle")
}

enum class AgentRunState {
    IDLE,
    RUNNING,
    PAUSED,
    COMPLETED,
    INCOMPLETE,
    FAILED,
    STOPPED,
    ERROR
}

data class SessionReport(
    val id: String = UUID.randomUUID().toString(),
    val targetName: String,
    val targetType: SpaceItemType,
    val goal: String,
    val profileName: String,
    val modelId: String,
    val sandboxMode: SandboxMode,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val outcome: String,
    val goalAchieved: Boolean = false,
    val actionSuccessCount: Int = 0,
    val tokensSavedEstimate: Int = 0,
    val tokensUsed: Int = 0,
    val costUsd: Float = 0f,
    val screenshotsCaptured: Int = 0,
    val screenshotsSkipped: Int = 0,
    val regressionDiffPercent: Float? = null,
    val bugs: List<BugFinding>,
    val steps: List<AgentStepLog>,
    val recordedActions: List<RecordedAction> = emptyList()
) {
    fun toMarkdown(): String {
        val sb = StringBuilder()
        sb.appendLine("# AuraSpace AI Session Report")
        sb.appendLine("- **Target**: $targetName (${targetType.name})")
        sb.appendLine("- **Sandbox Mode**: ${sandboxMode.label}")
        sb.appendLine("- **AI Profile**: $profileName (`$modelId`)")
        sb.appendLine("- **Goal**: $goal")
        sb.appendLine("- **Outcome**: $outcome")
        sb.appendLine("- **Screenshots Captured / Skipped**: $screenshotsCaptured / $screenshotsSkipped (~$tokensSavedEstimate tokens saved)")
        if (regressionDiffPercent != null) {
            sb.appendLine("- **Visual Regression Diff**: ${"%.2f".format(regressionDiffPercent)}%")
        }
        sb.appendLine("- **Steps Executed**: ${steps.size}")
        sb.appendLine("- **Bugs Found**: ${bugs.size}")
        sb.appendLine()
        if (bugs.isNotEmpty()) {
            sb.appendLine("## Bugs Found")
            bugs.forEachIndexed { idx, bug ->
                sb.appendLine("${idx + 1}. **[${bug.severity.label}]** (Step ${bug.stepIndex}) ${bug.summary}")
                if (bug.detail.isNotBlank()) sb.appendLine("   - ${bug.detail}")
                if (bug.stepsToReproduce.isNotEmpty()) {
                    sb.appendLine("   - Steps: ${bug.stepsToReproduce.joinToString(" → ")}")
                }
            }
            sb.appendLine()
        }
        sb.appendLine("## Step Timeline")
        steps.forEach { step ->
            val tags = buildList {
                if (step.screenshotUsed) add("SHOT")
                if (step.isRecovery) add("RECOVERY")
            }.joinToString(",")
            val badge = if (tags.isNotEmpty()) " [$tags]" else ""
            sb.appendLine("- **Step ${step.stepIndex}** `${step.action.name}`$badge (${step.targetInfo}) — ${step.status}")
            if (step.thought.isNotBlank()) sb.appendLine("  - _${step.thought}_")
        }
        return sb.toString()
    }

    fun toGitHubIssueMarkdown(): String = buildString {
        appendLine("## QA Summary: $targetName")
        appendLine("- **Outcome:** $outcome")
        appendLine("- **Model:** `$modelId` (${sandboxMode.label})")
        appendLine("- **Goal:** $goal")
        appendLine("- **Bugs Found:** ${bugs.size} | **Steps:** ${steps.size}")
        appendLine()
        if (bugs.isNotEmpty()) {
            bugs.forEach { bug ->
                appendLine(bug.toGitHubMarkdown(targetName))
                appendLine("---")
            }
        } else {
            appendLine(toMarkdown())
        }
    }

    fun toJiraMarkup(): String = buildString {
        appendLine("h2. AuraSpace QA Report: $targetName")
        appendLine("*Outcome:* $outcome")
        appendLine("*Model:* $modelId | *Mode:* ${sandboxMode.label}")
        appendLine("*Goal:* $goal")
        appendLine()
        if (bugs.isNotEmpty()) {
            bugs.forEach { bug ->
                appendLine(bug.toJiraMarkup(targetName))
                appendLine("----")
            }
        } else {
            appendLine("h3. Steps")
            steps.forEach { step ->
                appendLine("# ${step.action.name} (${step.targetInfo}) - ${step.status}: ${step.thought}")
            }
        }
    }
}

data class InstalledAppInfo(
    val label: String,
    val packageName: String,
    val launchComponent: String,
    val isSystemApp: Boolean
)
