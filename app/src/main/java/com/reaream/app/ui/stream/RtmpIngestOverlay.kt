package com.reaream.app.ui.stream

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.reaream.app.dji.DjiControlStatus
import com.reaream.app.dji.DjiState
import com.reaream.app.streaming.ingest.RtmpIngestStatus
import com.reaream.app.ui.settings.djiStateLabel
import kotlinx.coroutines.delay

/** One line of RTMP receive status shown in the control bar; [isError] colours it as an error. */
data class RtmpIngestStatusLine(val text: String, val isError: Boolean)

/**
 * The control-bar status line: the receive summary once data flows, or the error. Null while the
 * centre waiting panel is up, since that panel already shows the same error.
 */
fun rtmpIngestStatusLine(status: RtmpIngestStatus, videoFromRtmp: Boolean): RtmpIngestStatusLine? {
    if (showsWaitingPanel(status, videoFromRtmp)) return null
    if (status.phase == RtmpIngestStatus.Phase.RECEIVING) {
        val summary = listOfNotNull(
            "RTMP",
            status.videoDescription,
            if (status.receivedFps > 0) "${status.receivedFps}fps" else null,
            status.audioDescription,
        ).joinToString("  ")
        return RtmpIngestStatusLine(summary, isError = false)
    }
    return status.error?.let { RtmpIngestStatusLine(it, isError = true) }
}

private fun showsWaitingPanel(status: RtmpIngestStatus, videoFromRtmp: Boolean): Boolean =
    videoFromRtmp && !(status.phase == RtmpIngestStatus.Phase.RECEIVING && status.receivedFps > 0)

/** On-screen (not streamed) panel with the URL to set on the RTMP source while no video arrives. */
@Composable
fun RtmpIngestOverlay(
    status: RtmpIngestStatus,
    videoFromRtmp: Boolean,
    modifier: Modifier = Modifier,
    dji: DjiPanel? = null,
) {
    Box(modifier = modifier) {
        if (showsWaitingPanel(status, videoFromRtmp)) {
            WaitingPanel(status, dji, Modifier.align(Alignment.Center))
        }
    }
}

/** The DJI camera chosen in settings, offered in the waiting panel to have it stream (again). */
class DjiPanel(
    val cameraName: String,
    val status: DjiControlStatus,
    val onStart: () -> Unit,
)

@Composable
private fun WaitingPanel(status: RtmpIngestStatus, dji: DjiPanel?, modifier: Modifier = Modifier) {
    val title = when (status.phase) {
        RtmpIngestStatus.Phase.STOPPED -> "RTMP受信を準備しています"
        RtmpIngestStatus.Phase.WAITING -> "配信元からのRTMP配信を待っています"
        RtmpIngestStatus.Phase.CONNECTED -> "配信元が接続しました。配信開始を待っています"
        RtmpIngestStatus.Phase.RECEIVING -> "映像の受信を待っています"
        RtmpIngestStatus.Phase.ERROR -> "RTMP受信を開始できません"
    }
    Column(
        modifier = modifier
            .padding(16.dp)
            .widthIn(max = 420.dp)
            .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (status.urls.isEmpty()) {
            Text(
                "テザリング（Wi-Fiアクセスポイント）をオンにして、配信元の機器をこの端末のWi-Fiにつないでください。",
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 13.sp,
            )
        } else {
            Text("配信元のRTMP配信先に次のURLを設定:", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    status.urls.forEachIndexed { index, url ->
                        Text(
                            text = url,
                            color = if (index == 0) Color(0xFF80D8FF) else Color.White.copy(alpha = 0.7f),
                            fontSize = if (index == 0) 15.sp else 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
        status.clientAddress?.let {
            Text("接続元: $it", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
        }
        status.error?.let {
            Text(it, color = Color(0xFFFF8A80), fontSize = 12.sp)
        }
        dji?.let { DjiSection(it) }
    }
}

private const val STREAM_ARRIVAL_MS = 10_000L

@Composable
private fun DjiSection(dji: DjiPanel) {
    val state = dji.status.state
    // Streaming as far as Bluetooth knows, yet no video for a while: the camera's stream dropped.
    // Counted from the start, while the camera is still connecting, and from when video last stopped,
    // as this panel shows only without video; starting over too soon would cut either off.
    val since = dji.status.streamingSinceMs
    val videoStoppedAt = remember { SystemClock.elapsedRealtime() }
    var dropped by remember(since) { mutableStateOf(false) }
    LaunchedEffect(since) {
        if (since == null) return@LaunchedEffect
        delay((maxOf(since, videoStoppedAt) + STREAM_ARRIVAL_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        dropped = true
    }
    if (state == DjiState.IDLE || (state == DjiState.STREAMING && dropped)) {
        Button(onClick = dji.onStart) {
            Text(if (state == DjiState.IDLE) "${dji.cameraName} に配信させる" else "${dji.cameraName} に配信させ直す")
        }
    } else {
        Text("${dji.cameraName}: ${djiStateLabel(state)}", color = Color.White, fontSize = 13.sp)
        if (state == DjiState.PAIRING) {
            Text("カメラの画面でペアリングを許可してください。", color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp)
        }
    }
    dji.status.error?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 12.sp) }
}
