package com.auraspace.app.ui.components

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.auraspace.app.sandbox.ShizukuStatus
import com.auraspace.app.ui.theme.AuraGreen

@Composable
fun SetupWizardDialog(
    shizukuStatus: ShizukuStatus,
    accessibilityConnected: Boolean,
    onConnectShizuku: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    } else true

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Setup Wizard", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Website-Apps work immediately. Enable either option below to automate installed phone apps.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                WizardStepCard(
                    icon = Icons.Rounded.Memory,
                    title = "1. Shizuku (Background Display)",
                    subtitle = if (shizukuStatus.isBound) "Connected • Virtual Display active"
                    else if (shizukuStatus.isAvailable) "Shizuku running — tap Grant to bind"
                    else "Optional: installs a hidden 720×1280 background display",
                    ready = shizukuStatus.isBound,
                    actionLabel = if (shizukuStatus.isBound) "Bound" else "Grant",
                    onAction = onConnectShizuku,
                    testTag = "wizard_shizuku_button"
                )

                WizardStepCard(
                    icon = Icons.Rounded.AccessibilityNew,
                    title = "2. Accessibility (Universal)",
                    subtitle = if (accessibilityConnected) "Active • Works on all Android 11+ apps"
                    else "Zero-root fallback for screen reading & gestures",
                    ready = accessibilityConnected,
                    actionLabel = if (accessibilityConnected) "Active" else "Enable",
                    onAction = onOpenAccessibility,
                    testTag = "wizard_accessibility_button"
                )

                WizardStepCard(
                    icon = Icons.Rounded.NotificationsActive,
                    title = "3. Notifications (Background)",
                    subtitle = if (notifGranted) "Granted • Shows live progress & Stop button"
                    else "Recommended for background agent controls",
                    ready = notifGranted,
                    actionLabel = if (notifGranted) "OK" else "Settings",
                    onAction = {
                        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        } else {
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = android.net.Uri.fromParts("package", context.packageName, null)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        }
                        runCatching { context.startActivity(intent) }
                    },
                    testTag = "wizard_notifications_button"
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss, modifier = Modifier.testTag("wizard_done_button")) {
                Text("Done")
            }
        }
    )
}

@Composable
private fun WizardStepCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    ready: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    testTag: String
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(
            1.dp,
            if (ready) AuraGreen.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(12.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
                Icon(
                    imageVector = if (ready) Icons.Rounded.CheckCircle else icon,
                    contentDescription = null,
                    tint = if (ready) AuraGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(2.dp))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(
                onClick = onAction,
                enabled = !ready,
                modifier = Modifier.testTag(testTag)
            ) {
                Text(actionLabel, color = if (ready) AuraGreen else MaterialTheme.colorScheme.primary)
            }
        }
    }
}
