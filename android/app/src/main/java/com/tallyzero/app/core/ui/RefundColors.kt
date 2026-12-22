package com.tallyzero.app.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

private val RefundTealLight = Color(0xFF0D9488)
private val RefundTealDark = Color(0xFF5EEAD4)

/**
 * Teal accent used for refund amounts and the "Refund" badge, so money coming back
 * to an expense or savings item reads as an inflow distinct from ordinary income.
 */
@Composable
fun refundTealColor(): Color {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f || isSystemInDarkTheme()
    return if (dark) RefundTealDark else RefundTealLight
}
