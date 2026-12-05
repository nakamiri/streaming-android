package com.reaream.app.ui.stream

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.reaream.app.streaming.ingest.RtmpIngestStatus

/**
 * On-screen (not streamed) status for RTMP receive mode: the URL to set on the RTMP source
 * while waiting, and a one-line summary once video is flowing.
 */
@Composable
fun RtmpIngestOverlay(
    status: RtmpIngestStatus,
    videoFromRtmp: Boolean,
    modifier: Modifier = Modifier,
) {
    val receivingVideo = status.phase == RtmpIngestStatus.Phase.RECEIVING && status.receivedFps > 0
    Box(modifier = modifier) {
        if (videoFromRtmp && !receivingVideo) {
            WaitingPanel(status, Modifier.align(Alignment.Center))
        } else if (status.phase == RtmpIngestStatus.Phase.RECEIVING) {
            val summary = listOfNotNull(
                "RTMP",
                status.videoDescription,
                if (status.receivedFps > 0) "${status.receivedFps}fps" else null,
                status.audioDescription,
            ).joinToString("  ")
            Text(
                text = summary,
                color = Color.White,
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        } else if (status.error != null) {
            Text(
                text = status.error,
                color = Color(0xFFFF8A80),
                fontSize = 12.sp,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun WaitingPanel(status: RtmpIngestStatus, modifier: Modifier = Modifier) {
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
    }
}
