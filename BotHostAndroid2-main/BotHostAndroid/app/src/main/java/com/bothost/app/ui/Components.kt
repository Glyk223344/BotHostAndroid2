package com.bothost.app.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bothost.app.model.BotStatus
import com.bothost.app.ui.theme.BotColors
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.sin

fun statusLabel(status: BotStatus): String = when (status) {
    BotStatus.STOPPED -> "Остановлен"
    BotStatus.INSTALLING -> "Установка пакетов"
    BotStatus.RUNNING -> "Работает"
    BotStatus.RESTARTING -> "Перезапуск"
    BotStatus.STOPPING -> "Останавливается"
    BotStatus.ERROR -> "Ошибка"
}

fun statusColor(status: BotStatus): Color = when (status) {
    BotStatus.RUNNING -> BotColors.AccentEmerald
    BotStatus.ERROR -> BotColors.DangerCoral
    BotStatus.INSTALLING, BotStatus.RESTARTING, BotStatus.STOPPING -> BotColors.AccentAmber
    BotStatus.STOPPED -> BotColors.TextMuted
}

fun formatDuration(ms: Long): String {
    val s = (if (ms < 0) 0 else ms) / 1000
    val d = s / 86_400
    val h = s % 86_400 / 3_600
    val m = s % 3_600 / 60
    return when {
        d > 0 -> "${d}д ${h}ч ${m}м"
        h > 0 -> "${h}ч ${m}м"
        m > 0 -> "${m}м ${s % 60}с"
        else -> "${s}с"
    }
}

fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes Б"
    bytes < 1024 * 1024 -> "%.1f КБ".format(bytes / 1024.0)
    else -> "%.1f МБ".format(bytes / 1024.0 / 1024.0)
}

fun logLineColor(line: String): Color {
    val l = line.lowercase()
    return when {
        "traceback" in l || "error" in l || "exception" in l || "ошибка" in l || "✗" in l || "critical" in l -> BotColors.LogError
        "warn" in l || "подсказка" in l || "перезапуск" in l || "остановка" in l -> BotColors.LogWarn
        "] запуск" in l || "] бот " in l || "] .env" in l || "зависимост" in l || "] проверка" in l -> BotColors.LogSystem
        else -> BotColors.LogDefault
    }
}

@Composable
fun CyberCoreEmblem(modifier: Modifier = Modifier, size: Dp = 44.dp, active: Boolean = true) {
    val pulseTransition = rememberInfiniteTransition(label = "corePulse")
    val glowAlpha by pulseTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glowAlpha"
    )
    val primary = if (active) BotColors.AccentEmerald else BotColors.TextMuted
    val secondary = if (active) BotColors.AccentSky else BotColors.BorderGlow

    Canvas(modifier = modifier.size(size)) {
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val rOuter = this.size.minDimension * 0.44f
        val rInner = this.size.minDimension * 0.28f
        val rCore = this.size.minDimension * 0.13f

        fun hexPath(radius: Float): Path {
            val p = Path()
            for (i in 0 until 6) {
                val angle = Math.toRadians((60.0 * i) - 30.0)
                val x = cx + (radius * cos(angle)).toFloat()
                val y = cy + (radius * sin(angle)).toFloat()
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            p.close()
            return p
        }

        if (active) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primary.copy(alpha = glowAlpha * 0.28f), Color.Transparent),
                    center = Offset(cx, cy),
                    radius = this.size.minDimension * 0.52f
                ),
                radius = this.size.minDimension * 0.52f,
                center = Offset(cx, cy)
            )
        }

        drawPath(
            path = hexPath(rOuter),
            color = primary.copy(alpha = 0.85f),
            style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round)
        )
        drawPath(
            path = hexPath(rInner),
            color = secondary.copy(alpha = 0.75f),
            style = Stroke(width = 1.5.dp.toPx(), join = StrokeJoin.Round)
        )
        drawPath(
            path = hexPath(rCore),
            color = primary
        )

        for (i in 0 until 6) {
            val angle = Math.toRadians((60.0 * i) - 30.0)
            val x1 = cx + (rInner * cos(angle)).toFloat()
            val y1 = cy + (rInner * sin(angle)).toFloat()
            val x2 = cx + (rOuter * cos(angle)).toFloat()
            val y2 = cy + (rOuter * sin(angle)).toFloat()
            drawLine(
                color = if (i % 2 == 0) primary else secondary,
                start = Offset(x1, y1),
                end = Offset(x2, y2),
                strokeWidth = 1.5.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
fun StatusPill(status: BotStatus, modifier: Modifier = Modifier) {
    val color = statusColor(status)
    val isLive = status == BotStatus.RUNNING || status == BotStatus.INSTALLING || status == BotStatus.RESTARTING
    val pulseTransition = rememberInfiniteTransition(label = "statusDot")
    val dotScale by pulseTransition.animateFloat(
        initialValue = 0.75f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "dotScale"
    )

    Surface(
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        shape = RoundedCornerShape(999.dp),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(if (isLive) (6 * dotScale).dp else 6.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Text(
                text = statusLabel(status),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = color
            )
        }
    }
}

@Composable
fun UptimeText(startedAt: Long, modifier: Modifier = Modifier, color: Color = BotColors.AccentEmerald) {
    val now by produceState(initialValue = System.currentTimeMillis(), startedAt) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1000)
        }
    }
    Text(
        text = "⏱ ${formatDuration(now - startedAt)}",
        fontSize = 12.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        color = color,
        modifier = modifier
    )
}

@Composable
fun MetricChip(label: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Surface(
        color = BotColors.BgElevatedDark,
        border = BorderStroke(1.dp, BotColors.BorderSubtle),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(label, fontSize = 11.sp, color = BotColors.TextMuted)
            Spacer(Modifier.height(2.dp))
            Text(value, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold, color = accent, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    borderColor: Color = BotColors.BorderSubtle,
    containerColor: Color = BotColors.SurfaceCard,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}
