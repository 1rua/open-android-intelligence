package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.Loadable
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
class CodexCommandMenuTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `技能读取失败时只提示技能入口，斜杠仍可点选`() {
        val query = mutableStateOf("$")
        val chosen = mutableListOf<String>()
        val catalog = AgentCommandCatalog(CatalogVersion("test"), listOf(AgentCommand("/status", "", remoteAction = true)),
            skillAvailability = SkillAvailability.FAILED, skillFailure = "AUTH_REQUIRED")
        compose.setContent {
            MaterialTheme { CommandAutocompletePopup(Loadable.Ready(catalog), query.value, { chosen.add(it) }) }
        }
        compose.onNodeWithText("AUTH_REQUIRED", substring = true).assertIsDisplayed()
        compose.runOnIdle { query.value = "/" }
        compose.onNodeWithTag("chat-command-item:/status").assertIsDisplayed().performClick()
        assertEquals(listOf("/status"), chosen)
    }
}
