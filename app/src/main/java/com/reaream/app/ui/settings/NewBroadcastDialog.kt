package com.reaream.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.reaream.app.data.NewBroadcast
import com.reaream.app.data.model.Resolution
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.YouTubeLatency
import com.reaream.app.data.model.YouTubePrivacy
import com.reaream.app.data.youtubeResolution
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** [template] gives the quality and the initial settings: the stream the broadcast is meant for. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewBroadcastDialog(
    template: StreamConfig,
    onDismiss: () -> Unit,
    onCreate: (NewBroadcast) -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    now: () -> Instant = Instant::now,
) {
    var title by remember { mutableStateOf(template.youtubeBroadcastTitle.ifBlank { "Live Stream" }) }
    var privacy by remember { mutableStateOf(template.youtubePrivacy) }
    var description by remember { mutableStateOf("") }
    val titleProblem = youtubeTextProblem(title.trim(), maxChars = TITLE_MAX_CHARS)
    val descriptionProblem = youtubeTextProblem(description.trim(), maxBytes = DESCRIPTION_MAX_BYTES)
    // YouTube takes no ultra-low latency above 1080p.
    val ultraLowAllowed = template.resolution != Resolution.UHD_4K
    var latency by remember {
        mutableStateOf(template.youtubeLatency.takeIf { ultraLowAllowed || it != YouTubeLatency.ULTRA_LOW } ?: YouTubeLatency.LOW)
    }
    var autoStart by remember { mutableStateOf(template.youtubeAutoStart) }
    var autoStop by remember { mutableStateOf(template.youtubeAutoStop) }
    var dvr by remember { mutableStateOf(true) }
    var embed by remember { mutableStateOf(true) }
    var madeForKids by remember { mutableStateOf(false) }
    var scheduled by remember { mutableStateOf<Instant?>(null) }
    var pickingDate by remember { mutableStateOf(false) }
    var pickedDate by remember { mutableStateOf<LocalDate?>(null) }
    var schedulePassed by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配信枠を作成") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                // Checked rather than cut while typing, so text being composed by an input method is left alone.
                OutlinedTextField(
                    value = title,
                    // A pasted line break would make the title span lines on YouTube.
                    onValueChange = { title = it.replace('\n', ' ') },
                    label = { Text("タイトル") },
                    singleLine = true,
                    isError = titleProblem != null,
                    supportingText = titleProblem?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("説明（任意）") },
                    isError = descriptionProblem != null,
                    supportingText = descriptionProblem?.let { { Text(it) } },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                Text("公開設定", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
                YouTubePrivacy.entries.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = privacy == option, role = Role.RadioButton, onClick = { privacy = option })
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = privacy == option, onClick = null)
                        Text(option.displayName, modifier = Modifier.padding(start = 12.dp))
                    }
                }
                if (privacy == YouTubePrivacy.PUBLIC) {
                    Text(
                        "「公開」にすると、誰でも検索して視聴できます。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text("開始予定", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        scheduled?.let { SCHEDULE.format(it.atZone(zone)) } ?: "今すぐ",
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { pickingDate = true }) { Text("日時を指定") }
                    if (scheduled != null) TextButton(onClick = { scheduled = null; schedulePassed = false }) { Text("今すぐ") }
                }
                if (schedulePassed) {
                    Text("開始予定の時刻を過ぎました。指定し直してください。", color = MaterialTheme.colorScheme.error)
                }
                Text("配信遅延", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
                YouTubeLatency.entries.forEach { option ->
                    val enabled = ultraLowAllowed || option != YouTubeLatency.ULTRA_LOW
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = latency == option,
                                enabled = enabled,
                                role = Role.RadioButton,
                                onClick = { latency = option },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = latency == option, onClick = null, enabled = enabled)
                        Column(modifier = Modifier.padding(start = 12.dp)) {
                            Text(option.displayName)
                            Text(
                                if (enabled) option.description else "4K では選べません",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                SettingSwitch("自動スタート", "接続後に配信を自動で開始する", autoStart) { autoStart = it }
                SettingSwitch("自動ストップ", "接続が切れたら配信を自動で終了する", autoStop) { autoStop = it }
                SettingSwitch("DVR", "視聴者が配信中に一時停止・巻き戻しできる", dvr) { dvr = it }
                SettingSwitch("埋め込みを許可", "ほかのサイトに配信を埋め込める", embed) { embed = it }
                SettingSwitch("子ども向け", "作成後は変更できません。コメントなど一部の機能が使えなくなります", madeForKids) { madeForKids = it }
                Text(
                    "画質 ${template.resolution.displayName} / ${template.fps}fps（ストリーム「${template.name}」の設定）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    // The dialog may stay open past the chosen time.
                    if (scheduled?.isAfter(now()) == false) {
                        schedulePassed = true
                        return@TextButton
                    }
                    onCreate(
                        NewBroadcast(
                            title = title.trim(),
                            privacy = privacy,
                            scheduledStart = scheduled,
                            resolution = youtubeResolution(template.resolution),
                            fps = template.fps,
                            latency = latency.apiValue,
                            autoStart = autoStart,
                            autoStop = autoStop,
                            description = description.trim(),
                            enableDvr = dvr,
                            enableEmbed = embed,
                            madeForKids = madeForKids,
                        ),
                    )
                },
                enabled = title.isNotBlank() && titleProblem == null && descriptionProblem == null,
            ) { Text("作成") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )

    if (pickingDate) {
        val today = now().atZone(zone).toLocalDate()
        val dateState = rememberDatePickerState(
            initialSelectedDateMillis = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                // The date picker works in UTC days.
                override fun isSelectableDate(utcTimeMillis: Long) =
                    !Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate().isBefore(today)
            },
        )
        DatePickerDialog(
            onDismissRequest = { pickingDate = false },
            confirmButton = {
                TextButton(onClick = {
                    pickingDate = false
                    pickedDate = dateState.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
                }) { Text("次へ") }
            },
            dismissButton = { TextButton(onClick = { pickingDate = false }) { Text("キャンセル") } },
        ) { DatePicker(state = dateState) }
    }

    pickedDate?.let { date ->
        // Late in the day the next hour falls on tomorrow; the last minute of the picked day is the nearest choice.
        val next = now().atZone(zone).plusHours(1)
        val nextHourFits = !date.isBefore(next.toLocalDate())
        val timeState = rememberTimePickerState(
            initialHour = if (nextHourFits) next.hour else 23,
            initialMinute = if (nextHourFits) 0 else 59,
            is24Hour = true,
        )
        var past by remember(date) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { pickedDate = null },
            title = { Text("開始時刻") },
            text = {
                Column {
                    TimePicker(state = timeState)
                    if (past) Text("過ぎた時刻は指定できません。", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val at = date.atTime(LocalTime.of(timeState.hour, timeState.minute)).atZone(zone).toInstant()
                    // A time already past would be refused by YouTube or start the schedule at once.
                    if (at.isAfter(now())) {
                        scheduled = at
                        schedulePassed = false
                        pickedDate = null
                    } else {
                        past = true
                    }
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { pickedDate = null }) { Text("キャンセル") } },
        )
    }
}

@Composable
private fun SettingSwitch(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

private const val TITLE_MAX_CHARS = 100
private const val DESCRIPTION_MAX_BYTES = 5000

/** Why YouTube would refuse [text], or null: angle brackets, or more than [maxChars] characters or [maxBytes] UTF-8 bytes. */
internal fun youtubeTextProblem(text: String, maxChars: Int = Int.MAX_VALUE, maxBytes: Int = Int.MAX_VALUE): String? = when {
    '<' in text || '>' in text -> "< と > は使えません"
    text.codePointCount(0, text.length) > maxChars -> "${maxChars} 文字までです"
    text.toByteArray(Charsets.UTF_8).size > maxBytes -> "長すぎます（日本語でおよそ ${maxBytes / 3} 文字まで）"
    else -> null
}

private val SCHEDULE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")
