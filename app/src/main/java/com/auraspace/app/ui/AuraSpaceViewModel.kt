package com.auraspace.app.ui

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.auraspace.app.AuraApplication
import com.auraspace.app.ai.ConnectionTestResult
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.AiProvider
import com.auraspace.app.model.EngineSettings
import com.auraspace.app.model.InstalledAppInfo
import com.auraspace.app.model.ReplayScript
import com.auraspace.app.model.SessionReport
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import com.auraspace.app.model.SpaceTemplate
import com.auraspace.app.sandbox.AuraAccessibilityService
import com.auraspace.app.sandbox.WebSandboxManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AuraSpaceViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as AuraApplication
    private val prefs = app.preferences
    val webSandbox = app.webSandbox
    val shizukuSandbox = app.shizukuSandbox
    val orchestrator = app.orchestrator

    val agentSnapshot = orchestrator.snapshot
    val sessions = orchestrator.sessions
    val selectedSessionId = orchestrator.selectedSessionId
    val reports = orchestrator.reports
    val scripts = orchestrator.scripts
    val baselines = orchestrator.baselines
    val lastRegressionResult = orchestrator.lastRegressionResult
    val settings = orchestrator.settings
    val savedCheckpoint = orchestrator.savedCheckpoint
    val vaultStats = app.screenshotVault.stats
    val shizukuStatus = shizukuSandbox.status
    val accessibilityConnected = AuraAccessibilityService.isConnected

    private val _spaceItems = MutableStateFlow(prefs.loadSpaceItems())
    val spaceItems: StateFlow<List<SpaceItem>> = _spaceItems.asStateFlow()

    private val _selectedTargetId = MutableStateFlow(_spaceItems.value.firstOrNull()?.id)
    val selectedTargetId: StateFlow<String?> = _selectedTargetId.asStateFlow()

    private val _profiles = MutableStateFlow(prefs.loadProfiles())
    val profiles: StateFlow<List<AiProfile>> = _profiles.asStateFlow()

    private val _selectedProfileId = MutableStateFlow(
        resolveStartupGeminiProfileId(_profiles.value, prefs.getSelectedProfileId())
    )
    val selectedProfileId: StateFlow<String?> = _selectedProfileId.asStateFlow()

    private val _goalPrompt = MutableStateFlow(
        "Explore the main screen, open an interesting item, check navigation and layout for any glitches, and report bugs."
    )
    val goalPrompt: StateFlow<String> = _goalPrompt.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

    private val _isLoadingApps = MutableStateFlow(false)
    val isLoadingApps: StateFlow<Boolean> = _isLoadingApps.asStateFlow()

    private val _uiMessage = MutableStateFlow<String?>(null)
    val uiMessage: StateFlow<String?> = _uiMessage.asStateFlow()

    private val _connectionTests = MutableStateFlow<Map<String, ConnectionTestResult>>(emptyMap())
    val connectionTests: StateFlow<Map<String, ConnectionTestResult>> = _connectionTests.asStateFlow()

    private val _testingProfileIds = MutableStateFlow<Set<String>>(emptySet())
    val testingProfileIds: StateFlow<Set<String>> = _testingProfileIds.asStateFlow()

    private val _customTemplates = MutableStateFlow(prefs.loadCustomTemplates())
    val customTemplates: StateFlow<List<SpaceTemplate>> = _customTemplates.asStateFlow()

    fun selectedTarget(): SpaceItem? {
        val id = _selectedTargetId.value
        return _spaceItems.value.firstOrNull { it.id == id } ?: _spaceItems.value.firstOrNull()
    }

    fun selectedProfile(): AiProfile? {
        val id = _selectedProfileId.value
        return _profiles.value.firstOrNull { it.id == id } ?: _profiles.value.firstOrNull()
    }

    fun selectTarget(id: String) {
        _selectedTargetId.value = id
        val item = _spaceItems.value.firstOrNull { it.id == id }
        if (item?.type == SpaceItemType.WEB_APP) {
            viewModelScope.launch { webSandbox.loadUrl(item.target) }
        }
    }

    fun updateGoal(goal: String) {
        _goalPrompt.value = goal
    }

    fun clearMessage() {
        _uiMessage.value = null
    }

    fun updateEngineSettings(next: EngineSettings) {
        orchestrator.updateSettings(next)
        _uiMessage.value = "Updated screenshot & engine policy"
    }

    fun getMcpToken(): String = orchestrator.getMcpToken()

    fun purgeScreenshotsNow() {
        orchestrator.purgeAllScreenshotsNow()
        _uiMessage.value = "Deleted all cached screenshots"
    }

    fun addWebApp(name: String, rawUrl: String): Boolean {
        val normalized = WebSandboxManager.normalizeHttpUrl(rawUrl)
        if (normalized == null) {
            _uiMessage.value = "Enter a valid http:// or https:// URL"
            return false
        }
        val displayName = name.trim().ifBlank {
            normalized.removePrefix("https://").removePrefix("http://").substringBefore("/")
        }
        val item = SpaceItem(
            name = displayName,
            type = SpaceItemType.WEB_APP,
            target = normalized
        )
        val updated = listOf(item) + _spaceItems.value
        _spaceItems.value = updated
        prefs.saveSpaceItems(updated)
        _selectedTargetId.value = item.id
        _uiMessage.value = "Added $displayName to Space"
        return true
    }

    fun addInstalledApp(info: InstalledAppInfo) {
        if (_spaceItems.value.any { it.type == SpaceItemType.INSTALLED_APP && it.target == info.packageName }) {
            _uiMessage.value = "${info.label} is already in your Space"
            return
        }
        val item = SpaceItem(
            name = info.label,
            type = SpaceItemType.INSTALLED_APP,
            target = info.packageName,
            componentName = info.launchComponent
        )
        val updated = listOf(item) + _spaceItems.value
        _spaceItems.value = updated
        prefs.saveSpaceItems(updated)
        _selectedTargetId.value = item.id
        _uiMessage.value = "Added ${info.label} to Space"
    }

    fun removeSpaceItem(id: String) {
        val updated = _spaceItems.value.filterNot { it.id == id }
        _spaceItems.value = updated
        prefs.saveSpaceItems(updated)
        if (_selectedTargetId.value == id) {
            _selectedTargetId.value = updated.firstOrNull()?.id
        }
    }

    fun loadInstalledApps() {
        if (_isLoadingApps.value) return
        _isLoadingApps.value = true
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) {
                val pm = app.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(launcherIntent, 0)
                }
                resolveInfos
                    .filter { it.activityInfo.packageName != app.packageName }
                    .distinctBy { it.activityInfo.packageName }
                    .map { ri ->
                        val ai = ri.activityInfo
                        val isSys = (ai.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        InstalledAppInfo(
                            label = ri.loadLabel(pm).toString().ifBlank { ai.packageName },
                            packageName = ai.packageName,
                            launchComponent = "${ai.packageName}/${ai.name}",
                            isSystemApp = isSys
                        )
                    }
                    .sortedWith(compareBy<InstalledAppInfo> { it.isSystemApp }.thenBy { it.label.lowercase() })
            }
            _installedApps.value = apps
            _isLoadingApps.value = false
        }
    }

    fun selectProfile(id: String) {
        _selectedProfileId.value = id
        prefs.setSelectedProfileId(id)
    }

    fun saveProfile(profile: AiProfile) {
        val existingIdx = _profiles.value.indexOfFirst { it.id == profile.id }
        val updated = if (existingIdx >= 0) {
            _profiles.value.toMutableList().apply { set(existingIdx, profile) }
        } else {
            listOf(profile) + _profiles.value
        }
        _profiles.value = updated
        prefs.saveProfiles(updated)
        _selectedProfileId.value = profile.id
        prefs.setSelectedProfileId(profile.id)
        _uiMessage.value = "Saved ${profile.name}"
    }

    fun deleteProfile(id: String) {
        if (_profiles.value.size <= 1) {
            _uiMessage.value = "Keep at least one AI profile"
            return
        }
        val updated = _profiles.value.filterNot { it.id == id }
        _profiles.value = updated
        prefs.saveProfiles(updated)
        if (_selectedProfileId.value == id) {
            val next = updated.first().id
            _selectedProfileId.value = next
            prefs.setSelectedProfileId(next)
        }
    }

    fun moveProfilePriority(id: String, moveUp: Boolean) {
        val current = _profiles.value.toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return
        val targetIdx = if (moveUp) idx - 1 else idx + 1
        if (targetIdx !in current.indices) return
        val moved = current.removeAt(idx)
        current.add(targetIdx, moved)
        _profiles.value = current
        prefs.saveProfiles(current)
    }

    fun testConnection(profile: AiProfile, onResult: ((ConnectionTestResult) -> Unit)? = null) {
        if (profile.id in _testingProfileIds.value) return
        _testingProfileIds.value = _testingProfileIds.value + profile.id
        viewModelScope.launch {
            val result = orchestrator.testProviderConnection(profile)
            _connectionTests.value = _connectionTests.value + (profile.id to result)
            _testingProfileIds.value = _testingProfileIds.value - profile.id
            onResult?.invoke(result)
            _uiMessage.value = "${profile.name}: ${result.message}"
        }
    }

    fun restoreFreeAiPresets() {
        val existingIds = _profiles.value.map { it.id }.toSet()
        val missingFree = prefs.defaultFreeProfiles().filterNot { it.id in existingIds }
        val updated = if (missingFree.isEmpty()) {
            _profiles.value
        } else {
            missingFree + _profiles.value
        }
        _profiles.value = updated
        prefs.saveProfiles(updated)
        val builtin = updated.firstOrNull { it.provider == com.auraspace.app.model.AiProvider.GEMINI_BUILTIN }
        if (builtin != null) {
            _selectedProfileId.value = builtin.id
            prefs.setSelectedProfileId(builtin.id)
        }
        _uiMessage.value = if (missingFree.isEmpty()) {
            "All free AI presets are already loaded"
        } else {
            "Added ${missingFree.size} free AI presets"
        }
    }

    fun openInstalledAppDirectly(item: SpaceItem) {
        if (item.type != SpaceItemType.INSTALLED_APP) {
            openUrlExternally(item.target)
            return
        }
        val launchIntent = app.packageManager.getLaunchIntentForPackage(item.target)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (launchIntent == null) {
            _uiMessage.value = "Could not launch ${item.name} (${item.target})"
            return
        }
        runCatching { app.startActivity(launchIntent) }
            .onFailure { _uiMessage.value = "Unable to open ${item.name}: ${it.localizedMessage}" }
    }

    fun openUrlExternally(rawUrl: String) {
        val normalized = WebSandboxManager.normalizeHttpUrl(rawUrl)
        if (normalized == null) {
            _uiMessage.value = "Invalid URL"
            return
        }
        val browserIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(normalized)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(browserIntent) }
            .onFailure { _uiMessage.value = "No browser found to open link" }
    }

    fun startAgent(runInParallel: Boolean = false) {
        val target = selectedTarget()
        val profile = selectedProfile()
        if (target == null) {
            _uiMessage.value = "Add an app or web app in the Space tab first"
            return
        }
        if (profile == null) {
            _uiMessage.value = "Configure an AI profile in AI Plug-Ins first"
            return
        }
        val missingReason = profile.missingCredentialReason()
        val hasReadyFallback = settings.value.autoFallbackEnabled &&
            _profiles.value.any { it.id != profile.id && it.fallbackEnabled && it.hasRequiredCredentials() }
        if (missingReason != null && !hasReadyFallback) {
            _uiMessage.value = "$missingReason — add it in AI Plug-Ins"
            return
        }
        if (missingReason != null && hasReadyFallback) {
            _uiMessage.value = "$missingReason — auto-fallback will switch to next ready provider"
        }
        orchestrator.startSession(
            target = target,
            profile = profile,
            goal = _goalPrompt.value,
            runInParallel = runInParallel
        )
        if (runInParallel) {
            _uiMessage.value = "Spawned parallel agent on ${target.name}"
        }
    }

    fun selectSession(sessionId: String) = orchestrator.selectSession(sessionId)

    fun pauseAgent() = orchestrator.pauseSession()

    fun resumeAgent() = orchestrator.resumeSession()

    fun sendSteeringHint(hint: String) {
        if (orchestrator.sendSteeringHint(hint)) {
            _uiMessage.value = "Steering sent to AI"
        } else {
            _uiMessage.value = "Start an agent first to steer it"
        }
    }

    fun addCustomTemplate(title: String, prompt: String, scopeToCurrentTarget: Boolean) {
        val cleanTitle = title.trim()
        val cleanPrompt = prompt.trim()
        if (cleanTitle.isEmpty() || cleanPrompt.isEmpty()) {
            _uiMessage.value = "Enter a template name and goal"
            return
        }
        val targetId = if (scopeToCurrentTarget) selectedTarget()?.id.orEmpty() else ""
        val tpl = SpaceTemplate(
            id = "custom_${java.util.UUID.randomUUID().toString().take(8)}",
            title = cleanTitle,
            description = if (targetId.isNotEmpty()) "Saved for ${selectedTarget()?.name ?: "app"}" else "Saved for all apps",
            goalPrompt = cleanPrompt,
            targetId = targetId,
            isCustom = true
        )
        val updated = listOf(tpl) + _customTemplates.value
        _customTemplates.value = updated
        prefs.saveCustomTemplates(updated)
        _uiMessage.value = "Saved template \"$cleanTitle\""
    }

    fun deleteCustomTemplate(id: String) {
        val updated = _customTemplates.value.filterNot { it.id == id }
        _customTemplates.value = updated
        prefs.saveCustomTemplates(updated)
    }

    fun stopAgent() = orchestrator.stopSession(saveReport = true)

    fun stopAllAgents() = orchestrator.stopAllSessions(saveReport = true)

    fun emergencyStopAll() {
        orchestrator.emergencyStopAll()
        _uiMessage.value = "Emergency stop completed"
    }

    fun resumeCheckpoint() {
        orchestrator.resumeFromCheckpoint(selectedProfile())
        _uiMessage.value = "Resuming interrupted session"
    }

    fun dismissCheckpoint() = orchestrator.dismissCheckpoint()

    fun saveReportAsScript(report: SessionReport) {
        val saved = orchestrator.saveReportAsScript(report, "${report.targetName} Flow")
        _uiMessage.value = if (saved != null) {
            "Saved replay script \"${saved.name}\""
        } else {
            "No recordable actions in this report"
        }
    }

    fun replayScript(script: ReplayScript) {
        orchestrator.replayScript(script)
        _uiMessage.value = "Replaying \"${script.name}\" (0 tokens)"
    }

    fun deleteScript(id: String) = orchestrator.deleteScript(id)

    fun captureBaselineForTarget(target: SpaceItem, label: String = "Baseline") {
        orchestrator.captureBaseline(target, label)
        _uiMessage.value = "Saving baseline for ${target.name}..."
    }

    fun runRegressionCheck(target: SpaceItem) {
        orchestrator.runManualRegressionCheck(target)
        _uiMessage.value = "Comparing ${target.name} against baseline..."
    }

    fun deleteBaseline(id: String) = orchestrator.deleteBaseline(id)

    fun clearReports() = orchestrator.clearReports()

    fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }
    }

    fun connectShizuku() {
        shizukuSandbox.requestPermissionOrBind()
    }

    companion object {
        fun resolveStartupGeminiProfileId(
            profiles: List<AiProfile>,
            savedId: String?
        ): String? {
            val savedGemini = savedId?.let { id ->
                profiles.firstOrNull {
                    it.id == id &&
                        (it.provider == AiProvider.GEMINI_BUILTIN || it.provider == AiProvider.GEMINI) &&
                        it.hasRequiredCredentials()
                }
            }
            if (savedGemini != null) return savedGemini.id
            return profiles.firstOrNull { it.id == "preset_gemini_builtin" }?.id
                ?: profiles.firstOrNull { it.provider == AiProvider.GEMINI_BUILTIN }?.id
                ?: profiles.firstOrNull { it.provider == AiProvider.GEMINI && it.hasRequiredCredentials() }?.id
                ?: profiles.firstOrNull()?.id
        }
    }
}
