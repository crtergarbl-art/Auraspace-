package com.auraspace.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.auraspace.app.data.VaultStats
import com.auraspace.app.model.EngineSettings
import com.auraspace.app.ui.theme.AuraCoral
import kotlin.math.roundToInt

@Composable
fun EngineSettingsDialog(
    initial: EngineSettings,
    vaultStats: VaultStats,
    mcpToken: String = "",
    onDismiss: () -> Unit,
    onSave: (EngineSettings) -> Unit,
    onPurgeNow: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var maxShotsPerMin by remember { mutableIntStateOf(initial.maxScreenshotsPerMinute) }
    var retentionMin by remember { mutableIntStateOf(initial.screenshotRetentionMinutes) }
    var changeDetection by remember { mutableStateOf(initial.changeDetectionEnabled) }
    var changeThreshold by remember { mutableFloatStateOf(initial.changeThresholdPercent) }
    var autoRecovery by remember { mutableStateOf(initial.autoRecoveryEnabled) }
    var regressionThreshold by remember { mutableFloatStateOf(initial.visualRegressionThresholdPercent) }
    var localOfflineOnly by remember { mutableStateOf(initial.localOfflineOnly) }
    var autoFallback by remember { mutableStateOf(initial.autoFallbackEnabled) }
    var maxTokenBudget by remember { mutableIntStateOf(initial.maxTokenBudgetPerSession) }
    var maxCostBudget by remember { mutableFloatStateOf(initial.maxCostBudgetUsd) }
    var githubRepoUrl by remember { mutableStateOf(initial.githubRepoUrl) }
    var jiraBaseUrl by remember { mutableStateOf(initial.jiraBaseUrl) }
    var mcpBridgeEnabled by remember { mutableStateOf(initial.mcpBridgeEnabled) }
    var mcpPortText by remember { mutableStateOf(initial.mcpPort.toString()) }
    var mcpTokenCopied by remember { mutableStateOf(false) }

    val retentionOptions = listOf(30 to "30m", 60 to "1h", 120 to "2h", 360 to "6h", 1440 to "24h")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("Engine & Screenshot Policy", style = MaterialTheme.typography.titleLarge)
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(12.dp)
                    ) {
                        Text(
                            text = "SCREENSHOT VAULT",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${vaultStats.savedCount} stored (${vaultStats.diskUsageKb} KB) • ${vaultStats.usedThisMinute}/${vaultStats.maxPerMinute} used this min",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "Skipped ${vaultStats.totalSkippedUnchanged} unchanged / ${vaultStats.totalSkippedRateLimit} rate-limited (~${vaultStats.estimatedTokensSaved} tokens saved)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        OutlinedButton(
                            onClick = onPurgeNow,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AuraCoral),
                            border = BorderStroke(1.dp, AuraCoral.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth().testTag("purge_screenshots_button")
                        ) {
                            Text("Delete All Screenshots Now")
                        }
                    }
                }

                // Rate limit slider (default 1 / min)
                Column {
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Max Screenshots / Min", style = MaterialTheme.typography.titleSmall)
                        Text("$maxShotsPerMin / min", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = maxShotsPerMin.toFloat(),
                        onValueChange = { maxShotsPerMin = it.roundToInt().coerceIn(1, 20) },
                        valueRange = 1f..20f,
                        steps = 18,
                        modifier = Modifier.testTag("max_shots_slider")
                    )
                    Text(
                        text = "AI cannot take more than $maxShotsPerMin screenshot(s) per 60 seconds. Default is 1/min.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Auto-delete retention presets (default 2 hours = 120m)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Auto-Delete Screenshots", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (retentionMin >= 60) "${retentionMin / 60}h" else "${retentionMin}m",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        retentionOptions.forEach { (mins, label) ->
                            FilterChip(
                                selected = retentionMin == mins,
                                onClick = { retentionMin = mins },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                SettingSwitchRow(
                    title = "Change Detection",
                    subtitle = "Only send screenshot when screen changes",
                    checked = changeDetection,
                    onCheckedChange = { changeDetection = it },
                    testTag = "change_detection_switch"
                )
                if (changeDetection) {
                    Column {
                        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            Text("Min Screen Change", style = MaterialTheme.typography.bodySmall)
                            Text("${"%.1f".format(changeThreshold)}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        Slider(
                            value = changeThreshold,
                            onValueChange = { changeThreshold = it },
                            valueRange = 0.5f..15f
                        )
                    }
                }

                SettingSwitchRow(
                    title = "Auto Failure Recovery",
                    subtitle = "Retry with scroll/back when actions fail",
                    checked = autoRecovery,
                    onCheckedChange = { autoRecovery = it },
                    testTag = "auto_recovery_switch"
                )

                Column {
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Visual Regression Threshold", style = MaterialTheme.typography.bodySmall)
                        Text("${"%.1f".format(regressionThreshold)}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = regressionThreshold,
                        onValueChange = { regressionThreshold = it },
                        valueRange = 1f..25f
                    )
                }

                SettingSwitchRow(
                    title = "Auto-Fallback on 429 / Timeout",
                    subtitle = "Switch automatically to next free provider in priority order",
                    checked = autoFallback,
                    onCheckedChange = { autoFallback = it },
                    testTag = "auto_fallback_switch"
                )

                SettingSwitchRow(
                    title = "Local / Offline Privacy Mode",
                    subtitle = "Block cloud APIs; allow Ollama & on-device only",
                    checked = localOfflineOnly,
                    onCheckedChange = { localOfflineOnly = it },
                    testTag = "offline_only_switch"
                )

                Column {
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Session Token Budget", style = MaterialTheme.typography.bodySmall)
                        Text("${maxTokenBudget / 1000}k tok", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = maxTokenBudget.toFloat(),
                        onValueChange = { maxTokenBudget = (it / 5000f).roundToInt() * 5000 },
                        valueRange = 5000f..200000f
                    )
                }

                Column {
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Session Cost Limit", style = MaterialTheme.typography.bodySmall)
                        Text("$${"%.2f".format(maxCostBudget)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = maxCostBudget,
                        onValueChange = { maxCostBudget = (it * 20f).roundToInt() / 20f },
                        valueRange = 0.05f..5.0f
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                OutlinedTextField(
                    value = githubRepoUrl,
                    onValueChange = { githubRepoUrl = it },
                    label = { Text("GitHub Repo URL (optional)") },
                    placeholder = { Text("https://github.com/owner/repo") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = jiraBaseUrl,
                    onValueChange = { jiraBaseUrl = it },
                    label = { Text("Jira Base URL (optional)") },
                    placeholder = { Text("https://company.atlassian.net") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                SettingSwitchRow(
                    title = "MCP Local Bridge (127.0.0.1)",
                    subtitle = "Expose AuraSpace tools & registry via JSON-RPC HTTP with bearer auth",
                    checked = mcpBridgeEnabled,
                    onCheckedChange = { mcpBridgeEnabled = it },
                    testTag = "mcp_bridge_switch"
                )
                if (mcpBridgeEnabled) {
                    OutlinedTextField(
                        value = mcpPortText,
                        onValueChange = { input ->
                            mcpPortText = input.filter { it.isDigit() }.take(5)
                        },
                        label = { Text("MCP Loopback Port") },
                        placeholder = { Text("38471") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("mcp_port_input")
                    )
                    if (mcpToken.isNotBlank()) {
                        val maskedToken = if (mcpToken.length > 10) {
                            "${mcpToken.take(4)}••••${mcpToken.takeLast(4)}"
                        } else {
                            "••••••••"
                        }
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Endpoint: http://127.0.0.1:${mcpPortText.toIntOrNull()?.coerceIn(1024, 65535) ?: initial.mcpPort}/mcp",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "Bearer Token: $maskedToken",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                                        cm?.setPrimaryClip(
                                            android.content.ClipData.newPlainText("AuraSpace MCP Token", mcpToken)
                                        )
                                        mcpTokenCopied = true
                                    },
                                    modifier = Modifier.testTag("copy_mcp_token_button")
                                ) {
                                    Text(if (mcpTokenCopied) "Copied" else "Copy")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val parsedPort = mcpPortText.toIntOrNull()?.coerceIn(1024, 65535) ?: initial.mcpPort
                    onSave(
                        EngineSettings(
                            maxScreenshotsPerMinute = maxShotsPerMin,
                            screenshotRetentionMinutes = retentionMin,
                            changeDetectionEnabled = changeDetection,
                            changeThresholdPercent = changeThreshold,
                            autoRecoveryEnabled = autoRecovery,
                            maxRecoveryRetries = initial.maxRecoveryRetries,
                            visualRegressionThresholdPercent = regressionThreshold,
                            localOfflineOnly = localOfflineOnly,
                            autoFallbackEnabled = autoFallback,
                            maxTokenBudgetPerSession = maxTokenBudget,
                            maxCostBudgetUsd = maxCostBudget,
                            githubRepoUrl = githubRepoUrl.trim(),
                            jiraBaseUrl = jiraBaseUrl.trim(),
                            mcpBridgeEnabled = mcpBridgeEnabled,
                            mcpPort = parsedPort
                        )
                    )
                },
                modifier = Modifier.testTag("save_engine_settings_button")
            ) {
                Text("Apply")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
