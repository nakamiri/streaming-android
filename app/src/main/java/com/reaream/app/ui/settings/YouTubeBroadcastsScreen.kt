package com.reaream.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.reaream.app.data.YouTubeAccount
import com.reaream.app.data.YouTubeApiClient.BroadcastInfo
import com.reaream.app.data.broadcastStatusLabel
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.YouTubePrivacy
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The signed-in account's live, upcoming and ended broadcasts, held by [list].
 * [inUseBroadcastId] is the broadcast this app is streaming to; [startPending] is true while a start is being set up.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YouTubeBroadcastsScreen(
    list: BroadcastList,
    account: YouTubeAccount?,
    /** The stream whose quality and start settings a new broadcast takes. */
    template: StreamConfig,
    inUseBroadcastId: String?,
    startPending: Boolean,
    onBack: () -> Unit,
    onBroadcastEnded: (String) -> Unit,
    onBroadcastDeleted: (String) -> Unit,
) {
    val state by list.state.collectAsState()
    val scope = rememberCoroutineScope()
    // An operation that failed while the screen was away still shows its message on return.
    LaunchedEffect(list) { if (account != null) list.refresh(keepActionError = true) }

    var creating by remember { mutableStateOf(false) }
    var privacyTarget by remember { mutableStateOf<BroadcastInfo?>(null) }
    var endTarget by remember { mutableStateOf<BroadcastInfo?>(null) }
    var deleteTarget by remember { mutableStateOf<BroadcastInfo?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("YouTube 配信枠") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    val idle = !state.loading && !state.loadingMore && state.busyId == null
                    IconButton(onClick = { creating = true }, enabled = account != null && idle) {
                        Icon(Icons.Filled.Add, contentDescription = "配信枠を作成")
                    }
                    IconButton(onClick = { scope.launch { list.refresh() } }, enabled = account != null && idle) {
                        Icon(Icons.Filled.Refresh, contentDescription = "再読み込み")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            if (account == null) {
                Note("YouTube アカウントが未連携です。Streams でアカウント連携のストリームを追加すると、配信枠を確認できます。")
                return@Column
            }
            if (state.loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            state.loadError?.let { Note("一覧を取得できませんでした: $it", error = true) }
            state.actionError?.let { Note("操作に失敗しました: $it", error = true) }
            if (state.busyId == BroadcastList.CREATING) Note("配信枠を作成しています…")
            if (startPending) Note("配信の開始処理中は、配信枠の終了と削除はできません。")

            @Composable
            fun Section(title: String, broadcasts: List<BroadcastInfo>, empty: String) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                if (broadcasts.isEmpty() && !state.loading) Note(empty)
                broadcasts.forEach { broadcast ->
                    val inUse = broadcast.id == inUseBroadcastId
                    BroadcastRow(
                        broadcast = broadcast,
                        inUse = inUse,
                        busy = state.busyId == broadcast.id,
                        actionsEnabled = state.busyId == null && !state.loading && !state.loadingMore,
                        canEndOrDelete = !inUse && !startPending,
                        onChangePrivacy = { privacyTarget = broadcast },
                        onEnd = { endTarget = broadcast },
                        onDelete = { deleteTarget = broadcast },
                    )
                }
            }

            Section("ライブ配信中", state.live, "ライブ配信中の枠はありません。")
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Section("配信予定", state.upcoming, "配信予定の枠はありません。")
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Section("終了済み", state.completed, "終了済みの配信はありません。")
            if (state.completedNextPage != null) {
                TextButton(
                    onClick = { scope.launch { list.loadMoreCompleted() } },
                    enabled = !state.loadingMore && !state.loading && state.busyId == null,
                    modifier = Modifier.padding(horizontal = 8.dp),
                ) {
                    Text(if (state.loadingMore) "読み込み中…" else "さらに読み込む")
                }
            }
        }
    }

    if (creating) {
        NewBroadcastDialog(
            template = template,
            onDismiss = { creating = false },
            onCreate = { new ->
                creating = false
                scope.launch { withContext(NonCancellable) { list.create(new) } }
            },
        )
    }
    privacyTarget?.let { target ->
        PrivacyDialog(
            broadcast = target,
            onDismiss = { privacyTarget = null },
            onConfirm = { privacy ->
                privacyTarget = null
                scope.launch { withContext(NonCancellable) { list.setPrivacy(target.id, privacy) } }
            },
        )
    }
    endTarget?.let { target ->
        ConfirmDialog(
            title = "配信を終了しますか？",
            text = "「${target.title}」を終了します。終了した配信枠では配信を再開できません。",
            confirm = "配信を終了",
            onDismiss = { endTarget = null },
            onConfirm = {
                endTarget = null
                // Leaving the screen must not drop the app's update after YouTube already ended it.
                scope.launch { withContext(NonCancellable) { if (list.end(target.id)) onBroadcastEnded(target.id) } }
            },
        )
    }
    deleteTarget?.let { target ->
        ConfirmDialog(
            title = "配信枠を削除しますか？",
            text = "「${target.title}」を YouTube から削除します。配信のアーカイブ動画も一緒に消えることがあります。元に戻せません。",
            confirm = "削除",
            onDismiss = { deleteTarget = null },
            onConfirm = {
                deleteTarget = null
                scope.launch { withContext(NonCancellable) { if (list.delete(target.id)) onBroadcastDeleted(target.id) } }
            },
        )
    }
}

