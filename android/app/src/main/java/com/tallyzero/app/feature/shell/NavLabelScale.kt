package com.tallyzero.app.feature.shell

/**
 * One step of the bottom-navigation label size ladder.
 * Steps are listed from largest (most readable) to smallest.
 */
data class NavLabelStep(val fontSizeSp: Float, val letterSpacingSp: Float)

/** Candidate label styles, descending from the full 12sp size used on wide screens. */
val NavLabelScaleSteps: List<NavLabelStep> = listOf(
    NavLabelStep(12f, 0.2f),
    NavLabelStep(11.5f, 0.1f),
    NavLabelStep(11f, 0f),
    NavLabelStep(10.5f, -0.1f),
    NavLabelStep(10f, -0.2f),
    NavLabelStep(9.5f, -0.2f),
    NavLabelStep(9f, -0.2f),
)

/** Total horizontal breathing room (dp) kept free inside each tab slot (about 3dp per side). */
const val NAV_LABEL_BREATHING_ROOM_DP: Float = 6f

/**
 * Width available to one tab label: an equal share of the bar minus the breathing room.
 */
fun availableTabWidthPx(
    barWidthPx: Float,
    tabCount: Int,
    breathingRoomPx: Float,
): Float {
    if (tabCount <= 0) return 0f
    return (barWidthPx / tabCount) - breathingRoomPx
}

/**
 * Index of the first (largest) candidate whose measured width fits in [availableWidthPx].
 * Falls back to the last (smallest) candidate if none fit.
 */
fun selectLargestFittingIndex(
    measuredWidthsPx: List<Float>,
    availableWidthPx: Float,
): Int {
    require(measuredWidthsPx.isNotEmpty()) { "measuredWidthsPx must not be empty" }
    val index = measuredWidthsPx.indexOfFirst { it <= availableWidthPx }
    return if (index >= 0) index else measuredWidthsPx.lastIndex
}
