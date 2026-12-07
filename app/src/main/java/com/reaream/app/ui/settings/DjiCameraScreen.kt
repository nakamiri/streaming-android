package com.reaream.app.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.reaream.app.data.model.DjiSettings
import com.reaream.app.dji.DjiChoices
import com.reaream.app.dji.DjiControlStatus
import com.reaream.app.dji.DjiDiscoveredCamera
import com.reaream.app.dji.DjiImageStabilization
import com.reaream.app.dji.DjiPermissions
import com.reaream.app.dji.DjiResolution
import com.reaream.app.dji.DjiState
import com.reaream.app.dji.DjiVideoCodec
import com.reaream.app.dji.watchJoinedWifiSsid

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DjiCameraScreen(
    dji: DjiSettings,
    status: DjiControlStatus,
    discovered: List<DjiDiscoveredCamera>,
    discovering: Boolean,
    receivesRtmp: Boolean,
    receiveUrls: List<String>,
    wifiPasswordFor: (ssid: String) -> String,
    onUpdate: ((DjiSettings) -> DjiSettings) -> Unit,
    onStartDiscovery: () -> String?,
    onStopDiscovery: () -> Unit,
    onStart: (rtmpUrl: String, wifiSsid: String, wifiPassword: String) -> Unit,
    onStop: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var permissionMessage by remember { mutableStateOf<String?>(null) }
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.values.all { it }) {
            permissionMessage = null
            afterPermission?.invoke()
        } else {
            permissionMessage = "カメラを探して操作するには、付近のデバイスへのアクセスを許可してください。"
        }
        afterPermission = null
    }
    val withPermission: (() -> Unit) -> Unit = { action ->
        if (DjiPermissions.granted(context)) {
            action()
        } else {
            afterPermission = action
            permissionLauncher.launch(DjiPermissions.required())
        }
    }
    DisposableEffect(Unit) { onDispose { onStopDiscovery() } }

    var ssid by rememberSaveable { mutableStateOf(dji.wifiSsid) }
    // Saveable so that a typed password outlives a dark-mode switch or the process being killed.
    var wifiPassword by rememberSaveable { mutableStateOf(wifiPasswordFor(ssid)) }
    // False once the user types: a typed password is never replaced by a saved one.
    var passwordFromSaved by rememberSaveable { mutableStateOf(true) }
    // Another network brings its own saved password, typed or picked; one without leaves the field empty.
    LaunchedEffect(ssid) {
        if (passwordFromSaved) wifiPassword = wifiPasswordFor(ssid)
    }
    var joinedSsid by remember { mutableStateOf<String?>(null) }
    DisposableEffect(context) {
        val stop = watchJoinedWifiSsid(context) { joinedSsid = it }
        onDispose { stop() }
    }
    val latestDji by rememberUpdatedState(dji)
    val commitSsid = {
        // Read from the state itself: a chip sets it and commits before the next composition.
        val typed = ssid
        if (typed != latestDji.wifiSsid) onUpdate { it.copy(wifiSsid = typed) }
    }
    val latestCommit by rememberUpdatedState(commitSsid)
    DisposableEffect(Unit) { onDispose { latestCommit() } }
    var selectedUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val url = selectedUrl?.takeIf { it in receiveUrls }
        ?: dji.lastRtmpUrl?.takeIf { it in receiveUrls }
        ?: receiveUrls.firstOrNull()
    val active = status.state != DjiState.IDLE

    val startBlocker = when {
        !receivesRtmp -> "Settings > Camera の Video Source を RTMP Receive にしてください。"
        dji.deviceAddress == null -> "下の「カメラを探す」から操作するカメラを選んでください。"
        ssid.isEmpty() || wifiPassword.isEmpty() -> "カメラがつなぐ Wi-Fi のネットワーク名とパスワードを入れてください。"
        url == null -> "受信 URL がありません。テザリングをオンにするか、Wi-Fi につないでください。"
        else -> null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("DJI カメラ") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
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
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                "DJI のアクションカメラに Bluetooth で指示して、この端末の RTMP 受信へ配信させます。" +
                    "カメラはここで指定した Wi-Fi につなぎます。",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            StatusSection(
                status = status,
                startBlocker = startBlocker,
                onStart = { url?.let { u -> withPermission { onStart(u, ssid, wifiPassword) } } },
                onStop = onStop,
            )
            permissionMessage?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            HorizontalDivider()

            SectionTitle("送り先")
            if (receiveUrls.isEmpty()) {
                Text(
                    if (receivesRtmp) "受信 URL がありません。" else "RTMP Receive にすると受信 URL が出ます。",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            receiveUrls.forEach { candidate ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = candidate == url,
                            enabled = !active,
                            role = Role.RadioButton,
                            onClick = { selectedUrl = candidate },
                        )
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    RadioButton(selected = candidate == url, onClick = null, enabled = !active)
                    Text(candidate, modifier = Modifier.padding(start = 8.dp))
                }
            }
            HorizontalDivider()

            CameraSection(
                dji = dji,
                discovered = discovered,
                discovering = discovering,
                enabled = !active,
                onFind = {
                    withPermission {
                        permissionMessage = onStartDiscovery()
                    }
                },
                onStopFinding = onStopDiscovery,
                onPick = { camera ->
                    onStopDiscovery()
                    onUpdate { d ->
                        d.copy(deviceAddress = camera.address, deviceName = camera.name, model = camera.model)
                    }
                },
            )
            HorizontalDivider()

            WifiSection(
                ssid = ssid,
                wifiPassword = wifiPassword,
                candidates = (listOfNotNull(joinedSsid) + dji.recentWifiSsids).distinct(),
                joinedSsid = joinedSsid,
                onSsidChange = { ssid = it },
                onSsidDone = commitSsid,
                onPickSsid = {
                    // Picking a network is a fresh choice: it brings that network's password, if any.
                    passwordFromSaved = true
                    ssid = it
                    commitSsid()
                },
                onWifiPasswordChange = {
                    wifiPassword = it
                    passwordFromSaved = false
                },
            )
            HorizontalDivider()

            VideoSection(dji, onUpdate)
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun StatusSection(
    status: DjiControlStatus,
    startBlocker: String?,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val busy = status.state != DjiState.IDLE && status.state != DjiState.STREAMING
            if (busy) CircularProgressIndicator(modifier = Modifier.padding(2.dp))
            Column {
                Text(djiStateLabel(status.state), style = MaterialTheme.typography.titleMedium)
                status.batteryPercentage?.let { Text("カメラのバッテリー $it%") }
            }
        }
        if (status.state == DjiState.PAIRING) {
            Text("はじめてつなぐときは、カメラの画面に出る確認でペアリングを許可してください。")
        }
        status.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (status.state == DjiState.IDLE) {
            startBlocker?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Button(onClick = onStart, enabled = startBlocker == null) { Text("カメラの配信を開始") }
        } else {
            OutlinedButton(onClick = onStop, enabled = status.state != DjiState.STOPPING_STREAM) {
                Text("カメラの配信を停止")
            }
        }
    }
}

