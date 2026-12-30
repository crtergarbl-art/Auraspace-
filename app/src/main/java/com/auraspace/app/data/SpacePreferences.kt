package com.auraspace.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.auraspace.app.model.AgentActionType
import com.auraspace.app.model.AgentStepLog
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.AiProvider
import com.auraspace.app.model.BugFinding
import com.auraspace.app.model.BugSeverity
import com.auraspace.app.model.EngineSettings
import com.auraspace.app.model.RecordedAction
import com.auraspace.app.model.ReplayScript
import com.auraspace.app.model.SandboxMode
import com.auraspace.app.model.SessionReport
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import com.auraspace.app.model.SpaceTemplate
import com.auraspace.app.model.VisualBaseline
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SpacePreferences(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadEngineSettings(): EngineSettings {
        val raw = prefs.getString(KEY_ENGINE_SETTINGS, null) ?: return EngineSettings()
        return runCatching {
            val obj = JSONObject(raw)
            EngineSettings(
                maxScreenshotsPerMinute = obj.optInt("maxScreenshotsPerMinute", 1).coerceIn(1, 60),
                screenshotRetentionMinutes = obj.optInt("screenshotRetentionMinutes", 120).coerceIn(5, 10_080),
                changeDetectionEnabled = obj.optBoolean("changeDetectionEnabled", true),
                changeThresholdPercent = obj.optDouble("changeThresholdPercent", 2.0).toFloat().coerceIn(0.2f, 40f),
                autoRecoveryEnabled = obj.optBoolean("autoRecoveryEnabled", true),
                maxRecoveryRetries = obj.optInt("maxRecoveryRetries", 2).coerceIn(1, 5),
                visualRegressionThresholdPercent = obj.optDouble("visualRegressionThresholdPercent", 5.0).toFloat().coerceIn(0.5f, 50f),
                localOfflineOnly = obj.optBoolean("localOfflineOnly", false),
                autoFallbackEnabled = obj.optBoolean("autoFallbackEnabled", true),
                maxTokenBudgetPerSession = obj.optInt("maxTokenBudgetPerSession", 50_000).coerceIn(2_000, 500_000),
                maxCostBudgetUsd = obj.optDouble("maxCostBudgetUsd", 0.50).toFloat().coerceIn(0.05f, 25f),
                githubRepoUrl = obj.optString("githubRepoUrl", ""),
                jiraBaseUrl = obj.optString("jiraBaseUrl", ""),
                mcpBridgeEnabled = obj.optBoolean("mcpBridgeEnabled", false),
                mcpPort = obj.optInt("mcpPort", 3847).coerceIn(1024, 65535),
                mcpRemoteAccessEnabled = obj.optBoolean("mcpRemoteAccessEnabled", false),
                defaultMaxSteps = obj.optInt("defaultMaxSteps", 25).coerceIn(1, 1000),
                maxSessionDurationSeconds = obj.optLong("maxSessionDurationSeconds", 900L).coerceIn(15L, 7200L)
            )
        }.getOrDefault(EngineSettings())
    }

    fun saveEngineSettings(settings: EngineSettings) {
        val obj = JSONObject().apply {
            put("maxScreenshotsPerMinute", settings.maxScreenshotsPerMinute)
            put("screenshotRetentionMinutes", settings.screenshotRetentionMinutes)
            put("changeDetectionEnabled", settings.changeDetectionEnabled)
            put("changeThresholdPercent", settings.changeThresholdPercent.toDouble())
            put("autoRecoveryEnabled", settings.autoRecoveryEnabled)
            put("maxRecoveryRetries", settings.maxRecoveryRetries)
            put("visualRegressionThresholdPercent", settings.visualRegressionThresholdPercent.toDouble())
            put("localOfflineOnly", settings.localOfflineOnly)
            put("autoFallbackEnabled", settings.autoFallbackEnabled)
            put("maxTokenBudgetPerSession", settings.maxTokenBudgetPerSession)
            put("maxCostBudgetUsd", settings.maxCostBudgetUsd.toDouble())
            put("githubRepoUrl", settings.githubRepoUrl)
            put("jiraBaseUrl", settings.jiraBaseUrl)
            put("mcpBridgeEnabled", settings.mcpBridgeEnabled)
            put("mcpPort", settings.mcpPort)
            put("mcpRemoteAccessEnabled", settings.mcpRemoteAccessEnabled)
            put("defaultMaxSteps", settings.defaultMaxSteps)
            put("maxSessionDurationSeconds", settings.maxSessionDurationSeconds)
        }
        prefs.edit().putString(KEY_ENGINE_SETTINGS, obj.toString()).apply()
    }

    fun saveCheckpoint(cp: com.auraspace.app.model.ActiveSessionCheckpoint?) {
        if (cp == null) {
            prefs.edit().remove(KEY_CHECKPOINT).apply()
            return
        }
        val histArr = JSONArray().apply { cp.recentHistory.takeLast(12).forEach { put(it) } }
        val stackArr = JSONArray().apply { cp.appStackIds.forEach { put(it) } }
        val planArr = JSONArray().apply { cp.taskPlan.take(16).forEach { put(it) } }
        val notesObj = JSONObject().apply { cp.taskNotes.forEach { (k, v) -> put(k, v) } }
        val varsObj = JSONObject().apply { cp.variables.forEach { (k, v) -> put(k, v) } }
        val stackEntriesArr = JSONArray().apply {
            cp.appStackEntries.forEach { entry ->
                put(
                    JSONObject().apply {
                        put("itemId", entry.item.id)
                        put("itemName", entry.item.name)
                        put("itemType", entry.item.type.name)
                        put("itemTarget", entry.item.target)
                        put("componentName", entry.item.componentName)
                        put("exactUrl", entry.exactUrl)
                        put("tabKey", entry.tabKey)
                        put("scrollX", entry.scrollX)
                        put("scrollY", entry.scrollY)
                    }
                )
            }
        }
        val obj = JSONObject().apply {
            put("targetId", cp.targetId)
            put("targetName", cp.targetName)
            put("targetType", cp.targetType.name)
            put("targetAddress", cp.targetAddress)
            put("componentName", cp.componentName)
            put("profileId", cp.profileId)
            put("goal", cp.goal)
            put("nextStepIndex", cp.nextStepIndex)
            put("maxSteps", cp.maxSteps)
            put("recentHistory", histArr)
            put("tokensUsed", cp.tokensUsed)
            put("costUsd", cp.costUsd.toDouble())
            put("savedAtMs", cp.savedAtMs)
            put("appStackIds", stackArr)
            put("taskNotes", notesObj)
            put("taskPlan", planArr)
            put("exactUrl", cp.exactUrl)
            put("tabKey", cp.tabKey)
            put("scrollX", cp.scrollX)
            put("scrollY", cp.scrollY)
            put("elapsedDurationMs", cp.elapsedDurationMs)
            put("appStackEntries", stackEntriesArr)
            put("variables", varsObj)
            put("lastVerifiedSummary", cp.lastVerifiedSummary)
        }
        prefs.edit().putString(KEY_CHECKPOINT, obj.toString()).apply()
    }

    fun loadCheckpoint(): com.auraspace.app.model.ActiveSessionCheckpoint? {
        val raw = prefs.getString(KEY_CHECKPOINT, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val histArr = obj.optJSONArray("recentHistory") ?: JSONArray()
            val stackArr = obj.optJSONArray("appStackIds") ?: JSONArray()
            val stackEntriesArr = obj.optJSONArray("appStackEntries") ?: JSONArray()
            val planArr = obj.optJSONArray("taskPlan") ?: JSONArray()
            val notesObj = obj.optJSONObject("taskNotes")
            val notesMap = buildMap<String, String> {
                notesObj?.keys()?.forEach { k -> put(k, notesObj.optString(k)) }
            }
            val varsObj = obj.optJSONObject("variables")
            val varsMap = buildMap<String, String> {
                varsObj?.keys()?.forEach { k -> put(k, varsObj.optString(k)) }
            }
            val stackEntries = List(stackEntriesArr.length()) { idx ->
                val eo = stackEntriesArr.getJSONObject(idx)
                val item = SpaceItem(
                    id = eo.optString("itemId"),
                    name = eo.optString("itemName"),
                    type = runCatching { SpaceItemType.valueOf(eo.optString("itemType")) }
                        .getOrDefault(SpaceItemType.WEB_APP),
                    target = eo.optString("itemTarget"),
                    componentName = eo.optString("componentName")
                )
                com.auraspace.app.model.TargetSessionContext(
                    item = item,
                    exactUrl = eo.optString("exactUrl", item.target),
                    tabKey = eo.optString("tabKey", item.id),
                    scrollX = eo.optInt("scrollX", 0),
                    scrollY = eo.optInt("scrollY", 0)
                )
            }
            val targetId = obj.optString("targetId")
            val targetAddress = obj.optString("targetAddress")
            com.auraspace.app.model.ActiveSessionCheckpoint(
                targetId = targetId,
                targetName = obj.optString("targetName"),
                targetType = runCatching { SpaceItemType.valueOf(obj.optString("targetType")) }
                    .getOrDefault(SpaceItemType.WEB_APP),
                targetAddress = targetAddress,
                componentName = obj.optString("componentName"),
                profileId = obj.optString("profileId"),
                goal = obj.optString("goal"),
                nextStepIndex = obj.optInt("nextStepIndex", 1),
                maxSteps = obj.optInt("maxSteps", 25),
                recentHistory = List(histArr.length()) { histArr.optString(it) },
                tokensUsed = obj.optInt("tokensUsed", 0),
                costUsd = obj.optDouble("costUsd", 0.0).toFloat(),
                savedAtMs = obj.optLong("savedAtMs", 0L),
                appStackIds = List(stackArr.length()) { stackArr.optString(it) },
                taskNotes = notesMap,
                taskPlan = List(planArr.length()) { planArr.optString(it) },
                exactUrl = obj.optString("exactUrl", targetAddress),
                tabKey = obj.optString("tabKey", targetId),
                scrollX = obj.optInt("scrollX", 0),
                scrollY = obj.optInt("scrollY", 0),
                elapsedDurationMs = obj.optLong("elapsedDurationMs", 0L),
                appStackEntries = stackEntries,
                variables = varsMap,
                lastVerifiedSummary = obj.optString("lastVerifiedSummary", "")
            )
        }.getOrNull()
    }

    fun loadTrajectories(targetName: String? = null): List<com.auraspace.app.model.TrajectoryMemory> {
        val raw = prefs.getString(KEY_TRAJECTORIES, null) ?: return emptyList()
        val list = runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val stepsArr = obj.optJSONArray("stepSummary") ?: JSONArray()
                com.auraspace.app.model.TrajectoryMemory(
                    id = obj.optString("id"),
                    targetName = obj.optString("targetName"),
                    goal = obj.optString("goal"),
                    stepSummary = List(stepsArr.length()) { stepsArr.optString(it) },
                    timestampMs = obj.optLong("timestampMs", 0L)
                )
            }
        }.getOrDefault(emptyList())
        return if (targetName.isNullOrBlank()) list else list.filter { it.targetName.equals(targetName, ignoreCase = true) }
    }

    fun saveTrajectory(memory: com.auraspace.app.model.TrajectoryMemory) {
        val updated = (listOf(memory) + loadTrajectories()).take(20)
        val arr = JSONArray()
        updated.forEach { m ->
            val stepsArr = JSONArray().apply { m.stepSummary.take(6).forEach { put(it) } }
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("targetName", m.targetName)
                    put("goal", m.goal)
                    put("stepSummary", stepsArr)
                    put("timestampMs", m.timestampMs)
                }
            )
        }
        prefs.edit().putString(KEY_TRAJECTORIES, arr.toString()).apply()
    }

    fun loadSpaceItems(): List<SpaceItem> {
        val raw = prefs.getString(KEY_SPACE_ITEMS, null) ?: return defaultSpaceItems()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                SpaceItem(
                    id = obj.optString("id"),
                    name = obj.optString("name"),
                    type = runCatching { SpaceItemType.valueOf(obj.optString("type")) }
                        .getOrDefault(SpaceItemType.WEB_APP),
                    target = obj.optString("target"),
                    componentName = obj.optString("componentName"),
                    addedAtMs = obj.optLong("addedAtMs", System.currentTimeMillis())
                )
            }
        }.getOrDefault(defaultSpaceItems())
    }

    fun saveSpaceItems(items: List<SpaceItem>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("type", item.type.name)
                    put("target", item.target)
                    put("componentName", item.componentName)
                    put("addedAtMs", item.addedAtMs)
                }
            )
        }
        prefs.edit().putString(KEY_SPACE_ITEMS, arr.toString()).apply()
    }

    fun loadCustomTemplates(): List<SpaceTemplate> {
        val raw = prefs.getString(KEY_CUSTOM_TEMPLATES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                SpaceTemplate(
                    id = obj.optString("id"),
                    title = obj.optString("title"),
                    description = obj.optString("description"),
                    goalPrompt = obj.optString("goalPrompt"),
                    recommendedSteps = obj.optInt("recommendedSteps", 18),
                    targetId = obj.optString("targetId", ""),
                    isCustom = true
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveCustomTemplates(templates: List<SpaceTemplate>) {
        val arr = JSONArray()
        templates.take(MAX_CUSTOM_TEMPLATES).forEach { tpl ->
            arr.put(
                JSONObject().apply {
                    put("id", tpl.id)
                    put("title", tpl.title)
                    put("description", tpl.description)
                    put("goalPrompt", tpl.goalPrompt)
                    put("recommendedSteps", tpl.recommendedSteps)
                    put("targetId", tpl.targetId)
                }
            )
        }
        prefs.edit().putString(KEY_CUSTOM_TEMPLATES, arr.toString()).apply()
    }

    fun loadProfiles(): List<AiProfile> {
        val raw = prefs.getString(KEY_AI_PROFILES, null) ?: return defaultProfiles()
        val loaded = runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val provider = runCatching { AiProvider.valueOf(obj.optString("provider")) }
                    .getOrDefault(AiProvider.GEMINI_BUILTIN)
                val encryptedKey = obj.optString("apiKeyEnc", "")
                val plainKey = if (encryptedKey.isNotEmpty()) decryptSecret(encryptedKey) else ""
                val encryptedAccountId = obj.optString("accountIdEnc", "")
                val plainAccountId = if (encryptedAccountId.isNotEmpty()) decryptSecret(encryptedAccountId) else ""
                val rawModel = obj.optString("modelId", provider.defaultModel)
                val upgradedModel = when {
                    rawModel.contains("gemini-2.5-flash", ignoreCase = true) && provider == AiProvider.OPENROUTER ->
                        "openrouter/free"
                    rawModel.contains("gemini-2.5-flash", ignoreCase = true) ||
                        rawModel.contains("gemini-2.0-", ignoreCase = true) ||
                        rawModel.contains("gemini-1.5-", ignoreCase = true) ->
                        if (provider == AiProvider.GEMINI) "gemini-3.8-flash" else "gemini-4-hydrogen"
                    else -> rawModel
                }
                AiProfile(
                    id = obj.optString("id"),
                    name = obj.optString("name"),
                    provider = provider,
                    baseUrl = obj.optString("baseUrl", provider.defaultBaseUrl),
                    modelId = upgradedModel,
                    apiKey = plainKey,
                    accountId = plainAccountId,
                    persona = obj.optString("persona", AiProfile.DEFAULT_QA_PERSONA),
                    visionEnabled = obj.optBoolean("visionEnabled", true),
                    fallbackEnabled = obj.optBoolean("fallbackEnabled", true)
                )
            }.ifEmpty { defaultProfiles() }
        }.getOrDefault(defaultProfiles())

        // Always ensure built-in Gemini plug-in is present for seamless direct usage.
        val hasBuiltinGemini = loaded.any { it.provider == AiProvider.GEMINI_BUILTIN }
        return if (hasBuiltinGemini) {
            loaded
        } else {
            val updated = listOf(builtinGeminiProfile()) + loaded
            saveProfiles(updated)
            updated
        }
    }

    fun saveProfiles(profiles: List<AiProfile>) {
        val arr = JSONArray()
        profiles.forEach { profile ->
            arr.put(
                JSONObject().apply {
                    put("id", profile.id)
                    put("name", profile.name)
                    put("provider", profile.provider.name)
                    put("baseUrl", profile.baseUrl)
                    put("modelId", profile.modelId)
                    put("apiKeyEnc", if (profile.apiKey.isNotEmpty()) encryptSecret(profile.apiKey) else "")
                    put("accountIdEnc", if (profile.accountId.isNotEmpty()) encryptSecret(profile.accountId) else "")
                    put("persona", profile.persona)
                    put("visionEnabled", profile.visionEnabled)
                    put("fallbackEnabled", profile.fallbackEnabled)
                }
            )
        }
        prefs.edit().putString(KEY_AI_PROFILES, arr.toString()).apply()
    }

    fun saveOrUpdateProfile(profile: AiProfile) {
        val current = loadProfiles().toMutableList()
        val idx = current.indexOfFirst { it.id == profile.id }
        if (idx >= 0) {
            current[idx] = profile
        } else {
            current.add(profile)
        }
        saveProfiles(current)
    }

    fun loadWorkflows(): List<com.auraspace.app.model.BotWorkflow> {
        val raw = prefs.getString(KEY_WORKFLOWS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                com.auraspace.app.model.BotWorkflow.fromJson(arr.getJSONObject(i))
            }
        }.getOrDefault(emptyList())
    }

    fun saveWorkflows(workflows: List<com.auraspace.app.model.BotWorkflow>) {
        val arr = JSONArray()
        workflows.take(50).forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_WORKFLOWS, arr.toString()).apply()
    }

    fun loadTaskQueue(): List<com.auraspace.app.model.QueuedTask> {
        val raw = prefs.getString(KEY_TASK_QUEUE, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                com.auraspace.app.model.QueuedTask.fromJson(arr.getJSONObject(i))
            }
        }.getOrDefault(emptyList())
    }

    fun saveTaskQueue(tasks: List<com.auraspace.app.model.QueuedTask>) {
        val arr = JSONArray()
        tasks.take(100).forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_TASK_QUEUE, arr.toString()).apply()
    }

    fun getSelectedProfileId(): String? = prefs.getString(KEY_SELECTED_PROFILE, null)

    fun setSelectedProfileId(id: String) {
        prefs.edit().putString(KEY_SELECTED_PROFILE, id).apply()
    }

    fun loadScripts(): List<ReplayScript> {
        val raw = prefs.getString(KEY_SCRIPTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val actionsArr = obj.optJSONArray("actions") ?: JSONArray()
                val actions = List(actionsArr.length()) { a ->
                    val ao = actionsArr.getJSONObject(a)
                    RecordedAction(
                        action = AgentActionType.fromRaw(ao.optString("action")),
                        x = ao.optDouble("x", 500.0).toFloat(),
                        y = ao.optDouble("y", 500.0).toFloat(),
                        x2 = ao.optDouble("x2", 500.0).toFloat(),
                        y2 = ao.optDouble("y2", 300.0).toFloat(),
                        text = ao.optString("text", ""),
                        durationMs = ao.optLong("durationMs", 350L),
                        delayAfterMs = ao.optLong("delayAfterMs", 700L),
                        note = ao.optString("note", "")
                    )
                }
                ReplayScript(
                    id = obj.optString("id"),
                    name = obj.optString("name"),
                    targetId = obj.optString("targetId"),
                    targetName = obj.optString("targetName"),
                    targetType = runCatching { SpaceItemType.valueOf(obj.optString("targetType")) }
                        .getOrDefault(SpaceItemType.WEB_APP),
                    targetAddress = obj.optString("targetAddress"),
                    componentName = obj.optString("componentName"),
                    actions = actions,
                    createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveScripts(scripts: List<ReplayScript>) {
        val arr = JSONArray()
        scripts.take(MAX_SCRIPTS).forEach { script ->
            val actionsArr = JSONArray()
            script.actions.forEach { act ->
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
            arr.put(
                JSONObject().apply {
                    put("id", script.id)
                    put("name", script.name)
                    put("targetId", script.targetId)
                    put("targetName", script.targetName)
                    put("targetType", script.targetType.name)
                    put("targetAddress", script.targetAddress)
                    put("componentName", script.componentName)
                    put("actions", actionsArr)
                    put("createdAtMs", script.createdAtMs)
                }
            )
        }
        prefs.edit().putString(KEY_SCRIPTS, arr.toString()).apply()
    }

    fun loadBaselines(): List<VisualBaseline> {
        val raw = prefs.getString(KEY_BASELINES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                VisualBaseline(
                    id = obj.optString("id"),
                    targetId = obj.optString("targetId"),
                    targetName = obj.optString("targetName"),
                    label = obj.optString("label"),
                    imagePath = obj.optString("imagePath"),
                    createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveBaselines(baselines: List<VisualBaseline>) {
        val arr = JSONArray()
        baselines.take(MAX_BASELINES).forEach { base ->
            arr.put(
                JSONObject().apply {
                    put("id", base.id)
                    put("targetId", base.targetId)
                    put("targetName", base.targetName)
                    put("label", base.label)
                    put("imagePath", base.imagePath)
                    put("createdAtMs", base.createdAtMs)
                }
            )
        }
        prefs.edit().putString(KEY_BASELINES, arr.toString()).apply()
    }

    fun loadReports(): List<SessionReport> {
        val raw = prefs.getString(KEY_REPORTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val bugsArr = obj.optJSONArray("bugs") ?: JSONArray()
                val bugs = List(bugsArr.length()) { b ->
                    val bo = bugsArr.getJSONObject(b)
                    val reproArr = bo.optJSONArray("stepsToReproduce") ?: JSONArray()
                    BugFinding(
                        id = bo.optString("id"),
                        stepIndex = bo.optInt("stepIndex"),
                        severity = BugSeverity.fromRaw(bo.optString("severity")),
                        summary = bo.optString("summary"),
                        detail = bo.optString("detail"),
                        screenshotPath = bo.optString("screenshotPath", ""),
                        stepsToReproduce = List(reproArr.length()) { r -> reproArr.optString(r) },
                        timestampMs = bo.optLong("timestampMs")
                    )
                }
                val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
                val steps = List(stepsArr.length()) { s ->
                    val so = stepsArr.getJSONObject(s)
                    AgentStepLog(
                        stepIndex = so.optInt("stepIndex"),
                        action = AgentActionType.fromRaw(so.optString("action")),
                        thought = so.optString("thought"),
                        targetInfo = so.optString("targetInfo"),
                        status = so.optString("status"),
                        screenshotUsed = so.optBoolean("screenshotUsed", false),
                        isRecovery = so.optBoolean("isRecovery", false),
                        timestampMs = so.optLong("timestampMs")
                    )
                }
                val recArr = obj.optJSONArray("recordedActions") ?: JSONArray()
                val recorded = List(recArr.length()) { r ->
                    val ro = recArr.getJSONObject(r)
                    RecordedAction(
                        action = AgentActionType.fromRaw(ro.optString("action")),
                        x = ro.optDouble("x", 500.0).toFloat(),
                        y = ro.optDouble("y", 500.0).toFloat(),
                        x2 = ro.optDouble("x2", 500.0).toFloat(),
                        y2 = ro.optDouble("y2", 300.0).toFloat(),
                        text = ro.optString("text", ""),
                        durationMs = ro.optLong("durationMs", 350L),
                        delayAfterMs = ro.optLong("delayAfterMs", 700L),
                        note = ro.optString("note", "")
                    )
                }
                SessionReport(
                    id = obj.optString("id"),
                    targetName = obj.optString("targetName"),
                    targetType = runCatching { SpaceItemType.valueOf(obj.optString("targetType")) }
                        .getOrDefault(SpaceItemType.WEB_APP),
                    goal = obj.optString("goal"),
                    profileName = obj.optString("profileName"),
                    modelId = obj.optString("modelId"),
                    sandboxMode = runCatching { SandboxMode.valueOf(obj.optString("sandboxMode")) }
                        .getOrDefault(SandboxMode.WEB_SANDBOX),
                    startedAtMs = obj.optLong("startedAtMs"),
                    endedAtMs = obj.optLong("endedAtMs"),
                    outcome = obj.optString("outcome"),
                    tokensSavedEstimate = obj.optInt("tokensSavedEstimate", 0),
                    screenshotsCaptured = obj.optInt("screenshotsCaptured", 0),
                    screenshotsSkipped = obj.optInt("screenshotsSkipped", 0),
                    regressionDiffPercent = if (obj.has("regressionDiffPercent") && !obj.isNull("regressionDiffPercent")) {
                        obj.optDouble("regressionDiffPercent").toFloat()
                    } else null,
                    bugs = bugs,
                    steps = steps,
                    recordedActions = recorded
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveReports(reports: List<SessionReport>) {
        val capped = reports.take(MAX_REPORTS)
        val arr = JSONArray()
        capped.forEach { report ->
            val bugsArr = JSONArray()
            report.bugs.forEach { bug ->
                val reproArr = JSONArray()
                bug.stepsToReproduce.forEach { reproArr.put(it) }
                bugsArr.put(
                    JSONObject().apply {
                        put("id", bug.id)
                        put("stepIndex", bug.stepIndex)
                        put("severity", bug.severity.name)
                        put("summary", bug.summary)
                        put("detail", bug.detail)
                        put("screenshotPath", bug.screenshotPath)
                        put("stepsToReproduce", reproArr)
                        put("timestampMs", bug.timestampMs)
                    }
                )
            }
            val stepsArr = JSONArray()
            report.steps.forEach { step ->
                stepsArr.put(
                    JSONObject().apply {
                        put("stepIndex", step.stepIndex)
                        put("action", step.action.name)
                        put("thought", step.thought)
                        put("targetInfo", step.targetInfo)
                        put("status", step.status)
                        put("screenshotUsed", step.screenshotUsed)
                        put("isRecovery", step.isRecovery)
                        put("timestampMs", step.timestampMs)
                    }
                )
            }
            val recArr = JSONArray()
            report.recordedActions.forEach { act ->
                recArr.put(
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
            arr.put(
                JSONObject().apply {
                    put("id", report.id)
                    put("targetName", report.targetName)
                    put("targetType", report.targetType.name)
                    put("goal", report.goal)
                    put("profileName", report.profileName)
                    put("modelId", report.modelId)
                    put("sandboxMode", report.sandboxMode.name)
                    put("startedAtMs", report.startedAtMs)
                    put("endedAtMs", report.endedAtMs)
                    put("outcome", report.outcome)
                    put("tokensSavedEstimate", report.tokensSavedEstimate)
                    put("screenshotsCaptured", report.screenshotsCaptured)
                    put("screenshotsSkipped", report.screenshotsSkipped)
                    if (report.regressionDiffPercent != null) {
                        put("regressionDiffPercent", report.regressionDiffPercent.toDouble())
                    }
                    put("bugs", bugsArr)
                    put("steps", stepsArr)
                    put("recordedActions", recArr)
                }
            )
        }
        prefs.edit().putString(KEY_REPORTS, arr.toString()).apply()
    }

    private fun defaultSpaceItems(): List<SpaceItem> = listOf(
        SpaceItem(
            id = "preset_hackernews",
            name = "Hacker News",
            type = SpaceItemType.WEB_APP,
            target = "https://news.ycombinator.com"
        ),
        SpaceItem(
            id = "preset_wikipedia",
            name = "Wikipedia",
            type = SpaceItemType.WEB_APP,
            target = "https://en.m.wikipedia.org"
        )
    )

    fun builtinGeminiProfile(): AiProfile = AiProfile(
        id = "preset_gemini_builtin",
        name = "Gemini 4 Hydrogen (Built-in Free)",
        provider = AiProvider.GEMINI_BUILTIN,
        modelId = "gemini-4-hydrogen",
        visionEnabled = true
    )

    fun defaultFreeProfiles(): List<AiProfile> = listOf(
        builtinGeminiProfile(),
        AiProfile(
            id = "preset_gemini_38_builtin",
            name = "Gemini 3.8 Flash (Built-in Free)",
            provider = AiProvider.GEMINI_BUILTIN,
            modelId = "gemini-3.8-flash",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_gemini_lite_builtin",
            name = "Gemini 3.5 Flash-Lite (Fast Free)",
            provider = AiProvider.GEMINI_BUILTIN,
            modelId = "gemini-3.5-flash-lite",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_openrouter_free_router",
            name = "OpenRouter Auto Free Router",
            provider = AiProvider.OPENROUTER_FREE,
            modelId = "openrouter/free",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_groq_free",
            name = "Groq Llama 4 Scout (Free Tier)",
            provider = AiProvider.GROQ_DEEPSEEK,
            modelId = "meta-llama/llama-4-scout-17b-16e-instruct",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_cloudflare_free",
            name = "Cloudflare Workers AI (Free)",
            provider = AiProvider.CLOUDFLARE_WORKERS_AI,
            modelId = "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
            visionEnabled = false
        ),
        AiProfile(
            id = "preset_gemini_studio_key",
            name = "Google AI Studio (Gemini Key)",
            provider = AiProvider.GEMINI,
            modelId = "gemini-3.8-flash",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_ollama",
            name = "Local Ollama (No Key)",
            provider = AiProvider.OLLAMA_CUSTOM,
            baseUrl = "http://localhost:11434/v1/chat/completions",
            modelId = "qwen2.5vl:7b",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_or_gemma_free",
            name = "OpenRouter Gemma 3 27B (Free)",
            provider = AiProvider.OPENROUTER_FREE,
            modelId = "google/gemma-3-27b-it:free",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_or_qwen_vl_free",
            name = "OpenRouter Qwen 2.5 VL (Free)",
            provider = AiProvider.OPENROUTER_FREE,
            modelId = "qwen/qwen2.5-vl-72b-instruct:free",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_github_free",
            name = "GitHub Models GPT-4o Mini (Free)",
            provider = AiProvider.GITHUB_MODELS,
            modelId = "gpt-4o-mini",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_hf_free",
            name = "Hugging Face Qwen VL (Free)",
            provider = AiProvider.HUGGINGFACE_FREE,
            modelId = "Qwen/Qwen2.5-VL-7B-Instruct",
            visionEnabled = true
        ),
        AiProfile(
            id = "preset_cerebras_free",
            name = "Cerebras Llama 3.3 70B (Free)",
            provider = AiProvider.CEREBRAS_FREE,
            modelId = "llama-3.3-70b",
            visionEnabled = false
        ),
        AiProfile(
            id = "preset_offline",
            name = "On-Device Offline (Private)",
            provider = AiProvider.OFFLINE_HEURISTIC,
            visionEnabled = false
        )
    )

    private fun defaultProfiles(): List<AiProfile> = defaultFreeProfiles() + listOf(
        AiProfile(
            id = "preset_openai",
            name = "OpenAI GPT-4o Mini (Own Key)",
            provider = AiProvider.OPENAI
        ),
        AiProfile(
            id = "preset_claude",
            name = "Claude Sonnet (Own Key)",
            provider = AiProvider.ANTHROPIC
        )
    )

    private fun getOrCreateSecretKey(): SecretKey? = runCatching {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEYSTORE_ALIAS, null)
        if (existing is SecretKey) return existing
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        keyGenerator.generateKey()
    }.getOrNull()

    private fun encryptSecret(plain: String): String = runCatching {
        val key = getOrCreateSecretKey() ?: return ""
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + encrypted.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(encrypted, 0, combined, 1 + iv.size, encrypted.size)
        Base64.encodeToString(combined, Base64.NO_WRAP)
    }.getOrDefault("")

    private fun decryptSecret(encoded: String): String = runCatching {
        val key = getOrCreateSecretKey() ?: return ""
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        if (combined.size < 2) return ""
        val ivLen = combined[0].toInt() and 0xFF
        if (1 + ivLen >= combined.size) return ""
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }.getOrDefault("")

    fun getOrCreateMcpToken(): String {
        val existingEnc = prefs.getString(KEY_MCP_TOKEN_ENC, null)
        if (!existingEnc.isNullOrBlank()) {
            val decrypted = decryptSecret(existingEnc)
            if (decrypted.isNotBlank()) return decrypted
        }
        val bytes = ByteArray(24)
        java.security.SecureRandom().nextBytes(bytes)
        val token = "aura_mcp_" + Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val enc = encryptSecret(token)
        if (enc.isNotBlank()) {
            prefs.edit().putString(KEY_MCP_TOKEN_ENC, enc).apply()
        }
        return token
    }

    companion object {
        private const val PREFS_NAME = "auraspace_prefs"
        private const val KEY_ENGINE_SETTINGS = "engine_settings"
        private const val KEY_SPACE_ITEMS = "space_items"
        private const val KEY_AI_PROFILES = "ai_profiles"
        private const val KEY_SELECTED_PROFILE = "selected_profile_id"
        private const val KEY_REPORTS = "session_reports"
        private const val KEY_SCRIPTS = "replay_scripts"
        private const val KEY_BASELINES = "visual_baselines"
        private const val KEY_CHECKPOINT = "active_checkpoint"
        private const val KEY_TRAJECTORIES = "trajectory_memories"
        private const val KEY_CUSTOM_TEMPLATES = "custom_templates"
        private const val KEY_MCP_TOKEN_ENC = "mcp_token_enc"
        private const val KEY_WORKFLOWS = "bot_workflows"
        private const val KEY_TASK_QUEUE = "persistent_task_queue"
        private const val MAX_REPORTS = 40
        private const val MAX_SCRIPTS = 40
        private const val MAX_BASELINES = 25
        private const val MAX_CUSTOM_TEMPLATES = 50
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "auraspace_api_key_cipher"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
