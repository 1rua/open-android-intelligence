package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.AgentQuestionState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
class AgentQuestionCardViewTest {
    @get:Rule val compose = createComposeRule()

    // 同一原生调用可能在迟答阶段更新问卷，切换敏感标记时不能复用原输入。
    @Test fun `同题敏感性变更只清除该题的旧草稿且不能误发`() {
        val secret = AgentQuestionItem("token", "验证信息", isSecret = true)
        val note = AgentQuestionItem("note", "备注")
        var current by mutableStateOf(card(secret, note))
        val actions = mutableListOf<AgentQuestionAction>()
        render({ current }) { _, _, action -> actions += action }
        val input = compose.onNodeWithTag(AgentQuestionCardTags.customInput("token"))
        val other = compose.onNodeWithTag(AgentQuestionCardTags.customInput("note"))
        val submit = compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT)
        input.performScrollTo().performTextInput("机密")
        other.performScrollTo().performTextInput("保留")
        submit.assertIsEnabled()

        for (sensitive in listOf(false, true, false)) {
            compose.runOnIdle { current = card(secret.copy(isSecret = sensitive), note) }
            submit.assertIsNotEnabled()
            assertEquals("", input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            other.assertTextContains("保留")
            input.performScrollTo().performTextInput(if (sensitive) "机密" else "公开")
        }
        submit.performScrollTo().performClick()
        assertEquals(listOf(AgentQuestionAction.Answer(listOf(
            AgentQuestionAnswer("token", customText = "公开"), AgentQuestionAnswer("note", customText = "保留"),
        ))), actions)
    }

    @Test fun `已确认的多题答案按题目显示完整选项和自定义内容且不泄露敏感选项`() {
        val answered = card(
            AgentQuestionItem("mode", "选择哪些模块？", options = listOf(
                AgentQuestionOption("a", "界面"), AgentQuestionOption("b", "网络"),
            ), multiple = true),
            AgentQuestionItem("note", "还有哪些要求？"),
            AgentQuestionItem("token", "验证信息", options = listOf(AgentQuestionOption("key", "私密选项")), isSecret = true),
        ).answered(listOf(
            AgentQuestionAnswer("note", customText = "保留原始配置"),
            AgentQuestionAnswer("token", listOf("key")),
            AgentQuestionAnswer("mode", listOf("a", "b"), "补充文档"),
        ))
        render({ answered }) { _, _, _ -> error("已答题不可再次发送") }
        compose.onNodeWithText("选择哪些模块？").assertExists()
        compose.onNodeWithText("界面 · 网络 · 补充文档").assertExists()
        compose.onNodeWithText("还有哪些要求？").assertExists()
        compose.onNodeWithText("保留原始配置").assertExists()
        compose.onNodeWithText("私密选项", substring = true).assertDoesNotExist()
    }

