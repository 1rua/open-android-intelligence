package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo

/** 连接状态可能先于后台读取更新。等待指定状态栏刷新，再验证对应文字可见。 */
internal fun ComposeContentTestRule.waitForCapabilityStatus(tag: String, text: String) {
    val status = onNodeWithTag(tag, useUnmergedTree = true)
    status.performScrollTo()
    val updated = onAllNodes(hasTestTag(tag) and hasText(text, substring = true), useUnmergedTree = true)
    waitUntil(timeoutMillis = 5_000) { updated.fetchSemanticsNodes().size == 1 }
    status.performScrollTo().assertIsDisplayed().assertTextContains(text, substring = true)
}
