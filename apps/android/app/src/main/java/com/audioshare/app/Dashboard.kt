package com.audioshare.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class DashboardPage { LISTEN, MIC, STATS }

@Composable
internal fun DashboardHeader(
    page: DashboardPage,
    onPage: (DashboardPage) -> Unit,
    listening: Boolean,
    microphone: Boolean,
    english: Boolean,
    settings: String,
    onSettings: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Image(
            painter = painterResource(R.drawable.ic_audioshare_brand),
            contentDescription = null,
            modifier = Modifier.size(34.dp),
        )
        Text(
            "AudioShare", modifier = Modifier.weight(1f).padding(start = 10.dp),
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        TextButton(onClick = onSettings) { Text(settings) }
    }
    Row(
        Modifier.fillMaxWidth().selectableGroup().clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceVariant).padding(4.dp),
    ) {
        DashboardPage.entries.forEach { item ->
            val selected = page == item
            val label = when (item) {
                DashboardPage.LISTEN -> if (english) "Listen" else "收听"
                DashboardPage.MIC -> if (english) "Mic" else "麦克风"
                DashboardPage.STATS -> if (english) "Stats" else "统计"
            }
            Row(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(13.dp))
                    .background(if (selected) colors.surface else Color.Transparent)
                    .selectable(selected, role = Role.Tab, onClick = { onPage(item) }),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    label, style = MaterialTheme.typography.labelLarge,
                    color = if (selected) colors.primary else colors.onSurfaceVariant,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                )
                if ((item == DashboardPage.MIC && microphone) || (item == DashboardPage.LISTEN && listening)) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.size(7.dp).background(Color(0xFF10B981), CircleShape))
                }
            }
        }
    }
}

// Decorative lines are cached separately from the live audio spectrum.
@Composable
internal fun PlaybackPanel(accent: AccentPreset, content: @Composable ColumnScope.() -> Unit) {
    val base = Color(0xFF112440)
    val tint = lerp(base, accent.secondary, 0.28f)
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(Brush.linearGradient(listOf(base, tint)))
            .drawWithCache {
                val w = size.width
                val h = size.height
                val lines = Path().apply {
                    repeat(15) { i ->
                        moveTo(0f, h * (.39f + .015f * i))
                        cubicTo(w * .37f, h * (.09f + .026f * i), w * .5f, h * (.85f - .035f * i), w, h * (.12f + .022f * i))
                    }
                }
                val stroke = Stroke(width = 0.7.dp.toPx())
                onDrawBehind { drawPath(lines, Color.White.copy(alpha = .075f), style = stroke) }
            }.padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
internal fun StatPair(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}