fun djiStateLabel(state: DjiState): String = when (state) {
    DjiState.IDLE -> "停止中"
    DjiState.DISCOVERING -> "カメラを探しています"
    DjiState.CONNECTING -> "カメラに接続しています"
    DjiState.CHECKING_IF_PAIRED -> "ペアリングを確かめています"
    DjiState.PAIRING -> "カメラでの許可を待っています"
    DjiState.CLEANING_UP, DjiState.PREPARING_STREAM -> "配信の準備をしています"
    DjiState.SETTING_UP_WIFI -> "カメラを Wi-Fi につないでいます"
    DjiState.WIFI_SETUP_FAILED -> "Wi-Fi につながりませんでした"
    DjiState.CONFIGURING -> "カメラを設定しています"
    DjiState.STARTING_STREAM -> "配信を始めています"
    DjiState.STREAMING -> "カメラが配信しています"
    DjiState.STOPPING_STREAM -> "停止しています"
}

@Composable
private fun CameraSection(
    dji: DjiSettings,
    discovered: List<DjiDiscoveredCamera>,
    discovering: Boolean,
    enabled: Boolean,
    onFind: () -> Unit,
    onStopFinding: () -> Unit,
    onPick: (DjiDiscoveredCamera) -> Unit,
) {
    SectionTitle("カメラ")
    ListItem(
        headlineContent = {
            Text(if (dji.deviceAddress == null) "未選択" else dji.model.displayName)
        },
        supportingContent = dji.deviceName?.let { name -> { Text(name) } },
        trailingContent = {
            if (discovering) {
                OutlinedButton(onClick = onStopFinding) { Text("探すのをやめる") }
            } else {
                OutlinedButton(onClick = onFind, enabled = enabled) { Text("カメラを探す") }
            }
        },
    )
    if (discovering && discovered.isEmpty()) {
        Text(
            "カメラの電源を入れて近くに置いてください。",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    discovered.forEach { camera ->
        ListItem(
            headlineContent = { Text(camera.model.displayName) },
            supportingContent = { Text(camera.name ?: camera.address) },
            trailingContent = {
                if (camera.address == dji.deviceAddress) Text("選択中", color = MaterialTheme.colorScheme.primary)
            },
            modifier = Modifier.clickable(enabled = enabled) { onPick(camera) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WifiSection(
    ssid: String,
    wifiPassword: String,
    candidates: List<String>,
    joinedSsid: String?,
    onSsidChange: (String) -> Unit,
    onSsidDone: () -> Unit,
    onPickSsid: (String) -> Unit,
    onWifiPasswordChange: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var ssidFocused by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }

    SectionTitle("カメラがつなぐ Wi-Fi")
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Text(
            "この端末のテザリングで受けるなら、テザリングのネットワーク名とパスワードを入れます。" +
                "テザリングの名前はアプリから読めないので、一度配信できた名前を次から候補に出します。",
        )
        if (candidates.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                candidates.forEach { candidate ->
                    FilterChip(
                        selected = candidate == ssid,
                        onClick = { onPickSsid(candidate) },
                        label = { Text(if (candidate == joinedSsid) "$candidate（接続中）" else candidate) },
                    )
                }
            }
        }
        OutlinedTextField(
            value = ssid,
            onValueChange = onSsidChange,
            label = { Text("ネットワーク名（SSID）") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { state ->
                    if (ssidFocused && !state.isFocused) onSsidDone()
                    ssidFocused = state.isFocused
                },
        )
        OutlinedTextField(
            value = wifiPassword,
            onValueChange = onWifiPasswordChange,
            label = { Text("パスワード") },
            singleLine = true,
            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(
                        if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (showPassword) "パスワードを隠す" else "パスワードを表示",
                    )
                }
            },
            supportingText = { Text("配信を開始したときに、この端末の中に暗号化して保存します。") },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VideoSection(dji: DjiSettings, onUpdate: ((DjiSettings) -> DjiSettings) -> Unit) {
    SectionTitle("カメラの映像")
    Text(
        "変更は次にカメラの配信を開始したときに使われます。",
        modifier = Modifier.padding(horizontal = 16.dp),
    )
    ChoiceRow("解像度", DjiResolution.entries, dji.resolution, { it.displayName }) {
        onUpdate { d -> d.copy(resolution = it) }
    }
    val autoMbps = DjiChoices.autoBitrateKbps(dji.resolution) / 1000
    val bitrates: List<Int?> = listOf(null) + DjiChoices.bitratesKbps
    val bitrateLabel: (Int?) -> String = { if (it == null) "自動（$autoMbps Mbps）" else "${it / 1000} Mbps" }
    ChoiceRow("ビットレート", bitrates, dji.bitrateKbps, bitrateLabel) {
        onUpdate { d -> d.copy(bitrateKbps = it) }
    }
    if (dji.model.hasFps) {
        ChoiceRow("フレームレート", DjiChoices.fpsValues, dji.fps, { "$it fps" }) { onUpdate { d -> d.copy(fps = it) } }
    }
    if (dji.model.hasVideoCodec) {
        ChoiceRow("コーデック", DjiVideoCodec.entries, dji.videoCodec, { it.displayName }) {
            onUpdate { d -> d.copy(videoCodec = it) }
        }
    }
    if (dji.model.hasImageStabilization) {
        ChoiceRow("手ブレ補正", DjiImageStabilization.entries, dji.imageStabilization, { it.displayName }) {
            onUpdate { d -> d.copy(imageStabilization = it) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChoiceRow(
    title: String,
    choices: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                choices.forEach { choice ->
                    FilterChip(
                        selected = choice == selected,
                        onClick = { onSelect(choice) },
                        label = { Text(label(choice)) },
                    )
                }
            }
        },
    )
}
