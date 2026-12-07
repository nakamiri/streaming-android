package com.reaream.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.reaream.app.data.model.ChatSettings
import com.reaream.app.ui.Screen

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatSettingsScreen(
    chat: ChatSettings,
    onBack: () -> Unit,
    onUpdate: (ChatSettings) -> Unit,
) {
    // Not keyed on chat: saving the switch would otherwise reset text typed but not yet saved.
    var twitchChannel by remember { mutableStateOf(chat.twitchChannelName) }
    var youtubeVideoId by remember { mutableStateOf(chat.youtubeVideoId) }
    var fontSize by remember { mutableStateOf(chat.fontSize.toString()) }
    // Kept here too: the save on back would otherwise write the value from before a switch change not yet saved.
    var enabled by remember { mutableStateOf(chat.enabled) }
    val edited = {
        chat.copy(
            enabled = enabled,
            twitchChannelName = twitchChannel.trim(),
            youtubeVideoId = youtubeVideoId.trim(),
            fontSize = (fontSize.toIntOrNull() ?: 14).coerceIn(8, 48),
        )
    }
    val saveAndBack = {
        onUpdate(edited())
        onBack()
    }
    BackHandler(onBack = saveAndBack)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Chat") },
                navigationIcon = {
                    IconButton(onClick = saveAndBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SwitchItem(
                title = "Enable Chat",
                subtitle = "Show chat overlay during streaming",
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    onUpdate(edited())
                },
            )

            Text("Twitch", style = MaterialTheme.typography.titleMedium)

            OutlinedTextField(
                value = twitchChannel,
                onValueChange = { twitchChannel = it },
                label = { Text("Channel Name") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            HorizontalDivider()

            Text("YouTube", style = MaterialTheme.typography.titleMedium)

            OutlinedTextField(
                value = youtubeVideoId,
                onValueChange = { youtubeVideoId = it },
                label = { Text("Video ID") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            HorizontalDivider()

            OutlinedTextField(
                value = fontSize,
                onValueChange = { fontSize = it },
                label = { Text("Font Size") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
