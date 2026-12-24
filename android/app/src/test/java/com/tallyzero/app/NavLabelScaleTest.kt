package com.tallyzero.app

import android.graphics.Paint
import android.graphics.Typeface
import com.tallyzero.app.feature.shell.NAV_LABEL_BREATHING_ROOM_DP
import com.tallyzero.app.feature.shell.NavLabelScaleSteps
import com.tallyzero.app.feature.shell.availableTabWidthPx
import com.tallyzero.app.feature.shell.selectLargestFittingIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NavLabelScaleTest {

    private val tabs = 5

    /** Measures "Transactions" in Roboto Medium (sans-serif-medium) for each ladder step, in px. */
    private fun measureLadder(density: Float, fontScale: Float = 1f): List<Float> =
        NavLabelScaleSteps.map { step ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                textSize = step.fontSizeSp * density * fontScale
                letterSpacing = step.letterSpacingSp / step.fontSizeSp // em units
            }
            paint.measureText("Transactions")
        }

    private fun pick(screenWidthDp: Float, density: Float = 3f, fontScale: Float = 1f): Int {
        val barPx = screenWidthDp * density
        val available = availableTabWidthPx(barPx, tabs, NAV_LABEL_BREATHING_ROOM_DP * density)
        return selectLargestFittingIndex(measureLadder(density, fontScale), available)
    }

    @Test
    fun ladder_isDescendingAndStartsAtFullSize() {
        assertEquals(12f, NavLabelScaleSteps.first().fontSizeSp)
        NavLabelScaleSteps.zipWithNext().forEach { (a, b) ->
            assertTrue("${a.fontSizeSp} should be larger than ${b.fontSizeSp}", a.fontSizeSp > b.fontSizeSp)
        }
    }

    @Test
    fun wideScreens_keepFull12spLabel() {
        // Pixel-class widths
        for (w in listOf(412f, 427f, 448f)) {
            val i = pick(w)
            assertEquals("width $w dp", 12f, NavLabelScaleSteps[i].fontSizeSp)
        }
    }

    @Test
    fun narrowScreen_stepsDownButStaysReadable() {
        // Galaxy S23+ class width (360dp): should step down, but not all the way to 10sp or below.
        val i = pick(360f)
        val size = NavLabelScaleSteps[i].fontSizeSp
        assertTrue("expected a step below 12sp, got $size", size < 12f)
        assertTrue("expected at least 10.5sp, got $size", size >= 10.5f)
        // The chosen size must actually fit.
        val density = 3f
        val available = availableTabWidthPx(360f * density, tabs, NAV_LABEL_BREATHING_ROOM_DP * density)
        assertTrue(measureLadder(density)[i] <= available)
    }

    @Test
    fun selectionIsMonotonicWithWidth() {
        var prev = Int.MAX_VALUE
        for (w in 320..480 step 4) {
            val i = pick(w.toFloat())
            assertTrue("wider screens never pick smaller labels (w=$w)", i <= prev)
            prev = i
        }
    }

    @Test
    fun largeFontScale_stepsDown() {
        val normal = pick(412f, fontScale = 1f)
        val large = pick(412f, fontScale = 1.3f)
        assertTrue(large > normal)
    }

    @Test
    fun fallsBackToSmallestWhenNothingFits() {
        assertEquals(2, selectLargestFittingIndex(listOf(100f, 90f, 80f), 10f))
    }

    @Test
    fun exactFitCountsAsFitting() {
        assertEquals(1, selectLargestFittingIndex(listOf(100f, 90f, 80f), 90f))
    }

    @Test
    fun availableWidth_subtractsBreathingRoom() {
        assertEquals(412f / 5f - 6f, availableTabWidthPx(412f, 5, 6f), 0.001f)
        assertEquals(0f, availableTabWidthPx(412f, 0, 6f), 0f)
    }
}
