package com.auraspace.app.ui.screens

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Assessment
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.auraspace.app.ai.ConnectionTestResult
import com.auraspace.app.model.AiProfile
import com.auraspace.app.model.AiProvider
import com.auraspace.app.model.EngineSettings
import com.auraspace.app.model.RegressionCheckResult
import com.auraspace.app.model.ReplayScript
import com.auraspace.app.model.SessionReport
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.VisualBaseline
import com.auraspace.app.ui.components.EmptyStatePanel
import com.auraspace.app.ui.components.ReportDetailDialog
import com.auraspace.app.ui.components.ScreenshotPreviewTarget
import com.auraspace.app.ui.components.ScreenshotViewerDialog
import com.auraspace.app.ui.components.SeverityBadge
import com.auraspace.app.ui.theme.AuraAmber
import com.auraspace.app.ui.theme.AuraCoral
import com.auraspace.app.ui.theme.AuraGreen
import androidx.compose.material3.HorizontalDivider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PluginsTab(
    profiles: List<AiProfile>,
    selectedProfileId: String?,
    autoFallbackEnabled: Boolean = true,
    connectionTests: Map<String, ConnectionTestResult> = emptyMap(),
    testingProfileIds: Set<String> = emptySet(),
    onSelectProfile: (String) -> Unit,
    onSaveProfile: (AiProfile) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onMovePriority: (String, Boolean) -> Unit = { _, _ -> },
    onTestConnection: (AiProfile, ((ConnectionTestResult) -> Unit)?) -> Unit = { _, _ -> },
    onRestoreFreePresets: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var editingProfile by remember { mutableStateOf<AiProfile?>(null) }
    var isCreatingNew by remember { mutableStateOf(false) }
    var filterMode by remember { mutableStateOf(0) } // 0 = All, 1 = Free, 2 = No Key

    val visibleProfiles = remember(profiles, filterMode) {
        when (filterMode) {
            1 -> profiles.filter { it.provider.isFreeTier }
            2 -> profiles.filter { !it.provider.requiresApiKey }
            else -> profiles
        }
    }

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxSize()
    ) {
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "AI Plug-In Hub", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text = "Built-in Gemini (free, no key), free tiers, Ollama & offline.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(
                    onClick = {
                        isCreatingNew = true
                        editingProfile = AiProfile(name = "Built-in Gemini Agent", provider = AiProvider.GEMINI_BUILTIN)
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.testTag("add_profile_button")
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("New")
                }
            }
        }

        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                FilterChip(
                    selected = filterMode == 0,
                    onClick = { filterMode = 0 },
                    label = { Text("All (${profiles.size})", style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier.testTag("plugins_filter_all")
                )
                FilterChip(
                    selected = filterMode == 1,
                    onClick = { filterMode = 1 },
                    label = { Text("Free", style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier.testTag("plugins_filter_free")
                )
                FilterChip(
                    selected = filterMode == 2,
                    onClick = { filterMode = 2 },
                    label = { Text("No Key", style = MaterialTheme.typography.labelSmall) },
                    modifier = Modifier.testTag("plugins_filter_nokey")
                )
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = onRestoreFreePresets,
                    modifier = Modifier.testTag("restore_free_presets_button")
                ) {
                    Text("Sync Free", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }

        item {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (autoFallbackEnabled) {
                        "Auto-fallback ON: retries the next ready provider top-to-bottom on HTTP 429, quota, or timeout."
                    } else {
                        "Auto-fallback OFF: enable in Engine Settings to switch providers on rate limits."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        }

        items(visibleProfiles, key = { it.id }) { profile ->
            val selected = profile.id == selectedProfileId
            val hasKey = profile.hasRequiredCredentials()
            val isBuiltinGemini = profile.provider == AiProvider.GEMINI_BUILTIN
            val testResult = connectionTests[profile.id]
            val isTesting = profile.id in testingProfileIds
            val fullIdx = profiles.indexOfFirst { it.id == profile.id }

            Surface(
                onClick = { onSelectProfile(profile.id) },
                shape = MaterialTheme.shapes.medium,
                color = if (selected) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outlineVariant
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("ai_profile_card_${profile.id}")
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.surfaceContainerHighest
                                )
                        ) {
                            Icon(
                                imageVector = when {
                                    selected -> Icons.Rounded.CheckCircle
                                    profile.provider.isLocalOnly -> Icons.Rounded.Lock
                                    else -> Icons.Rounded.Extension
                                },
                                contentDescription = null,
                                tint = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = profile.name,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${profile.provider.displayName} • ${profile.modelId}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = {
                                isCreatingNew = false
                                editingProfile = profile
                            },
                            modifier = Modifier.testTag("edit_profile_button_${profile.id}")
                        ) {
                            Icon(Icons.Outlined.Edit, contentDescription = "Edit ${profile.name}")
                        }
                        IconButton(
                            onClick = { onDeleteProfile(profile.id) },
                            modifier = Modifier.testTag("delete_profile_button_${profile.id}")
                        ) {
                            Icon(
                                Icons.Outlined.DeleteOutline,
                                contentDescription = "Delete ${profile.name}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            if (profile.provider.isLocalOnly) Icons.Rounded.Lock else Icons.Outlined.Key,
                            contentDescription = null,
                            tint = when {
                                isBuiltinGemini || hasKey -> AuraGreen
                                else -> AuraAmber
                            },
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = when {
                                isBuiltinGemini -> profile.provider.accessHint
                                profile.provider == AiProvider.OFFLINE_HEURISTIC -> profile.provider.accessHint
                                !profile.provider.requiresApiKey -> profile.provider.accessHint
                                hasKey -> if (profile.provider.isFreeTier) "Credentials encrypted" else "API key encrypted"
                                else -> profile.missingCredentialReason() ?: profile.provider.accessHint
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = when {
                                isBuiltinGemini || hasKey -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> AuraAmber
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Text(
                            text = if (profile.visionEnabled) "• Vision" else "• DOM only",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedButton(
                            onClick = { onTestConnection(profile, null) },
                            enabled = !isTesting,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.height(48.dp).testTag("test_connection_button_${profile.id}")
                        ) {
                            if (isTesting) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(if (isTesting) "Testing..." else "Test", style = MaterialTheme.typography.labelSmall)
                        }
                        if (testResult != null) {
                            Text(
                                text = testResult.message,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (testResult.ok) AuraGreen else AuraCoral,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                            )
                        } else {
                            Text(
                                text = if (profile.fallbackEnabled) "Priority #${fullIdx + 1}" else "Fallback off",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                            )
                        }
                        if (filterMode == 0 && profiles.size > 1) {
                            IconButton(
                                onClick = { onMovePriority(profile.id, true) },
                                enabled = fullIdx > 0,
                                modifier = Modifier.testTag("move_up_profile_${profile.id}")
                            ) {
                                Icon(Icons.Rounded.ArrowUpward, contentDescription = "Move ${profile.name} up")
                            }
                            IconButton(
                                onClick = { onMovePriority(profile.id, false) },
                                enabled = fullIdx in 0 until profiles.lastIndex,
                                modifier = Modifier.testTag("move_down_profile_${profile.id}")
                            ) {
                                Icon(Icons.Rounded.ArrowDownward, contentDescription = "Move ${profile.name} down")
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
    }

    editingProfile?.let { profile ->
        AiProfileEditorDialog(
            initial = profile,
            isNew = isCreatingNew,
            isTesting = profile.id in testingProfileIds,
            lastTestResult = connectionTests[profile.id],
            onTestConnection = { draft -> onTestConnection(draft, null) },
            onDismiss = { editingProfile = null },
            onSave = {
                onSaveProfile(it)
                editingProfile = null
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AiProfileEditorDialog(
    initial: AiProfile,
    isNew: Boolean,
    isTesting: Boolean,
    lastTestResult: ConnectionTestResult?,
    onTestConnection: (AiProfile) -> Unit,
    onDismiss: () -> Unit,
    onSave: (AiProfile) -> Unit
) {
    var name by remember { mutableStateOf(initial.name) }
    var provider by remember { mutableStateOf(initial.provider) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var modelId by remember { mutableStateOf(initial.modelId) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var accountId by remember { mutableStateOf(initial.accountId) }
    var persona by remember { mutableStateOf(initial.persona) }
    var visionEnabled by remember { mutableStateOf(initial.visionEnabled) }
    var fallbackEnabled by remember { mutableStateOf(initial.fallbackEnabled) }
    var showKey by remember { mutableStateOf(false) }
    var dropdownExpanded by remember { mutableStateOf(false) }

    val draftProfile = initial.copy(
        name = name.trim().ifBlank { provider.displayName },
        provider = provider,
        baseUrl = baseUrl.trim().ifBlank { provider.defaultBaseUrl },
        modelId = modelId.trim().ifBlank { provider.defaultModel },
        apiKey = apiKey.trim(),
        accountId = accountId.trim(),
        persona = persona.trim().ifBlank { AiProfile.DEFAULT_QA_PERSONA },
        visionEnabled = visionEnabled,
        fallbackEnabled = fallbackEnabled
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "New AI Plug-In" else "Edit AI Plug-In", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Profile Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("profile_name_input")
                )
                ExposedDropdownMenuBox(
                    expanded = dropdownExpanded,
                    onExpandedChange = { dropdownExpanded = it }
                ) {
                    OutlinedTextField(
                        value = provider.displayName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Provider") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownExpanded) },
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                    )
                    ExposedDropdownMenu(
                        expanded = dropdownExpanded,
                        onDismissRequest = { dropdownExpanded = false }
                    ) {
                        AiProvider.entries.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.displayName) },
                                onClick = {
                                    provider = option
                                    baseUrl = option.defaultBaseUrl
                                    modelId = option.defaultModel
                                    if (option == AiProvider.OFFLINE_HEURISTIC) visionEnabled = false
                                    dropdownExpanded = false
                                }
                            )
                        }
                    }
                }
                if (provider == AiProvider.GEMINI_BUILTIN) {
                    Text(
                        text = "Built-in Gemini requires no API key. Pick a free model:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = modelId == "gemini-3.8-flash",
                                onClick = { modelId = "gemini-3.8-flash" },
                                label = { Text("3.8 Flash", style = MaterialTheme.typography.labelSmall) }
                            )
                            FilterChip(
                                selected = modelId == "gemini-3.5-flash-lite",
                                onClick = { modelId = "gemini-3.5-flash-lite" },
                                label = { Text("3.5 Lite", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = modelId == "gemini-4-hydrogen",
                                onClick = { modelId = "gemini-4-hydrogen" },
                                label = { Text("4 Hydrogen", style = MaterialTheme.typography.labelSmall) }
                            )
                            FilterChip(
                                selected = modelId == "gemma-4",
                                onClick = { modelId = "gemma-4" },
                                label = { Text("Gemma 4", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                } else if (provider != AiProvider.OFFLINE_HEURISTIC) {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = modelId,
                        onValueChange = { modelId = it },
                        label = { Text("Model ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("profile_model_input")
                    )
                    if (provider == AiProvider.GEMINI) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = modelId == "gemini-3.8-flash",
                                onClick = { modelId = "gemini-3.8-flash" },
                                label = { Text("3.8 Flash", style = MaterialTheme.typography.labelSmall) }
                            )
                            FilterChip(
                                selected = modelId == "gemini-3.5-flash-lite",
                                onClick = { modelId = "gemini-3.5-flash-lite" },
                                label = { Text("3.5 Lite", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = modelId == "gemini-4-hydrogen",
                                onClick = { modelId = "gemini-4-hydrogen" },
                                label = { Text("4 Hydrogen", style = MaterialTheme.typography.labelSmall) }
                            )
                            FilterChip(
                                selected = modelId == "gemma-4",
                                onClick = { modelId = "gemma-4" },
                                label = { Text("Gemma 4", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                    if (provider == AiProvider.OPENROUTER_FREE || provider == AiProvider.OPENROUTER) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = modelId == "openrouter/free",
                                onClick = { modelId = "openrouter/free" },
                                label = { Text("openrouter/free", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                    if (provider == AiProvider.CLOUDFLARE_WORKERS_AI) {
                        OutlinedTextField(
                            value = accountId,
                            onValueChange = { accountId = it },
                            label = { Text("Cloudflare Account ID (encrypted)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("profile_account_id_input")
                        )
                    }
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = {
                            Text(
                                when {
                                    provider == AiProvider.CLOUDFLARE_WORKERS_AI -> "Cloudflare API Token (encrypted)"
                                    provider.requiresApiKey -> "API Key (${provider.accessHint})"
                                    else -> "API Key (optional)"
                                }
                            )
                        },
                        singleLine = true,
                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showKey = !showKey }) {
                                Icon(
                                    if (showKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = "Toggle key visibility"
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("profile_apikey_input")
                    )
                }

                OutlinedButton(
                    onClick = { onTestConnection(draftProfile) },
                    enabled = !isTesting,
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("dialog_test_connection_button")
                ) {
                    if (isTesting) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(if (isTesting) "Testing Connection..." else "Test Connection")
                }
                if (lastTestResult != null) {
                    Text(
                        text = lastTestResult.message,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (lastTestResult.ok) AuraGreen else AuraCoral
                    )
                }

                OutlinedTextField(
                    value = persona,
                    onValueChange = { persona = it },
                    label = { Text("QA / Behavior Persona") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Vision Screenshots", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Respects screenshot rate limit & change detection",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = visionEnabled, onCheckedChange = { visionEnabled = it })
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Include in Auto-Fallback", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Auto-switch here on HTTP 429 or timeout",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = fallbackEnabled, onCheckedChange = { fallbackEnabled = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(draftProfile) },
                modifier = Modifier.testTag("profile_save_button")
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

private enum class ReportsSection(val label: String) {
    REPORTS("Reports"),
    SCRIPTS("Scripts"),
    BASELINES("Visual QA")
}

@Composable
fun ReportsTab(
    reports: List<SessionReport>,
    scripts: List<ReplayScript>,
    baselines: List<VisualBaseline>,
    spaceItems: List<SpaceItem>,
    lastRegressionResult: RegressionCheckResult?,
    settings: EngineSettings,
    onSaveReportAsScript: (SessionReport) -> Unit,
    onReplayScript: (ReplayScript) -> Unit,
    onDeleteScript: (String) -> Unit,
    onCaptureBaseline: (SpaceItem) -> Unit,
    onRunRegressionCheck: (SpaceItem) -> Unit,
    onDeleteBaseline: (String) -> Unit,
    onClearReports: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val dateFormat = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
    var activeSection by remember { mutableStateOf(ReportsSection.REPORTS) }
    var selectedReport by remember { mutableStateOf<SessionReport?>(null) }
    var previewScreenshot by remember { mutableStateOf<ScreenshotPreviewTarget?>(null) }

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier.fillMaxSize()
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ReportsSection.entries.forEach { sec ->
                    FilterChip(
                        selected = sec == activeSection,
                        onClick = { activeSection = sec },
                        label = { Text(sec.label) },
                        modifier = Modifier.testTag("reports_section_${sec.name.lowercase()}")
                    )
                }
            }
        }

        when (activeSection) {
            ReportsSection.REPORTS -> {
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("${reports.size} recorded runs", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (reports.isNotEmpty()) {
                            TextButton(onClick = onClearReports, modifier = Modifier.testTag("clear_reports_button")) {
                                Text("Clear All", color = AuraCoral)
                            }
                        }
                    }
                }

                if (reports.isEmpty()) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Rounded.Assessment,
                            title = "No reports yet",
                            subtitle = "Completed runs save structured bug reports, steps, screenshots, and one-tap GitHub/Jira exports here."
                        )
                    }
                } else {
                    items(reports, key = { it.id }) { report ->
                        Surface(
                            onClick = { selectedReport = report },
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("report_summary_card_${report.id}")
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(report.targetName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${dateFormat.format(Date(report.startedAtMs))} • ${report.sandboxMode.label} • ${report.modelId}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    IconButton(
                                        onClick = { sharePlainText(context, "AuraSpace Report: ${report.targetName}", report.toMarkdown()) },
                                        modifier = Modifier.testTag("share_report_button_${report.id}")
                                    ) {
                                        Icon(Icons.Outlined.Share, contentDescription = "Share Markdown", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }

                                Text(report.outcome, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("${report.steps.size} steps", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                                    Text(
                                        "${report.bugs.size} bugs",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (report.bugs.isNotEmpty()) AuraCoral else AuraGreen
                                    )
                                    if (report.tokensSavedEstimate > 0) {
                                        Text("~${report.tokensSavedEstimate} tok saved", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }

                                report.bugs.take(3).forEach { bug ->
                                    val thumb = remember(bug.screenshotPath) {
                                        if (bug.screenshotPath.isBlank()) null
                                        else runCatching {
                                            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                            BitmapFactory.decodeFile(bug.screenshotPath, opts)?.asImageBitmap()
                                        }.getOrNull()
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (thumb != null) {
                                            Image(
                                                bitmap = thumb,
                                                contentDescription = "Tap to zoom bug evidence",
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .size(width = 36.dp, height = 52.dp)
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .clickable {
                                                        previewScreenshot = ScreenshotPreviewTarget(
                                                            path = bug.screenshotPath,
                                                            title = bug.summary,
                                                            subtitle = bug.detail,
                                                            severity = bug.severity.label
                                                        )
                                                    }
                                            )
                                        } else {
                                            Icon(Icons.Rounded.BugReport, contentDescription = null, tint = AuraCoral, modifier = Modifier.size(16.dp))
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            SeverityBadge(label = bug.severity.label, severity = bug.severity.name)
                                            Text(bug.summary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }

                                // Export & Record->Replay actions
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                    if (report.recordedActions.isNotEmpty()) {
                                        FilledTonalButton(
                                            onClick = { onSaveReportAsScript(report) },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                            modifier = Modifier.weight(1f).testTag("save_script_button_${report.id}")
                                        ) {
                                            Icon(Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Script", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            exportToGitHub(context, settings.githubRepoUrl, "QA: ${report.targetName}", report.toGitHubIssueMarkdown())
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f).testTag("export_github_button_${report.id}")
                                    ) {
                                        Text("GitHub", style = MaterialTheme.typography.labelSmall)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            exportToJira(context, settings.jiraBaseUrl, "QA: ${report.targetName}", report.toJiraMarkup())
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f).testTag("export_jira_button_${report.id}")
                                    ) {
                                        Text("Jira", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ReportsSection.SCRIPTS -> {
                if (scripts.isEmpty()) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Rounded.Code,
                            title = "No saved replay scripts",
                            subtitle = "Save any completed session from the Reports view to turn it into a fast 0-token reusable test script."
                        )
                    }
                } else {
                    items(scripts, key = { it.id }) { script ->
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(12.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(script.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${script.targetName} • ${script.actions.size} actions • 0 tokens",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(
                                    onClick = { onReplayScript(script) },
                                    modifier = Modifier.testTag("replay_script_button_${script.id}")
                                ) {
                                    Icon(Icons.Outlined.PlayArrow, contentDescription = "Replay ${script.name}", tint = MaterialTheme.colorScheme.primary)
                                }
                                IconButton(
                                    onClick = { sharePlainText(context, "${script.name}.json", script.toExportJson()) }
                                ) {
                                    Icon(Icons.Outlined.Share, contentDescription = "Export JSON", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(onClick = { onDeleteScript(script.id) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete script", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }

            ReportsSection.BASELINES -> {
                lastRegressionResult?.let { result ->
                    item {
                        val diffBmp = remember(result.diffImagePath) {
                            if (result.diffImagePath.isBlank()) null
                            else runCatching { BitmapFactory.decodeFile(result.diffImagePath)?.asImageBitmap() }.getOrNull()
                        }
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (result.exceededThreshold) AuraCoral.copy(alpha = 0.1f) else AuraGreen.copy(alpha = 0.1f),
                            border = BorderStroke(1.dp, if (result.exceededThreshold) AuraCoral else AuraGreen),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.padding(12.dp)
                            ) {
                                if (diffBmp != null) {
                                    Image(
                                        bitmap = diffBmp,
                                        contentDescription = "Tap to zoom visual regression diff",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(width = 58.dp, height = 96.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                previewScreenshot = ScreenshotPreviewTarget(
                                                    path = result.diffImagePath,
                                                    title = "${result.targetName} Diff",
                                                    subtitle = "${"%.2f".format(result.diffPercent)}% vs \"${result.baselineLabel}\"",
                                                    severity = if (result.exceededThreshold) "HIGH" else "LOW"
                                                )
                                            }
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (result.exceededThreshold) "Regression Detected" else "Visual Match OK",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (result.exceededThreshold) AuraCoral else AuraGreen
                                    )
                                    Text(
                                        text = "${result.targetName}: ${"%.2f".format(result.diffPercent)}% diff vs \"${result.baselineLabel}\"",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                }

                items(spaceItems, key = { "base_target_${it.id}" }) { target ->
                    val existing = baselines.firstOrNull { it.targetId == target.id }
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(12.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(target.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = if (existing != null) "Baseline saved (${dateFormat.format(Date(existing.createdAtMs))})" else "No baseline yet",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (existing != null) AuraGreen else AuraAmber
                                )
                            }
                            IconButton(
                                onClick = { onCaptureBaseline(target) },
                                modifier = Modifier.testTag("capture_baseline_button_${target.id}")
                            ) {
                                Icon(Icons.Outlined.CameraAlt, contentDescription = "Save baseline for ${target.name}", tint = MaterialTheme.colorScheme.onSurface)
                            }
                            if (existing != null) {
                                IconButton(
                                    onClick = { onRunRegressionCheck(target) },
                                    modifier = Modifier.testTag("compare_baseline_button_${target.id}")
                                ) {
                                    Icon(Icons.Outlined.Compare, contentDescription = "Compare with baseline", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(onClick = { onDeleteBaseline(existing.id) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete baseline", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
    }

    selectedReport?.let { report ->
        ReportDetailDialog(
            report = report,
            settings = settings,
            onDismiss = { selectedReport = null },
            onSaveScript = onSaveReportAsScript,
            onOpenScreenshot = { previewScreenshot = it }
        )
    }

    previewScreenshot?.let { target ->
        ScreenshotViewerDialog(
            target = target,
            onDismiss = { previewScreenshot = null }
        )
    }
}

private fun sharePlainText(context: android.content.Context, subject: String, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "Share Report"))
}

private fun exportToGitHub(context: android.content.Context, repoUrl: String, title: String, body: String) {
    val cleanRepo = repoUrl.trim().trimEnd('/')
    if (cleanRepo.startsWith("https://github.com/")) {
        val uri = Uri.parse("$cleanRepo/issues/new")
            .buildUpon()
            .appendQueryParameter("title", title)
            .appendQueryParameter("body", body.take(1800))
            .build()
        val browser = Intent(Intent.ACTION_VIEW, uri)
        if (runCatching { context.startActivity(browser) }.isSuccess) return
    }
    sharePlainText(context, "[GitHub Issue] $title", body)
}

private fun exportToJira(context: android.content.Context, jiraUrl: String, title: String, body: String) {
    val cleanJira = jiraUrl.trim().trimEnd('/')
    if (cleanJira.startsWith("https://")) {
        sharePlainText(context, "[Jira] $title", "$cleanJira\n\n$body")
    } else {
        sharePlainText(context, "[Jira] $title", body)
    }
}
