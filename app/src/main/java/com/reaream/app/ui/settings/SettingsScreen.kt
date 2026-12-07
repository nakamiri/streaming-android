package com.reaream.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.reaream.app.ui.Screen

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigate: (Screen) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        modifier = modifier,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            SettingsSection("Streaming") {
                SettingsItem(
                    icon = Icons.Filled.Videocam,
                    title = "Streams",
                    subtitle = "Configure stream destinations",
                    onClick = { onNavigate(Screen.StreamSettings) },
                )
                SettingsItem(
                    icon = Icons.Filled.LiveTv,
                    title = "YouTube 配信枠",
                    subtitle = "配信中・配信予定・終了済みの確認と操作",
                    onClick = { onNavigate(Screen.YouTubeBroadcasts) },
                )
            }

            SettingsSection("Media") {
                SettingsItem(
                    icon = Icons.Filled.CameraAlt,
                    title = "Camera",
                    subtitle = "Camera selection, zoom, stabilization",
                    onClick = { onNavigate(Screen.CameraSettings) },
                )
                SettingsItem(
                    icon = Icons.Filled.Mic,
                    title = "Audio",
                    subtitle = "Microphone and audio settings",
                    onClick = { onNavigate(Screen.AudioSettings) },
                )
                SettingsItem(
                    icon = Icons.Filled.Bluetooth,
                    title = "DJI カメラ",
                    subtitle = "Osmo Action などに Bluetooth で RTMP 配信を指示",
                    onClick = { onNavigate(Screen.DjiCamera) },
                )
            }

            SettingsSection("Interface") {
                SettingsItem(
                    icon = Icons.Filled.Visibility,
                    title = "Display",
                    subtitle = "Overlay and HUD settings",
                    onClick = { onNavigate(Screen.DisplaySettings) },
                )
                SettingsItem(
                    icon = Icons.Filled.Forum,
                    title = "Chat",
                    subtitle = "Chat integration settings",
                    onClick = { onNavigate(Screen.ChatSettings) },
                )
                SettingsItem(
                    icon = Icons.Filled.Widgets,
                    title = "Widgets",
                    subtitle = "Clock, location overlays on stream",
                    onClick = { onNavigate(Screen.WidgetSettings) },
                )
            }

            SettingsSection("About") {
                SettingsItem(
                    icon = Icons.Filled.Description,
                    title = "オープンソースライセンス",
                    subtitle = "このアプリに取り込んだコードのライセンス",
                    onClick = { onNavigate(Screen.Licenses) },
                )
            }
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        content()
        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    }
}

@Composable
private fun SettingsItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        trailingContent = {
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
