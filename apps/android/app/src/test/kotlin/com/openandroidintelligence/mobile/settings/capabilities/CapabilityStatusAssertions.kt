package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo

/** 连接状态可能先于页面的异步读取更新。等待实际状态文字出现并验证其可见性。 */
internal fun ComposeContentTestRule.waitForCapabilityStatus(text: String) {
    val matches = onAllNodesWithText(text, substring = true, useUnmergedTree = true)
    waitUntil(timeoutMillis = 5_000) { matches.fetchSemanticsNodes().size == 1 }
    onNodeWithText(text, substring = true, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
}