@Composable
private fun Note(text: String, error: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun BroadcastRow(
    broadcast: BroadcastInfo,
    inUse: Boolean,
    busy: Boolean,
    actionsEnabled: Boolean,
    canEndOrDelete: Boolean,
    onChangePrivacy: () -> Unit,
    onEnd: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    var menuOpen by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(broadcast.title) },
        supportingContent = {
            Column {
                Text(listOfNotNull(broadcastStatusLabel(broadcast.status), broadcast.privacyLabel).joinToString(" · "))
                broadcastTimeLabel(broadcast)?.let { Text(it) }
                if (inUse) Text("このアプリで配信中", color = MaterialTheme.colorScheme.primary)
            }
        },
        trailingContent = {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                Box {
                    IconButton(onClick = { menuOpen = true }, enabled = actionsEnabled) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "${broadcast.title} の操作")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("視聴 URL をコピー") },
                            onClick = {
                                menuOpen = false
                                context.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(
                                    android.content.ClipData.newPlainText("YouTube URL", "https://youtube.com/watch?v=${broadcast.id}"),
                                )
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("公開設定を変更") },
                            onClick = { menuOpen = false; onChangePrivacy() },
                        )
                        if (broadcast.status == "live") {
                            DropdownMenuItem(
                                text = { Text("配信を終了") },
                                enabled = canEndOrDelete,
                                onClick = { menuOpen = false; onEnd() },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("削除") },
                            enabled = canEndOrDelete,
                            onClick = { menuOpen = false; onDelete() },
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun PrivacyDialog(broadcast: BroadcastInfo, onDismiss: () -> Unit, onConfirm: (YouTubePrivacy) -> Unit) {
    val current = YouTubePrivacy.entries.firstOrNull { it.apiValue == broadcast.privacy }
    var selected by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("公開設定を変更") },
        text = {
            Column {
                Text("「${broadcast.title}」を視聴できる範囲を選びます。")
                YouTubePrivacy.entries.forEach { privacy ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = selected == privacy, role = Role.RadioButton, onClick = { selected = privacy })
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected == privacy, onClick = null)
                        Text(privacy.displayName, modifier = Modifier.padding(start = 12.dp))
                    }
                }
                if (selected == YouTubePrivacy.PUBLIC && current != YouTubePrivacy.PUBLIC) {
                    Text(
                        "「公開」にすると、誰でも検索して視聴できます。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { selected?.let(onConfirm) }, enabled = selected != null && selected != current) {
                Text("変更")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
private fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirm, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}