    @Test fun `每题有效才能提交且单选与自定义互斥`() {
        val longLabel = "保持当前设置。根据本轮任务要求，使用已有内容和当前目录，不需要更改其他设置。".repeat(6)
        val details = "选项详情支持完整换行。".repeat(12)
        val card = card(
            AgentQuestionItem("choice", "使用哪个设置？", options = listOf(AgentQuestionOption("keep", longLabel, details))),
            AgentQuestionItem("note", "还需要填写备注。"),
        )
        val actions = mutableListOf<Triple<String, AgentQuestionId, AgentQuestionAction>>()
        render({ card }, onAction = { conversationId, id, action -> actions += Triple(conversationId, id, action) })
        val submit = compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT)
        submit.assertIsNotEnabled()
        // 同一可点击行合并长标签和详情，由行承担单选语义。
        compose.onNodeWithText(longLabel)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertTextContains(details)
            .performScrollTo().performClick().assertIsSelected()
        submit.assertIsNotEnabled()
        compose.onNodeWithTag(AgentQuestionCardTags.customChoice("choice")).performScrollTo().performClick()
        compose.onNodeWithTag(AgentQuestionCardTags.customInput("choice")).performScrollTo().performTextInput("另一个设置")
        compose.onNodeWithTag(AgentQuestionCardTags.customInput("note")).performScrollTo().performTextInput("备注")
        submit.assertIsEnabled()
        compose.onNodeWithText(longLabel).performScrollTo().performClick()
        compose.onNodeWithTag(AgentQuestionCardTags.customInput("choice")).assertDoesNotExist()
        submit.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(Triple(card.conversationId, card.id, AgentQuestionAction.Answer(listOf(
                AgentQuestionAnswer("choice", listOf("keep")), AgentQuestionAnswer("note", customText = "备注"),
            )))), actions)
        }
    }

    @Test fun `多选可补文本且权威状态回到待答后仍可重试草稿`() {
        val pending = card(AgentQuestionItem(
            "multi", "要查看哪些项目？", options = listOf(
                AgentQuestionOption("first", "第一项"), AgentQuestionOption("second", "第二项"),
            ), multiple = true,
        ))
        var current by mutableStateOf(pending)
        val actions = mutableListOf<AgentQuestionAction>()
        render({ current }, onAction = { _, _, action -> actions += action })
        val first = compose.onNodeWithText("第一项")
        val second = compose.onNodeWithText("第二项")
        val custom = compose.onNodeWithTag(AgentQuestionCardTags.customInput("multi"))
        val submit = compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT)
        val status = compose.onNodeWithTag(AgentQuestionCardTags.STATUS)
        val progress = compose.onNodeWithTag(AgentQuestionCardTags.PROGRESS)
        first.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            .assertIsOff().performClick().assertIsOn()
        second.performClick().assertIsOn()
        custom.performTextInput("还有一项")
        submit.performScrollTo().performClick()
        compose.runOnIdle { current = pending.copy(state = AgentQuestionState.SUBMITTING, canSubmit = false) }
        status.assertTextContains("正在提交…")
        progress.assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate))
        compose.runOnIdle { current = pending.copy(state = AgentQuestionState.CONFIRMING, canSubmit = false) }
        status.assertTextContains("提交结果待确认")
        progress.assertDoesNotExist()
        submit.assertDoesNotExist()
        compose.runOnIdle { current = pending.copy(retryableError = true) }
        status.assertTextContains("上次操作未完成，可重试")
        first.assertIsOn()
        second.assertIsOn()
        custom.assertTextContains("还有一项")
        submit.performScrollTo().performClick()
        val expected = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("multi", listOf("first", "second"), "还有一项")))
        compose.runOnIdle {
            assertEquals(listOf(expected, expected), actions)
            current = pending.copy(state = AgentQuestionState.QUEUED, nextTurn = true)
        }
        status.assertTextContains("已入队，将在下一轮处理")
        submit.assertTextContains("再次提交").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(expected, expected, expected), actions)
            current = pending.answered(expected.answers)
        }
        status.assertTextContains("已回答")
        custom.assertDoesNotExist()
        compose.onNodeWithText("第一项 · 第二项 · 还有一项").assertExists()
    }

    @Test fun `只有有效取消邀请可操作且不支持回答有独立提示`() {
        val offer = card(AgentQuestionItem("q", "填写你的选择")).copy(replyUnsupported = true, canCancel = true)
        var current by mutableStateOf(offer)
        var online by mutableStateOf(true)
        val actions = mutableListOf<AgentQuestionAction>()
        render({ current }, { online }) { _, _, action -> actions += action }
        val cancel = compose.onNodeWithTag(AgentQuestionCardTags.CANCEL)
        val status = compose.onNodeWithTag(AgentQuestionCardTags.STATUS)
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertDoesNotExist()
        status.assertTextContains("当前连接不支持通过卡片回答")
        cancel.performClick()
        compose.runOnIdle {
            assertEquals(listOf(AgentQuestionAction.Cancel), actions)
            online = false
        }
        cancel.assertDoesNotExist()
        compose.runOnIdle {
            online = true
            current = offer.copy(deadlineAtMillis = 1L)
        }
        cancel.assertDoesNotExist()
        status.assertTextContains("回答期限已过")
        compose.runOnIdle { current = offer.copy(state = AgentQuestionState.CANCELLED) }
        cancel.assertDoesNotExist()
        status.assertTextContains("已取消")
    }

    @Test fun `单选自定义答案在连接不支持卡片回答时禁用并保留草稿与取消入口`() {
        val offer = card(
            AgentQuestionItem(
                id = "choice",
                prompt = "请选择目标环境",
                options = listOf(AgentQuestionOption("staging", "预发布")),
            ),
        ).copy(canCancel = true)
        var current by mutableStateOf(offer)
        val actions = mutableListOf<AgentQuestionAction>()
        render({ current }) { _, _, action -> actions += action }

        compose.onNodeWithTag(AgentQuestionCardTags.customChoice("choice")).performScrollTo().performClick()
        val input = compose.onNodeWithTag(AgentQuestionCardTags.customInput("choice"))
        input.performScrollTo().performTextInput("沙箱集群")
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertIsEnabled()

        // 模拟旧 Host 拒收自定义答案并回传不支持标志。
        compose.runOnIdle { current = offer.copy(replyUnsupported = true) }
        compose.onNodeWithTag(AgentQuestionCardTags.STATUS).assertTextContains("当前连接不支持通过卡片回答")
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertDoesNotExist()
        compose.onNodeWithText("预发布").assertIsNotEnabled()
        input.assertIsNotEnabled().assertTextContains("沙箱集群")
        compose.onNodeWithTag(AgentQuestionCardTags.CANCEL).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(AgentQuestionAction.Cancel), actions) }
    }

    @Test fun `多选带自定义输入在连接不支持卡片回答时全部禁用且隐藏提交按钮`() {
        val offer = card(
            AgentQuestionItem(
                id = "multi",
                prompt = "需要包含哪些检查？",
                options = listOf(AgentQuestionOption("lint", "静态检查")),
                multiple = true,
            ),
        ).copy(replyUnsupported = true, canCancel = false)
        render({ offer }) { _, _, _ -> }

        compose.onNodeWithTag(AgentQuestionCardTags.STATUS).assertTextContains("当前连接不支持通过卡片回答")
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertDoesNotExist()
        compose.onNodeWithTag(AgentQuestionCardTags.CANCEL).assertDoesNotExist()
        compose.onNodeWithText("静态检查").assertIsNotEnabled()
        compose.onNodeWithTag(AgentQuestionCardTags.customInput("multi")).assertIsNotEnabled()
    }

    @Test fun `敏感问答遮蔽输入且不写入恢复Bundle并在已答摘要脱敏`() {
        val secretItem = AgentQuestionItem("token", "请输入访问令牌", isSecret = true)
        val plainItem = AgentQuestionItem("note", "备注说明", isSecret = false)
        var current by mutableStateOf(card(secretItem, plainItem).copy(canCancel = true))
        val restoration = StateRestorationTester(compose)
        val actions = mutableListOf<AgentQuestionAction>()
        restoration.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TimelineDisplayRow(
                        TimelineDisplayItem.Question(current), onDecide = { _, _ -> },
                        timing = rememberExecutionTimingStore(threadId = "thread-1"),
                        questionActionsAvailable = true,
                        onQuestionAction = { _, _, action -> actions += action },
                    )
                }
            }
        }
        val secretInput = compose.onNodeWithTag(AgentQuestionCardTags.customInput("token"))
        val plainInput = compose.onNodeWithTag(AgentQuestionCardTags.customInput("note"))
        secretInput.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        plainInput.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
        secretInput.performScrollTo().performTextInput("sk-secret-123")
        plainInput.performScrollTo().performTextInput("普通备注")

        // 模拟重建：非敏感草稿恢复保留，敏感草稿不得写入 Bundle 故恢复后为空。
        restoration.emulateSavedInstanceStateRestore()
        plainInput.assertTextContains("普通备注")
        assertEquals(0, secretInput.fetchSemanticsNode().config.getOrElseNullable(SemanticsProperties.EditableText) { null }?.text?.length ?: 0)

        // 取消按钮仍可随时取消该提问；已答摘要不得回显明文令牌。
        compose.onNodeWithTag(AgentQuestionCardTags.CANCEL).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(AgentQuestionAction.Cancel), actions)
            current = current.answered(listOf(
                AgentQuestionAnswer("token", customText = "sk-secret-123"), AgentQuestionAnswer("note", customText = "普通备注"),
            ))
        }
        compose.onNodeWithText(SECRET_ANSWER_MASK, substring = true).assertExists()
        compose.onNodeWithText("普通备注", substring = true).assertExists()
        compose.onNodeWithText("sk-secret-123", substring = true).assertDoesNotExist()
    }

    private fun card(vararg items: AgentQuestionItem) = AgentQuestionCard(
        AgentQuestionId("question-1"), "thread-1", AgentQuestionForm(questions = items.toList()),
        requestedAt = 2L, canSubmit = true,
    )

    private fun render(
        card: () -> AgentQuestionCard,
        online: () -> Boolean = { true },
        onAction: AgentQuestionActionHandler,
    ) = compose.setContent {
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TimelineDisplayRow(
                    TimelineDisplayItem.Question(card()), onDecide = { _, _ -> },
                    timing = rememberExecutionTimingStore(threadId = "thread-1"),
                    questionActionsAvailable = online(), onQuestionAction = onAction,
                )
            }
        }
    }
}
