package com.audioshare.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.audioshare.app.audio.LinkSample
import com.audioshare.app.audio.StreamStats
import kotlin.math.roundToInt

private val StreamStats.activeRtt: Int?
    get() = if (p2p) p2pRttMs else rttMs ?: relayRttMs

@Composable
internal fun pinStats(): Boolean {
    val screen = LocalConfiguration.current
    return screen.screenHeightDp >= 560 && screen.fontScale <= 1.5f
}

@Composable
internal fun LiveStats(stats: StreamStats) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val label = when {
            stats.p2p -> "P2P 往返"
            stats.relayRttMs != null -> "中继往返"
            else -> "往返延迟"
        }
        StatPair("实时码率", if (stats.connected) "${stats.bitrateKbps.roundToInt()} kbps" else "—", Modifier.weight(1f))
        StatPair(label, stats.activeRtt?.takeIf { stats.connected }?.let { "$it ms" } ?: "—", Modifier.weight(1f))
    }
}

@Composable
internal fun LinkSummary(stats: StreamStats) {
    val points = stats.samples
    if (!stats.connected || points.isEmpty()) {
        Text(if (stats.connected) "正在采集数据…" else "开始收听后显示网络质量和延迟。")
        return
    }
    val first = points.first()
    val last = points.last()
    val lost = (last.lost - first.lost).coerceAtLeast(0)
    val total = last.received - first.received + lost
    val loss = if (total > 0) lost * 100.0 / total else null
    val seconds = ((last.timeMs - stats.startedAt) / 1000).coerceAtLeast(0)
    val duration = "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    val stalls = (last.underruns - first.underruns).coerceAtLeast(0)
    val jitter = points.map { it.jitter }.average()
    val score = loss?.let {
        (100 - it * 7 - (jitter - 4).coerceAtLeast(0.0) * 0.7 - stalls * 8.0)
            .roundToInt().coerceIn(0, 100)
    }
    val quality = when {
        score == null -> "等待音频"
        score >= 90 -> "优良"
        score >= 70 -> "良好"
        else -> "波动较大"
    }
    val hint = when {
        stats.pausedByFocus -> "其他应用占用音频，已暂停收听。"
        score == null -> "有新的音频数据后会显示评分。"
        stalls > 0 -> "近期出现播放欠载，建议适当调大场景缓冲。"
        score < 70 -> "网络波动较大，建议使用稳定的 Wi-Fi 或 USB。"
        last.buffer > last.target + 100 -> "当前缓冲高于目标，网络稳定后会逐步回落。"
        last.buffer >= 500 -> "缓冲较大，观看视频时可尝试调低场景缓冲。"
        else -> "近期未发生播放欠载。"
    }
    val estimate = stats.activeRtt?.takeIf { !stats.pausedByFocus && stats.bitrateKbps > 0 }?.let {
        it / 2 + last.buffer + stats.trackMs + stats.frameMs
    }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("收听质量 · $quality" + (score?.let { "  $it 分" } ?: ""),
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            Text(hint, style = MaterialTheme.typography.bodyMedium)
            HorizontalDivider()
            Text("连续收听  $duration", style = MaterialTheme.typography.bodySmall)
            Text("近 60 秒丢包率  " + (loss?.let { "%.2f%%".format(it) } ?: "—") +
                "    欠载  $stalls 次", style = MaterialTheme.typography.bodySmall)
            Text("当前 / 目标缓冲  ${last.buffer} / ${last.target} ms", style = MaterialTheme.typography.bodySmall)
            if (stats.p2p) {
                Text("中继信令往返  " + (stats.relayRttMs?.let { "$it ms" } ?: "—"),
                    style = MaterialTheme.typography.bodySmall)
                if (stats.p2pRttMs == null) Text("暂无 P2P 测量值，请确认电脑端已更新。",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("预估播放延迟  " + (estimate?.let { "约 $it ms" } ?: "—"), style = MaterialTheme.typography.bodySmall)
            Text("按半程往返时间、音频帧及播放队列估算，未计入蓝牙和硬件延迟。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun TrendLineChart(points: List<LinkSample>, label: String, lineColor: Color, buffer: Boolean) {
    if (points.isEmpty()) return
    val values = points.map { if (buffer) it.buffer.toFloat() else it.jitter }
    val peak = values.max()
    val limit = maxOf(10f, peak, if (buffer) points.maxOf { it.target }.toFloat() else 0f)
    val guide = MaterialTheme.colorScheme.onSurfaceVariant
    Card(shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("$label  ·  ${"%.1f".format(values.last())} ms", style = MaterialTheme.typography.titleSmall, color = lineColor)
            Text("平均 %.1f  ·  峰值 %.1f ms".format(values.average(), peak) +
                (if (buffer) "  ·  虚线为目标" else ""), style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.height(80.dp), verticalArrangement = Arrangement.SpaceBetween) {
                    Text("${limit.roundToInt()}", style = MaterialTheme.typography.labelSmall)
                    Text("0", style = MaterialTheme.typography.labelSmall)
                }
                Canvas(Modifier.weight(1f).height(80.dp)) {
                    fun y(value: Float) = 4.dp.toPx() + (1 - value / limit) * (size.height - 8.dp.toPx())
                    fun x(i: Int) = size.width * (1f - (points.last().timeMs - points[i].timeMs) / 60000f)
                    for (fraction in listOf(0f, 0.5f, 1f)) {
                        val top = y(limit * fraction)
                        drawLine(guide.copy(alpha = 0.14f), Offset(0f, top), Offset(size.width, top))
                    }
                    fun trace(target: Boolean): Path = Path().apply {
                        points.indices.forEach { i ->
                            val h = y(if (target) points[i].target.toFloat() else values[i])
                            if (i == 0 || points[i].timeMs - points[i - 1].timeMs > 3000L) moveTo(x(i), h)
                            else lineTo(x(i), h)
                        }
                    }
                    if (buffer) drawPath(trace(true), guide, style = Stroke(width = 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))))
                    drawPath(trace(false), lineColor, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
                    drawCircle(lineColor, 3.dp.toPx(), Offset(size.width, y(values.last())))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("60 秒前", style = MaterialTheme.typography.labelSmall)
                Text("现在", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
