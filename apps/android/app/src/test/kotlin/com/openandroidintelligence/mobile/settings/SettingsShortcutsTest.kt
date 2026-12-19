package com.openandroidintelligence.mobile.settings

import org.junit.Assert.*
import org.junit.Test

class SettingsShortcutsTest {
    @Test fun nestedSameDepthShortcutsRestoreEachOriginWithoutAddingActivePages() {
        var history = SettingsShortcutHistory().open("capability-a", "screen")
        history = history.open("screen", "capability-b")
        assertEquals("screen", history.sourceFor("capability-b"))
        history = history.pop()
        assertEquals("capability-a", history.sourceFor("screen"))
        history = history.pop()
        assertTrue(history.sources.isEmpty())
        assertTrue(history.targets.isEmpty())
    }

    @Test fun openingThePreviousOriginCollapsesTheReturnCycle() {
        val history = SettingsShortcutHistory().open("screen", "capability").open("capability", "screen")
        assertTrue(history.sources.isEmpty())
        assertNull(history.sourceFor("screen"))
    }
}
