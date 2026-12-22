package com.tallyzero.app.feature.auth

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun TallyZeroEmblem(
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
) {
    val bgColor = MaterialTheme.colorScheme.primary
    val ringColor = MaterialTheme.colorScheme.onPrimary
    val accentLine = MaterialTheme.colorScheme.primaryContainer

    Canvas(modifier = modifier.size(size)) {
        val corner = this.size.minDimension * 0.24f
        drawRoundRect(
            color = bgColor,
            cornerRadius = CornerRadius(corner, corner),
        )
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val radius = this.size.minDimension * 0.29f
        val stroke = this.size.minDimension * 0.065f

        drawCircle(
            color = ringColor,
            radius = radius,
            center = Offset(cx, cy),
            style = Stroke(width = stroke),
        )
        // Balance horizon bar
        drawLine(
            color = accentLine,
            start = Offset(cx - radius * 0.62f, cy),
            end = Offset(cx + radius * 0.62f, cy),
            strokeWidth = stroke * 0.72f,
            cap = StrokeCap.Round,
        )
        // Ascending tally ticks
        val tickBaseY = cy - radius * 0.30f
        drawLine(
            color = ringColor,
            start = Offset(cx - radius * 0.30f, tickBaseY),
            end = Offset(cx - radius * 0.30f, tickBaseY - radius * 0.22f),
            strokeWidth = stroke * 0.62f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = ringColor,
            start = Offset(cx, tickBaseY),
            end = Offset(cx, tickBaseY - radius * 0.34f),
            strokeWidth = stroke * 0.62f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = ringColor,
            start = Offset(cx + radius * 0.30f, tickBaseY),
            end = Offset(cx + radius * 0.30f, tickBaseY - radius * 0.16f),
            strokeWidth = stroke * 0.62f,
            cap = StrokeCap.Round,
        )
        // Equilibrium dot
        drawCircle(
            color = ringColor,
            radius = stroke * 0.58f,
            center = Offset(cx, cy + radius * 0.36f),
        )
    }
}

@Composable
fun TallyZeroBrandHeader(
    subtitle: String = "Every dollar assigned a job",
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TallyZeroEmblem(size = 52.dp)
        Column {
            Text(
                text = "TallyZero",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
