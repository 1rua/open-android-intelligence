package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.state.Loadable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CommandAutocompleteTest {

    @get:Rule
    val compose = createComposeRule()

    private val remoteCommands = listOf(
        AgentCommand("/deploy", "Deploy to the selected environment", "[environment]"),
        AgentCommand("/status", "Report the Agent status"),
        AgentCommand("\$tdd", "Run test-driven workflow"),
        AgentCommand("\$review", "Review current changes"),
    )

    private fun ready(commands: List<AgentCommand> = remoteCommands) = Loadable.Ready(
        AgentCommandCatalog(CatalogVersion("remote-v1"), commands),
    )

    @Test
    fun prefixMatchingUsesOnlyRemoteCommandsAndIsCaseInsensitive() {
        assertEquals(listOf("/deploy", "/status"), filterCommands(remoteCommands, "/").map { it.command })
        assertEquals(listOf("/deploy"), filterCommands(remoteCommands, "/DEP").map { it.command })
        assertEquals(listOf("/status"), filterCommands(remoteCommands, "/status argument").map { it.command })
        assertTrue(filterCommands(remoteCommands, "deploy").isEmpty())
        assertTrue(filterCommands(remoteCommands, "/models").isEmpty())
    }

    @Test
    fun readyCatalogRendersRemoteCommandDetailsAndSelection() {
        var selectedCommand: String? = null
        compose.setContent {
            MaterialTheme {
                CommandAutocompletePopup(
                    catalogState = ready(),
                    query = "/dep",
                    onSelect = { selectedCommand = it },
                )
            }
        }

        val item = compose.onNodeWithText("/deploy").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        item.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        item.performTouchInput { down(center); cancel() }
        compose.runOnIdle { assertEquals(null, selectedCommand) }
        compose.onNodeWithText("[environment]").assertIsDisplayed()
        compose.onNodeWithText("Deploy to the selected environment").assertIsDisplayed()
        compose.onNodeWithText("/models").assertDoesNotExist()
        compose.onNodeWithText("/deploy").performClick()
        assertEquals("/deploy", selectedCommand)
    }

    @Test
    fun idleLoadingAndEmptyStatesDoNotInventCommands() {
        val catalogState = mutableStateOf<Loadable<AgentCommandCatalog>>(Loadable.Idle)
        compose.setContent {
            MaterialTheme {
                CommandAutocompletePopup(catalogState = catalogState.value, query = "/", onSelect = {})
            }
        }
        listOf(
            Loadable.Idle to "尚未加载 Agent 命令目录",
            Loadable.Loading to "正在加载 Agent 命令目录…",
            Loadable.Empty to "Agent 尚未提供可用命令，回车可原样发送",
        ).forEach { (state, expectedText) ->
            compose.runOnIdle { catalogState.value = state }
            compose.onNodeWithText(expectedText).assertIsDisplayed()
            compose.onNodeWithText("/models").assertDoesNotExist()
        }
    }

    @Test fun `空目录可主动刷新而不需要删掉斜杠重输`() {
        var retries = 0
        compose.setContent {
            MaterialTheme {
                CommandAutocompletePopup(Loadable.Empty, "/", {}, onRetry = { retries++ })
            }
        }
        compose.onNodeWithText("重试").performClick()
        assertEquals(1, retries)
    }

    @Test
    fun failedCatalogShowsFailureAndRetryButtonCallsCallback() {
        var retries = 0
        compose.setContent {
            MaterialTheme {
                CommandAutocompletePopup(
                    catalogState = Loadable.Failed("OFFLINE_GATEWAY"),
                    query = "/unknown",
                    onSelect = {},
                    onRetry = { retries += 1 },
                )
            }
        }

        compose.onNodeWithText("无法加载 Agent 命令目录（OFFLINE_GATEWAY）").assertIsDisplayed()
        compose.onNodeWithText("重试").assertIsDisplayed().performClick()
        assertEquals(1, retries)
        compose.onNodeWithText("/models").assertDoesNotExist()
    }

    @Test
    fun emptyReadyCatalogAndUnmatchedCommandExplainThatRawInputCanBeSent() {
        compose.setContent {
            MaterialTheme {
                CommandAutocompletePopup(catalogState = ready(emptyList()), query = "/custom", onSelect = {})
            }
        }

        compose.onNodeWithText("Agent 目录中没有匹配命令，回车可原样发送").assertIsDisplayed()
    }

    @Test
    fun commandMenuWiresItsRetryHandlerToPopup() {
        var retries = 0
        compose.setContent {
            MaterialTheme {
                CommandMenu(
                    catalogState = Loadable.Failed("OFFLINE_GATEWAY"),
                    query = "/",
                    onSelect = {},
                    onRetry = { retries += 1 },
                )
            }
        }

        compose.onNodeWithText("重试").performClick()
        assertEquals(1, retries)
    }

    @Test
    fun 只有技能时允许补查斜杠列表但输错已有命令不提示重试() {
        var retries = 0
        val catalog = mutableStateOf(ready(remoteCommands.takeLast(2)))
        val query = mutableStateOf("/")
        compose.setContent {
            MaterialTheme { CommandMenu(catalog.value, query.value, {}, { retries++ }) }
        }
        compose.onNodeWithText("重试").assertIsDisplayed().performClick()
        assertEquals(1, retries)
        compose.runOnIdle { query.value = "\$" }
        compose.onNodeWithText("\$tdd").assertIsDisplayed()
        compose.onNodeWithText("重试").assertDoesNotExist()
        compose.runOnIdle { catalog.value = ready(); query.value = "/absent" }
        compose.onNodeWithText("重试").assertDoesNotExist()
    }

    @Test
    fun nonSlashQueryDoesNotShowPopup() {
        compose.setContent {
            MaterialTheme {
                CommandAutocompletePopup(catalogState = ready(), query = "hello", onSelect = {})
            }
        }

        compose.onNodeWithText("/deploy").assertDoesNotExist()
        compose.onNodeWithText("尚未加载 Agent 命令目录").assertDoesNotExist()
    }

    @Test
    fun filterCommandsSeparatesSlashAndSkillTriggersAndIgnoresMidWordDollar() {
        assertEquals(ActiveCommandToken(CommandTriggerKind.SKILL, "\$td", 0, 3), activeCommandToken("\$td"))
        assertEquals(ActiveCommandToken(CommandTriggerKind.SKILL, "\$td", 4, 7), activeCommandToken("帮我用 \$td"))
        assertEquals(ActiveCommandToken(CommandTriggerKind.SKILL, "\$td", 6, 9), activeCommandToken("/plan \$td"))
        assertEquals(ActiveCommandToken(CommandTriggerKind.SLASH, "/status", 0, 7), activeCommandToken("/status argument"))
        assertEquals(null, activeCommandToken("price\$100"))
        assertEquals(null, activeCommandToken("\$tdd 帮我修 bug"))
        assertTrue(hasActiveCommandQuery("帮我用 \$t"))
        assertTrue(!hasActiveCommandQuery("price\$100"))

        assertEquals(listOf("\$tdd", "\$review"), filterCommands(remoteCommands, "\$").map { it.command })
        assertEquals(listOf("\$tdd"), filterCommands(remoteCommands, "帮我用 \$TD").map { it.command })
        assertEquals(listOf("\$tdd"), filterCommands(remoteCommands, "/plan \$td").map { it.command })
        assertEquals(listOf("/deploy", "/status"), filterCommands(remoteCommands, "/").map { it.command })
        assertEquals(listOf("/status"), filterCommands(remoteCommands, "/status argument").map { it.command })
        assertEquals(listOf("/status"), filterCommands(remoteCommands, "/status \$tdd ").map { it.command })
        assertTrue(filterCommands(remoteCommands, "price\$100").isEmpty())
        assertTrue(filterCommands(remoteCommands, "\$tdd 帮我修 bug").isEmpty())
    }

    @Test
    fun shouldResetCommandDismissalTracksTriggerSwitchAndBackspacing() {
        assertTrue(shouldResetCommandDismissal("/plan", "/plan \$t"))
        assertTrue(shouldResetCommandDismissal("/plan \$t", "/plan "))
        assertTrue(shouldResetCommandDismissal("/pla", "/pl"))
        assertTrue(shouldResetCommandDismissal("帮我用 \$tdd", "帮我用 \$tdd "))
        assertTrue(shouldResetCommandDismissal("hello", "\$"))
        assertTrue(!shouldResetCommandDismissal("/pl", "/pla"))
        assertTrue(!shouldResetCommandDismissal("帮我用 \$t", "帮我用 \$td"))
    }

    @Test
    fun skillPopupRendersDollarCommandRetainsPrefixAndReopensAfterSlashDismiss() {
        val query = mutableStateOf("帮我用 \$td")
        var selected: String? = null
        compose.setContent {
            MaterialTheme {
                CommandAutocompletePopup(
                    catalogState = ready(),
                    query = query.value,
                    onSelect = { selected = it },
                )
            }
        }

        compose.onNodeWithText("\$tdd").assertIsDisplayed().performClick()
        assertEquals("\$tdd", selected)

        compose.runOnIdle { query.value = "price\$100" }
        compose.onNodeWithText("\$tdd").assertDoesNotExist()

        compose.runOnIdle { query.value = "\$tdd 帮我修 bug" }
        compose.onNodeWithText("\$tdd").assertDoesNotExist()

        // 从斜杠命令切换到尾部技能触发词时，即使之前被本地关闭也应重新显示。
        compose.runOnIdle { query.value = "/deploy" }
        compose.onNodeWithText("/deploy").assertIsDisplayed().performClick()
        compose.runOnIdle { query.value = "/deploy \$t" }
        compose.onNodeWithText("\$tdd").assertIsDisplayed()
    }
}
