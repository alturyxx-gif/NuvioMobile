package com.nuvio.app.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** One line of the playback stats overlay. [warn] marks something likely wrong. */
data class PlaybackStatLine(
    val label: String,
    val value: String,
    val warn: Boolean = false,
)

private val StatsTextStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp)
private val WarnColor = Color(0xFFFFB74D)

/**
 * Live decoder/HDR/frame stats drawn over the video, refreshed every second. Draw-only: it
 * takes no touches, so the player controls underneath keep working.
 */
@Composable
fun PlaybackStatsOverlay(
    controller: PlayerEngineController?,
    modifier: Modifier = Modifier,
) {
    var lines by remember { mutableStateOf<List<PlaybackStatLine>>(emptyList()) }
    LaunchedEffect(controller) {
        while (true) {
            lines = runCatching { controller?.getPlaybackStats() }.getOrNull().orEmpty()
            delay(1_000)
        }
    }
    if (lines.isEmpty()) return
    Column(
        modifier = modifier
            .widthIn(max = 460.dp)
            .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        lines.forEach { line ->
            Row {
                Text(
                    text = line.label.padEnd(11),
                    style = StatsTextStyle,
                    color = Color.White.copy(alpha = 0.65f),
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = line.value,
                    style = StatsTextStyle,
                    color = if (line.warn) WarnColor else Color.White,
                )
            }
        }
    }
}
