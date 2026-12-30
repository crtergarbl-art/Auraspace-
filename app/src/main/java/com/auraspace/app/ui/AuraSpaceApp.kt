package com.auraspace.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.rounded.Assessment
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.auraspace.app.ui.components.EngineSettingsDialog
import com.auraspace.app.ui.screens.LiveAgentTab
import com.auraspace.app.ui.screens.PluginsTab
import com.auraspace.app.ui.screens.ReportsTab
import com.auraspace.app.ui.screens.SpaceTab
import androidx.compose.material3.NavigationRailItemDefaults
import com.auraspace.app.ui.theme.AuraCoral

private enum class AuraTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
) {
    SPACE("Space", Icons.Rounded.Hub, Icons.Outlined.Hub, "nav_space"),
    LIVE("Live & AI", Icons.Rounded.PlayCircle, Icons.Outlined.PlayCircle, "nav_live"),
    PLUGINS("AI Plug-Ins", Icons.Rounded.Extension, Icons.Outlined.Extension, "nav_plugins"),
    REPORTS("Reports", Icons.Rounded.Assessment, Icons.Outlined.Assessment, "nav_reports")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuraSpaceApp(
    viewModel: AuraSpaceViewModel,
    onCloseApp: (stopAgents: Boolean) -> Unit = {}
) {
    var activeTab by remember { mutableStateOf(AuraTab.SPACE) }
    var isFullscreen by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showWizardDialog by remember { mutableStateOf(false) }
    var showCloseMenu by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    val spaceItems by viewModel.spaceItems.collectAsStateWithLifecycle()
    val selectedTargetId by viewModel.selectedTargetId.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val selectedProfileId by viewModel.selectedProfileId.collectAsStateWithLifecycle()
    val goalPrompt by viewModel.goalPrompt.collectAsStateWithLifecycle()
    val installedApps by viewModel.installedApps.collectAsStateWithLifecycle()
    val isLoadingApps by viewModel.isLoadingApps.collectAsStateWithLifecycle()
    val shizukuStatus by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val accessibilityConnected by viewModel.accessibilityConnected.collectAsStateWithLifecycle()
    val snapshot by viewModel.agentSnapshot.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val selectedSessionId by viewModel.selectedSessionId.collectAsStateWithLifecycle()
    val reports by viewModel.reports.collectAsStateWithLifecycle()
    val scripts by viewModel.scripts.collectAsStateWithLifecycle()
    val baselines by viewModel.baselines.collectAsStateWithLifecycle()
    val lastRegressionResult by viewModel.lastRegressionResult.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val savedCheckpoint by viewModel.savedCheckpoint.collectAsStateWithLifecycle()
    val vaultStats by viewModel.vaultStats.collectAsStateWithLifecycle()
    val uiMessage by viewModel.uiMessage.collectAsStateWithLifecycle()
    val connectionTests by viewModel.connectionTests.collectAsStateWithLifecycle()
    val testingProfileIds by viewModel.testingProfileIds.collectAsStateWithLifecycle()
    val customTemplates by viewModel.customTemplates.collectAsStateWithLifecycle()

    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    LaunchedEffect(activeTab) {
        if (activeTab != AuraTab.LIVE) {
            viewModel.webSandbox.detachFromHost(appContext)
        }
    }

    LaunchedEffect(uiMessage) {
        uiMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    val selectedTarget = spaceItems.firstOrNull { it.id == selectedTargetId } ?: spaceItems.firstOrNull()
    val activeProfile = profiles.firstOrNull { it.id == selectedProfileId } ?: profiles.firstOrNull()

    // True Fullscreen Sandbox mode hides chrome completely (only tiny arrow exits!)
    if (isFullscreen && activeTab == AuraTab.LIVE) {
        LiveAgentTab(
            spaceItems = spaceItems,
            selectedTarget = selectedTarget,
            activeProfile = activeProfile,
            goalPrompt = goalPrompt,
            snapshot = snapshot,
            sessions = sessions,
            selectedSessionId = selectedSessionId,
            settings = settings,
            vaultStats = vaultStats,
            isFullscreen = true,
            webSandbox = viewModel.orchestrator.getWebSandboxForSession(selectedSessionId),
            shizukuSandbox = viewModel.shizukuSandbox,
            onSelectTarget = viewModel::selectTarget,
            onSelectSession = viewModel::selectSession,
            onGoalChange = viewModel::updateGoal,
            onStart = viewModel::startAgent,
            onPause = viewModel::pauseAgent,
            onResume = viewModel::resumeAgent,
            onStop = viewModel::stopAgent,
            onStopAll = viewModel::stopAllAgents,
            onToggleFullscreen = { isFullscreen = it },
            onOpenSettings = { showSettingsDialog = true },
            onOpenDirectly = viewModel::openInstalledAppDirectly,
            onOpenUrlExternally = viewModel::openUrlExternally,
            customTemplates = customTemplates,
            onAddCustomTemplate = viewModel::addCustomTemplate,
            onDeleteCustomTemplate = viewModel::deleteCustomTemplate,
            onSendSteering = viewModel::sendSteeringHint,
            modifier = Modifier.fillMaxSize()
        )
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                Column {
                    TopAppBar(
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "AuraSpace",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                Text(
                                    text = "  AI",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = { showSettingsDialog = true },
                                modifier = Modifier.testTag("open_engine_settings_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Tune,
                                    contentDescription = "Engine & screenshot policy",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Box {
                                IconButton(
                                    onClick = { showCloseMenu = true },
                                    modifier = Modifier.testTag("app_menu_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.MoreVert,
                                        contentDescription = "App options",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                DropdownMenu(
                                    expanded = showCloseMenu,
                                    onDismissRequest = { showCloseMenu = false },
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Setup Wizard") },
                                        onClick = {
                                            showCloseMenu = false
                                            showWizardDialog = true
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Minimize (Keep AI Running)") },
                                        onClick = {
                                            showCloseMenu = false
                                            onCloseApp(false)
                                        }
                                    )
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Outlined.PowerSettingsNew, contentDescription = null, tint = AuraCoral) },
                                        text = { Text("Emergency Stop All", color = AuraCoral) },
                                        onClick = {
                                            showCloseMenu = false
                                            viewModel.emergencyStopAll()
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Outlined.PowerSettingsNew, contentDescription = null, tint = AuraCoral) },
                                        text = { Text("Stop All & Close App", color = AuraCoral) },
                                        onClick = {
                                            showCloseMenu = false
                                            onCloseApp(true)
                                        }
                                    )
                                }
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background
                        )
                    )
                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }
            },
            bottomBar = {
                if (!useRail) {
                    Column {
                        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            tonalElevation = 0.dp,
                            windowInsets = WindowInsets.navigationBars
                        ) {
                            AuraTab.entries.forEach { tab ->
                                val selected = tab == activeTab
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { activeTab = tab },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(tab.label) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        indicatorColor = MaterialTheme.colorScheme.surfaceContainerHighest
                                    ),
                                    modifier = Modifier.testTag(tab.testTag)
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)
                    ) {
                        AuraTab.entries.forEach { tab ->
                            val selected = tab == activeTab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { activeTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = tab.label
                                    )
                                },
                                label = { Text(tab.label) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    indicatorColor = MaterialTheme.colorScheme.surfaceContainerHighest
                                ),
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }

                Box(
                    contentAlignment = Alignment.TopCenter,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                ) {
                    val contentModifier = Modifier.widthIn(max = 760.dp)
                    when (activeTab) {
                        AuraTab.SPACE -> SpaceTab(
                            spaceItems = spaceItems,
                            selectedTargetId = selectedTarget?.id,
                            shizukuStatus = shizukuStatus,
                            accessibilityConnected = accessibilityConnected,
                            installedApps = installedApps,
                            isLoadingApps = isLoadingApps,
                            onConnectShizuku = viewModel::connectShizuku,
                            onOpenAccessibility = viewModel::openAccessibilitySettings,
                            onLoadInstalledApps = viewModel::loadInstalledApps,
                            onAddInstalledApp = viewModel::addInstalledApp,
                            onAddWebApp = viewModel::addWebApp,
                            onRemoveItem = viewModel::removeSpaceItem,
                            onLaunchInLive = { item ->
                                viewModel.selectTarget(item.id)
                                activeTab = AuraTab.LIVE
                                isFullscreen = true
                            },
                            onOpenDirectly = viewModel::openInstalledAppDirectly,
                            modifier = contentModifier
                        )
                        AuraTab.LIVE -> LiveAgentTab(
                            spaceItems = spaceItems,
                            selectedTarget = selectedTarget,
                            activeProfile = activeProfile,
                            goalPrompt = goalPrompt,
                            snapshot = snapshot,
                            sessions = sessions,
                            selectedSessionId = selectedSessionId,
                            settings = settings,
                            vaultStats = vaultStats,
                            isFullscreen = false,
                            webSandbox = viewModel.orchestrator.getWebSandboxForSession(selectedSessionId),
                            shizukuSandbox = viewModel.shizukuSandbox,
                            onSelectTarget = viewModel::selectTarget,
                            onSelectSession = viewModel::selectSession,
                            onGoalChange = viewModel::updateGoal,
                            onStart = viewModel::startAgent,
                            onPause = viewModel::pauseAgent,
                            onResume = viewModel::resumeAgent,
                            onStop = viewModel::stopAgent,
                            onStopAll = viewModel::stopAllAgents,
                            onToggleFullscreen = { isFullscreen = it },
                            onOpenSettings = { showSettingsDialog = true },
                            onOpenDirectly = viewModel::openInstalledAppDirectly,
                            onOpenUrlExternally = viewModel::openUrlExternally,
                            customTemplates = customTemplates,
                            onAddCustomTemplate = viewModel::addCustomTemplate,
                            onDeleteCustomTemplate = viewModel::deleteCustomTemplate,
                            onSendSteering = viewModel::sendSteeringHint,
                            savedCheckpoint = savedCheckpoint,
                            onResumeCheckpoint = viewModel::resumeCheckpoint,
                            onDismissCheckpoint = viewModel::dismissCheckpoint,
                            modifier = contentModifier
                        )
                        AuraTab.PLUGINS -> PluginsTab(
                            profiles = profiles,
                            selectedProfileId = activeProfile?.id,
                            autoFallbackEnabled = settings.autoFallbackEnabled,
                            connectionTests = connectionTests,
                            testingProfileIds = testingProfileIds,
                            onSelectProfile = viewModel::selectProfile,
                            onSaveProfile = viewModel::saveProfile,
                            onDeleteProfile = viewModel::deleteProfile,
                            onMovePriority = viewModel::moveProfilePriority,
                            onTestConnection = viewModel::testConnection,
                            onRestoreFreePresets = viewModel::restoreFreeAiPresets,
                            modifier = contentModifier
                        )
                        AuraTab.REPORTS -> ReportsTab(
                            reports = reports,
                            scripts = scripts,
                            baselines = baselines,
                            spaceItems = spaceItems,
                            lastRegressionResult = lastRegressionResult,
                            settings = settings,
                            onSaveReportAsScript = viewModel::saveReportAsScript,
                            onReplayScript = { script ->
                                viewModel.replayScript(script)
                                activeTab = AuraTab.LIVE
                                isFullscreen = true
                            },
                            onDeleteScript = viewModel::deleteScript,
                            onCaptureBaseline = viewModel::captureBaselineForTarget,
                            onRunRegressionCheck = viewModel::runRegressionCheck,
                            onDeleteBaseline = viewModel::deleteBaseline,
                            onClearReports = viewModel::clearReports,
                            modifier = contentModifier
                        )
                    }
                }
            }
        }
    }

    if (showSettingsDialog) {
        EngineSettingsDialog(
            initial = settings,
            vaultStats = vaultStats,
            mcpToken = viewModel.getMcpToken(),
            onDismiss = { showSettingsDialog = false },
            onSave = {
                viewModel.updateEngineSettings(it)
                showSettingsDialog = false
            },
            onPurgeNow = viewModel::purgeScreenshotsNow
        )
    }

    if (showWizardDialog) {
        com.auraspace.app.ui.components.SetupWizardDialog(
            shizukuStatus = shizukuStatus,
            accessibilityConnected = accessibilityConnected,
            onConnectShizuku = viewModel::connectShizuku,
            onOpenAccessibility = viewModel::openAccessibilitySettings,
            onDismiss = { showWizardDialog = false }
        )
    }
}
