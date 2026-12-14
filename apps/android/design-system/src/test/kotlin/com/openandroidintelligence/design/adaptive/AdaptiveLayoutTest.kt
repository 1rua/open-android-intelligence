package com.openandroidintelligence.design.adaptive

import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass
import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveLayoutTest {
    private val largeWindow = WindowAdaptiveInfo(WindowSizeClass(1600, 900), Posture())

    @Test
    fun hostWidthSelectsAllFiveSizeClassesAndSwitchesPanesAt840Dp() {
        val cases = listOf(
            Triple(599, 0, 1),
            Triple(600, 600, 1),
            Triple(839, 600, 1),
            Triple(840, 840, 2),
            Triple(1199, 840, 2),
            Triple(1200, 1200, 3),
            Triple(1599, 1200, 3),
            Triple(1600, 1600, 3),
        )
        for ((width, lowerBound, panes) in cases) {
            val layout = calculateAdaptiveLayout(largeWindow, width.dp, 700.dp)
            assertEquals(lowerBound, layout.windowInfo.windowSizeClass.minWidthDp)
            assertEquals(panes, layout.directive.maxHorizontalPartitions)
            assertEquals(panes > 1, layout.supportsSideBySide)
        }
    }

    @Test
    fun unboundedAxisInheritsWindowClassWithoutOverridingTheMeasuredAxis() {
        val window = WindowAdaptiveInfo(WindowSizeClass(840, 480), Posture())
        val fallback = calculateAdaptiveLayout(window, Dp.Unspecified, Dp.Infinity)
        assertEquals(window, fallback.windowInfo)
        val narrow = calculateAdaptiveLayout(window, 839.dp, Dp.Infinity)
        assertEquals(1, narrow.directive.maxHorizontalPartitions)
        assertEquals(1, narrow.directive.maxVerticalPartitions)
        val tall = calculateAdaptiveLayout(window, 839.dp, 900.dp)
        assertEquals(2, tall.directive.maxVerticalPartitions)
    }

    @Test
    fun constrainedHostKeepsSeparatingHingeInWindowCoordinatesAndTabletopPosture() {
        val separating = Rect(420f, 0f, 434f, 900f)
        val hinges = listOf(
            HingeInfo(separating, isFlat = false, isVertical = true, isSeparating = true, isOccluding = true),
            HingeInfo(Rect(100f, 0f, 100f, 900f), true, true, false, false),
            HingeInfo(Rect(0f, 450f, 840f, 450f), false, false, true, false),
        )
        val posture = Posture(isTabletop = true, hingeList = hinges)
        val window = WindowAdaptiveInfo(largeWindow.windowSizeClass, posture)
        val layout = calculateAdaptiveLayout(window, 840.dp, 700.dp)
        assertEquals(2, layout.directive.maxHorizontalPartitions)
        assertEquals(2, layout.directive.maxVerticalPartitions)
        assertEquals(listOf(separating), layout.directive.excludedBounds)
        assertEquals(posture, layout.windowInfo.windowPosture)
    }
}
