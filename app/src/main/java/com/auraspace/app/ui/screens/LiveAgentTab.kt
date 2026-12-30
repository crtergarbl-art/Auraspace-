package com.auraspace.app.ui.screens

import android.graphics.BitmapFactory
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.auraspace.app.agent.AgentUiSnapshot
import com.auraspace.app.data.VaultStats
import com.auraspace.app.model.AgentRunState
import com.auraspace.app.model.AgentStepLog
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.BugFinding
import com.auraspace.app.model.EngineSettings
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import com.auraspace.app.sandbox.AuraAccessibilityService
import com.auraspace.app.sandbox.ShizukuSandboxManager
import com.auraspace.app.sandbox.WebSandboxManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import com.auraspace.app.model.SpaceTemplate
import com.auraspace.app.ui.components.EmptyStatePanel
import com.auraspace.app.ui.components.LiveReticleOverlay
import com.auraspace.app.ui.components.ScreenshotPreviewTarget
import com.auraspace.app.ui.components.ScreenshotViewerDialog
import com.auraspace.app.ui.components.SeverityBadge
import com.auraspace.app.ui.theme.AuraAmber
import com.auraspace.app.ui.theme.AuraCoral
import com.auraspace.app.ui.theme.AuraGreen

@Composable
fun LiveAgentTab(
    spaceItems: List<SpaceItem>,
    selectedTarget: SpaceItem?,
    activeProfile: AiProfile?,
    goalPrompt: String,
    snapshot: AgentUiSnapshot,
    sessions: List<AgentUiSnapshot>,
    selectedSessionId: String?,
    settings: EngineSettings,
    vaultStats: VaultStats,
    isFullscreen: Boolean,
    webSandbox: WebSandboxManager,
    shizukuSandbox: ShizukuSandboxManager,
    onSelectTarget: (String) -> Unit,
    onSelectSession: (String) -> Unit,
    onGoalChange: (String) -> Unit,
    onStart: (runInParallel: Boolean) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onStopAll: () -> Unit,
    onToggleFullscreen: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDirectly: (SpaceItem) -> Unit = {},
    onOpenUrlExternally: (String) -> Unit = {},
    customTemplates: List<SpaceTemplate> = emptyList(),
    onAddCustomTemplate: (title: String, prompt: String, scopeToTarget: Boolean) -> Unit = { _, _, _ -> },
    onDeleteCustomTemplate: (String) -> Unit = {},
    onSendSteering: (String) -> Unit = {},
    savedCheckpoint: com.auraspace.app.model.ActiveSessionCheckpoint? = null,
    onResumeCheckpoint: () -> Unit = {},
    onDismissCheckpoint: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val shizukuFrame by shizukuSandbox.lastFrame.collectAsState()
    val a11yFrame by AuraAccessibilityService.lastFrame.collectAsState()
    val currentWebUrl by webSandbox.currentUrl.collectAsState()
    val canGoBack by webSandbox.canGoBack.collectAsState()
    val canGoForward by webSandbox.canGoForward.collectAsState()
    val isWebLoading by webSandbox.isLoading.collectAsState()
    val webProgress by webSandbox.loadProgress.collectAsState()
    val isRunning = snapshot.runState == AgentRunState.RUNNING
    val isPaused = snapshot.runState == AgentRunState.PAUSED
    val isActive = isRunning || isPaused
    val displayedTarget = remember(isActive, snapshot.activeTarget, selectedTarget) {
        if (isActive && snapshot.activeTarget != null) snapshot.activeTarget else selectedTarget
    }
    var urlInput by remember { mutableStateOf(displayedTarget?.target.orEmpty()) }
    LaunchedEffect(currentWebUrl, displayedTarget?.id) {
        val next = if (displayedTarget?.type == SpaceItemType.WEB_APP) {
            currentWebUrl.ifBlank { displayedTarget.target }
        } else {
            ""
        }
        if (next.isNotBlank()) urlInput = next
    }
    val activeSessionsCount = remember(sessions) {
        sessions.count { it.runState == AgentRunState.RUNNING || it.runState == AgentRunState.PAUSED }
    }

    var fullscreenControlsOpen by remember { mutableStateOf(false) }
    var steerInput by remember { mutableStateOf("") }
    var showAddTemplateDialog by remember { mutableStateOf(false) }
    var previewScreenshot by remember { mutableStateOf<ScreenshotPreviewTarget?>(null) }

    val availableTemplates = remember(customTemplates, selectedTarget?.id) {
        val scoped = customTemplates.filter { it.targetId.isBlank() || it.targetId == selectedTarget?.id }
        scoped + SpaceTemplate.BUILT_INS
    }

    // Fullscreen isolated app mode — NOTHING visible except one tiny arrow; tapping it pops out controls
    if (isFullscreen) {
        BackHandler {
            if (fullscreenControlsOpen) fullscreenControlsOpen = false
            else onToggleFullscreen(false)
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            SandboxPreviewSurface(
                selectedTarget = displayedTarget,
                isActive = isActive,
                isRunning = isRunning,
                snapshot = snapshot,
                webSandbox = webSandbox,
                fallbackFrame = shizukuFrame ?: a11yFrame,
                onOpenDirectly = onOpenDirectly,
                modifier = Modifier.fillMaxSize()
            )

            // Only a tiny discreet arrow is visible when collapsed; clicking toggles the compact pop-out controls
            if (!fullscreenControlsOpen) {
                IconButton(
                    onClick = { fullscreenControlsOpen = true },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(2.dp)
                        .testTag("fullscreen_controls_arrow")
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.48f))
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                            contentDescription = "Show fullscreen controls",
                            tint = Color.White.copy(alpha = 0.78f),
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF141414).copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, Color(0xFF333333)),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .sizeIn(maxWidth = 300.dp)
                        .testTag("fullscreen_controls_panel")
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            IconButton(
                                onClick = { fullscreenControlsOpen = false },
                                modifier = Modifier.testTag("collapse_fullscreen_controls_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = "Hide controls",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = {
                                    fullscreenControlsOpen = false
                                    onToggleFullscreen(false)
                                },
                                modifier = Modifier.testTag("exit_fullscreen_arrow")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FullscreenExit,
                                    contentDescription = "Exit fullscreen (keep AI running)",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            if (isActive) {
                                IconButton(
                                    onClick = if (isRunning) onPause else onResume,
                                    modifier = Modifier.testTag("fullscreen_pause_resume_button")
                                ) {
                                    Icon(
                                        imageVector = if (isRunning) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                        contentDescription = if (isRunning) "Pause AI" else "Resume AI",
                                        tint = if (isRunning) AuraAmber else AuraGreen,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(
                                    onClick = onStop,
                                    modifier = Modifier.testTag("fullscreen_stop_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Stop,
                                        contentDescription = "Stop AI",
                                        tint = AuraCoral,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            } else {
                                IconButton(
                                    onClick = { onStart(false) },
                                    modifier = Modifier.testTag("fullscreen_start_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = "Start AI",
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            if (isActive) {
                                Text(
                                    text = "${snapshot.stepIndex}/${snapshot.maxSteps}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFBDBDBD),
                                    modifier = Modifier.padding(horizontal = 6.dp)
                                )
                            }
                        }

                        if (isActive) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = Color(0xFF222222),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    BasicTextField(
                                        value = steerInput,
                                        onValueChange = { steerInput = it },
                                        singleLine = true,
                                        textStyle = MaterialTheme.typography.bodySmall.copy(color = Color.White),
                                        cursorBrush = SolidColor(Color.White),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                        keyboardActions = KeyboardActions(
                                            onSend = {
                                                if (steerInput.isNotBlank()) {
                                                    onSendSteering(steerInput)
                                                    steerInput = ""
                                                }
                                            }
                                        ),
                                        decorationBox = { inner ->
                                            Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                                if (steerInput.isEmpty()) {
                                                    Text(
                                                        "Steer AI...",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = Color(0xFF7D7D7D)
                                                    )
                                                }
                                                inner()
                                            }
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("fullscreen_steer_input")
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        if (steerInput.isNotBlank()) {
                                            onSendSteering(steerInput)
                                            steerInput = ""
                                        }
                                    },
                                    modifier = Modifier.testTag("fullscreen_steer_send_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Send,
                                        contentDescription = "Send steering instruction",
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier.fillMaxSize()
    ) {
        // Multi-Agent switcher strip
        if (sessions.isNotEmpty()) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(sessions, key = { it.sessionId }) { session ->
                            val selected = session.sessionId == selectedSessionId
                            val running = session.runState == AgentRunState.RUNNING
                            FilterChip(
                                selected = selected,
                                onClick = { onSelectSession(session.sessionId) },
                                leadingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(
                                                when {
                                                    running -> AuraGreen
                                                    session.runState == AgentRunState.PAUSED -> AuraAmber
                                                    session.runState == AgentRunState.ERROR -> AuraCoral
                                                    else -> MaterialTheme.colorScheme.outline
                                                }
                                            )
                                    )
                                },
                                label = {
                                    Text(
                                        text = "${session.activeTarget?.name?.take(12) ?: "Agent"} #${session.stepIndex}",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                },
                                modifier = Modifier.testTag("agent_session_chip_${session.sessionId}")
                            )
                        }
                    }
                    if (activeSessionsCount > 1) {
                        TextButton(
                            onClick = onStopAll,
                            modifier = Modifier.testTag("stop_all_agents_button")
                        ) {
                            Text("Stop All", color = AuraCoral, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }

        // Token & Screenshot policy compact bar
        item {
            Surface(
                onClick = onOpenSettings,
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("screenshot_policy_banner")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = buildString {
                            append("Shots ${vaultStats.usedThisMinute}/${settings.maxScreenshotsPerMinute}/min")
                            append(" • ${if (settings.screenshotRetentionMinutes >= 60) "${settings.screenshotRetentionMinutes / 60}h" else "${settings.screenshotRetentionMinutes}m"} del")
                            if (snapshot.tokensUsed > 0) append(" • ${snapshot.tokensUsed} tok ($${"%.3f".format(snapshot.costUsd)})")
                            else if (vaultStats.estimatedTokensSaved > 0) append(" • ~${vaultStats.estimatedTokensSaved / 1000}k saved")
                            if (settings.localOfflineOnly) append(" • OFFLINE")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = "Adjust screenshot & engine policy",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        // Interrupted session resume banner
        if (savedCheckpoint != null && !isActive) {
            item {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = AuraAmber.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, AuraAmber.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth().testTag("resume_checkpoint_banner")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Interrupted: ${savedCheckpoint.targetName}",
                                style = MaterialTheme.typography.titleSmall,
                                color = AuraAmber,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Step ${savedCheckpoint.nextStepIndex}/${savedCheckpoint.maxSteps} saved",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = onDismissCheckpoint) { Text("Dismiss") }
                        Button(onClick = onResumeCheckpoint, modifier = Modifier.testTag("resume_checkpoint_button")) {
                            Text("Resume")
                        }
                    }
                }
            }
        }

        if (spaceItems.isNotEmpty()) {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(spaceItems, key = { it.id }) { item ->
                        FilterChip(
                            selected = item.id == selectedTarget?.id,
                            onClick = { onSelectTarget(item.id) },
                            label = { Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.testTag("target_chip_${item.id}")
                        )
                    }
                }
            }
        }

        // Live Co-Pilot Preview Frame with Fullscreen button
        item {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(
                    1.dp,
                    when {
                        isRunning -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                        isPaused -> AuraAmber.copy(alpha = 0.5f)
                        else -> MaterialTheme.colorScheme.outlineVariant
                    }
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .padding(start = 12.dp, end = 2.dp, top = 2.dp, bottom = 2.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            isRunning -> AuraGreen
                                            isPaused -> AuraAmber
                                            snapshot.runState == AgentRunState.ERROR -> AuraCoral
                                            else -> MaterialTheme.colorScheme.outline
                                        }
                                    )
                            )
                            Text(
                                text = snapshot.currentPhase,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = if (snapshot.stepIndex > 0) "S${snapshot.stepIndex}/${snapshot.maxSteps}" else (activeProfile?.provider?.displayName?.take(10) ?: "AI"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        IconButton(
                            onClick = { onToggleFullscreen(true) },
                            modifier = Modifier.testTag("enter_fullscreen_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Fullscreen,
                                contentDescription = "Open fullscreen mode",
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    if (displayedTarget?.type == SpaceItemType.WEB_APP) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                .padding(horizontal = 2.dp)
                        ) {
                            IconButton(
                                onClick = { webSandbox.navigateBack() },
                                enabled = canGoBack,
                                modifier = Modifier.testTag("webview_back_button")
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = "Back",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = { webSandbox.navigateForward() },
                                enabled = canGoForward,
                                modifier = Modifier.testTag("webview_forward_button")
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.ArrowForward,
                                    contentDescription = "Forward",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.weight(1f)
                            ) {
                                BasicTextField(
                                    value = urlInput,
                                    onValueChange = { urlInput = it },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall.copy(
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                    keyboardActions = KeyboardActions(
                                        onGo = { webSandbox.loadUrlNow(urlInput) }
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                        .testTag("webview_url_input")
                                )
                            }
                            IconButton(
                                onClick = { webSandbox.reload() },
                                modifier = Modifier.testTag("webview_reload_button")
                            ) {
                                Icon(
                                    Icons.Rounded.Refresh,
                                    contentDescription = "Reload page",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = { onOpenUrlExternally(urlInput.ifBlank { displayedTarget.target }) },
                                modifier = Modifier.testTag("webview_open_external_button")
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.OpenInNew,
                                    contentDescription = "Open in phone browser",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        if (isWebLoading && webProgress in 1..99) {
                            LinearProgressIndicator(
                                progress = { webProgress / 100f },
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth().height(2.dp)
                            )
                        }
                    }

                    SandboxPreviewSurface(
                        selectedTarget = displayedTarget,
                        isActive = isActive,
                        isRunning = isRunning,
                        snapshot = snapshot,
                        webSandbox = webSandbox,
                        fallbackFrame = shizukuFrame ?: a11yFrame,
                        onOpenDirectly = onOpenDirectly,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(9f / 10f)
                    )
                }
            }
        }

        // Saved Goal Templates row (custom per-app + built-in)
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    FilterChip(
                        selected = false,
                        onClick = { showAddTemplateDialog = true },
                        leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(14.dp)) },
                        label = { Text("Save Goal", style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.testTag("add_custom_template_chip")
                    )
                }
                items(availableTemplates, key = { it.id }) { tpl ->
                    FilterChip(
                        selected = goalPrompt == tpl.goalPrompt,
                        onClick = { onGoalChange(tpl.goalPrompt) },
                        trailingIcon = if (tpl.isCustom) {
                            {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Delete template ${tpl.title}",
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clickable { onDeleteCustomTemplate(tpl.id) }
                                )
                            }
                        } else null,
                        label = { Text(tpl.title, style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.testTag("template_chip_${tpl.id}")
                    )
                }
            }
        }

        // Goal prompt & Co-Pilot controls
        item {
            OutlinedTextField(
                value = goalPrompt,
                onValueChange = onGoalChange,
                label = { Text("Task or QA Goal") },
                placeholder = { Text("e.g., Sign in, open Settings, check for layout bugs") },
                minLines = 2,
                maxLines = 3,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("goal_prompt_input")
            )
        }

        // Multi-App Stack & Task Notes compact bar
        if (snapshot.appStackNames.isNotEmpty() || snapshot.taskNotes.isNotEmpty()) {
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth().testTag("multi_app_context_bar")
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (snapshot.appStackNames.isNotEmpty()) {
                            Text(
                                text = "APP STACK: ${snapshot.appStackNames.joinToString(" -> ")} -> ${displayedTarget?.name ?: "Current"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (snapshot.taskNotes.isNotEmpty()) {
                            Text(
                                text = "NOTES: " + snapshot.taskNotes.entries.take(4).joinToString(" • ") { "${it.key}=${it.value.take(24)}" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Live Element Inspector (shows exact DOM / UI tree nodes seen by AI)
        if (snapshot.liveElements.isNotEmpty()) {
            item {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "ELEMENT INSPECTOR (${snapshot.liveElements.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(snapshot.liveElements.take(15)) { node ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    Text(
                                        text = "${node.kind}: ${node.label.take(18)} @${node.x},${node.y}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (!isActive) {
                    Button(
                        onClick = { onStart(false) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("start_agent_button")
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Run AI", maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = { onStart(true) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .height(50.dp)
                            .testTag("spawn_parallel_agent_button")
                    ) {
                        Icon(Icons.Outlined.AddCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Parallel", maxLines = 1)
                    }
                } else {
                    if (isRunning) {
                        FilledTonalButton(
                            onClick = onPause,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = AuraAmber.copy(alpha = 0.2f),
                                contentColor = AuraAmber
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("pause_agent_button")
                        ) {
                            Icon(Icons.Rounded.Pause, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Take Over")
                        }
                    } else {
                        Button(
                            onClick = onResume,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("resume_agent_button")
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Resume")
                        }
                    }
                    FilledTonalButton(
                        onClick = { onStart(true) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .height(50.dp)
                            .testTag("spawn_parallel_active_button")
                    ) {
                        Icon(Icons.Outlined.AddCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    OutlinedButton(
                        onClick = onStop,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, AuraCoral.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AuraCoral),
                        modifier = Modifier
                            .height(50.dp)
                            .testTag("stop_agent_button")
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = null)
                    }
                }
            }
        }

        if (isActive) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = steerInput,
                        onValueChange = { steerInput = it },
                        placeholder = {
                            Text(
                                if (snapshot.pendingSteeringCount > 0) "Steering queued (${snapshot.pendingSteeringCount}) — add another..."
                                else "Steer AI live (e.g., scroll down & check menu)"
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (steerInput.isNotBlank()) {
                                    onSendSteering(steerInput)
                                    steerInput = ""
                                }
                            }
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("live_steer_input")
                    )
                    FilledTonalButton(
                        onClick = {
                            if (steerInput.isNotBlank()) {
                                onSendSteering(steerInput)
                                steerInput = ""
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .height(52.dp)
                            .testTag("live_steer_send_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = "Send steering instruction",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        item {
            AnimatedVisibility(visible = snapshot.lastError != null) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = snapshot.lastError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        if (snapshot.bugs.isNotEmpty()) {
            item {
                Text(
                    text = "BUGS DETECTED (${snapshot.bugs.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = AuraCoral
                )
            }
            items(snapshot.bugs, key = { it.id }) { bug ->
                BugFindingCard(
                    bug = bug,
                    onOpenScreenshot = { previewScreenshot = it }
                )
            }
        }

        item {
            Text(
                text = "ACTIVITY",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 2.dp)
            )
        }

        if (snapshot.logs.isEmpty()) {
            item {
                EmptyStatePanel(
                    icon = Icons.Rounded.AutoAwesome,
                    title = "Agent ready",
                    subtitle = "Tap Run AI for solo mode, Parallel for multi-agent testing, or Fullscreen for distraction-free viewing."
                )
            }
        } else {
            itemsIndexed(snapshot.logs, key = { index, it -> "${it.stepIndex}_${it.timestampMs}_$index" }) { _, log ->
                StepLogCard(log)
            }
        }

        item { Spacer(Modifier.height(10.dp)) }
    }

    previewScreenshot?.let { target ->
        ScreenshotViewerDialog(
            target = target,
            onDismiss = { previewScreenshot = null }
        )
    }

    if (showAddTemplateDialog) {
        SaveGoalTemplateDialog(
            targetName = selectedTarget?.name,
            initialPrompt = goalPrompt,
            onDismiss = { showAddTemplateDialog = false },
            onSave = { title, prompt, scopeToTarget ->
                onAddCustomTemplate(title, prompt, scopeToTarget)
                showAddTemplateDialog = false
            }
        )
    }
}

@Composable
private fun SandboxPreviewSurface(
    selectedTarget: SpaceItem?,
    isActive: Boolean,
    isRunning: Boolean,
    snapshot: AgentUiSnapshot,
    webSandbox: WebSandboxManager,
    fallbackFrame: android.graphics.Bitmap?,
    onOpenDirectly: (SpaceItem) -> Unit = {},
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerLowest)
    ) {
        if (selectedTarget?.type == SpaceItemType.WEB_APP) {
            LaunchedEffect(selectedTarget.id, selectedTarget.target, isActive) {
                if (!isActive && selectedTarget.target.isNotBlank()) {
                    val normTarget = selectedTarget.target.trimEnd('/')
                    val normCurrent = webSandbox.currentUrl.value.trimEnd('/')
                    if (normCurrent.isBlank() || normCurrent != normTarget) {
                        webSandbox.loadUrlNow(selectedTarget.target)
                    }
                }
            }
            AndroidView(
                factory = { ctx ->
                    webSandbox.obtainWebView(ctx).apply {
                        (parent as? ViewGroup)?.removeView(this)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        if (url.isNullOrBlank()) {
                            loadUrl(selectedTarget.target)
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else if (fallbackFrame != null) {
            Image(
                bitmap = fallbackFrame.asImageBitmap(),
                contentDescription = "Live sandbox display frame",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(24.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.SmartToy,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                    modifier = Modifier.size(40.dp)
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = selectedTarget?.name ?: "Select a target above",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Open directly on your phone or run AI to inspect live frames.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (selectedTarget?.type == SpaceItemType.INSTALLED_APP) {
                    Spacer(Modifier.height(14.dp))
                    FilledTonalButton(
                        onClick = { onOpenDirectly(selectedTarget) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("open_installed_app_directly_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Open ${selectedTarget.name}")
                    }
                }
            }
        }

        if (isRunning && snapshot.lastReticleX != null && snapshot.lastReticleY != null) {
            LiveReticleOverlay(
                normX = snapshot.lastReticleX,
                normY = snapshot.lastReticleY,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun BugFindingCard(
    bug: BugFinding,
    onOpenScreenshot: (ScreenshotPreviewTarget) -> Unit = {}
) {
    val thumbBitmap = remember(bug.screenshotPath) {
        if (bug.screenshotPath.isBlank()) null
        else runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            BitmapFactory.decodeFile(bug.screenshotPath, opts)?.asImageBitmap()
        }.getOrNull()
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = AuraCoral.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, AuraCoral.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(12.dp)
        ) {
            if (thumbBitmap != null) {
                Image(
                    bitmap = thumbBitmap,
                    contentDescription = "Tap to view bug screenshot",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(width = 56.dp, height = 84.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            onOpenScreenshot(
                                ScreenshotPreviewTarget(
                                    path = bug.screenshotPath,
                                    title = bug.summary,
                                    subtitle = bug.detail,
                                    severity = bug.severity.label
                                )
                            )
                        }
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(Icons.Rounded.BugReport, contentDescription = null, tint = AuraCoral, modifier = Modifier.size(16.dp))
                    SeverityBadge(label = bug.severity.label, severity = bug.severity.name)
                    Text(
                        text = "S${bug.stepIndex}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = bug.summary,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (bug.detail.isNotBlank() && bug.detail != bug.summary) {
                    Text(
                        text = bug.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun StepLogCard(log: AgentStepLog) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("#${log.stepIndex}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(log.action.name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                    if (log.screenshotUsed) {
                        Text("SHOT", style = MaterialTheme.typography.labelSmall, color = AuraGreen)
                    }
                    if (log.isRecovery) {
                        Text("REC", style = MaterialTheme.typography.labelSmall, color = AuraAmber)
                    }
                    Text(
                        text = log.targetInfo,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = log.status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (log.thought.isNotBlank()) {
                Text(
                    text = log.thought,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun SaveGoalTemplateDialog(
    targetName: String?,
    initialPrompt: String,
    onDismiss: () -> Unit,
    onSave: (title: String, prompt: String, scopeToTarget: Boolean) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf(initialPrompt) }
    var scopeToApp by remember { mutableStateOf(!targetName.isNullOrBlank()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save Goal Template", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Template Name") },
                    placeholder = { Text("e.g., Login Check") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_template_name_input")
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Goal Prompt") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_template_prompt_input")
                )
                if (!targetName.isNullOrBlank()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Checkbox(
                            checked = scopeToApp,
                            onCheckedChange = { scopeToApp = it }
                        )
                        Text(
                            text = "Save only for $targetName",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(title, prompt, scopeToApp) },
                modifier = Modifier.testTag("save_custom_template_confirm_button")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
