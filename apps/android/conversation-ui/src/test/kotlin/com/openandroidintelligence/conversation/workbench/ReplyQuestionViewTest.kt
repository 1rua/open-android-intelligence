package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import com.openandroidintelligence.conversation.ports.TimelinePage
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
class ReplyQuestionViewTest : WorkbenchHistoryUiFixture() {

    private val tag = """<ask_user_question>
        {"questions":[{"id":"ui","header":"界面方案","question":"怎么处理？","options":[
          {"label":"现成插件","description":"适配现有实现"},{"label":"维持现状"}]}]}
        </ask_user_question>"""

    @Test fun 已取消失败或结果未知的回复不能从残留标签发起续答() {
        val row = TimelineEntry("partial", "assistant", tag, false, 1, false, null)
        val model = TimelineDisplayModel()
        for (state in listOf(GenerationState.CANCELLED, GenerationState.FAILED, GenerationState.OUTCOME_UNKNOWN)) {
            val item = model.build(listOf(row), state, threadId = "a").single() as TimelineDisplayItem.Single
            assertEquals(false, item.entry.replyQuestions.single().card.canSubmit)
        }
    }

    @Test fun 正文续发入口跟随会话实际发送权限() {
        repo.recent = TimelinePage(listOf(row("reply", 1, tag)), null)
        showWorkbench()
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertExists()
        compose.runOnIdle {
            controller.updateRemoteCapabilities(online = true, send = false, delete = false, archive = false,
                rename = false, approvals = false)
        }
        compose.onNodeWithText("怎么处理？").assertExists()
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertDoesNotExist()
    }

    @Test fun 流式分片合成卡片后等待终答再续发且后续历史只读() {
        val model = TimelineDisplayModel()
        val answer = TimelineEntry("live", "assistant", tag, false, 1, false, null)
        val rows = mutableStateOf(listOf(answer.copy(text = tag.take(40), isStreaming = true)))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val timing = rememberExecutionTimingStore(threadId = "thread")
                    model.build(rows.value, threadId = "thread").forEach { item ->
                        TimelineDisplayRow(item, { _, _ -> }, timing, onQuestionAction = { _, _, _ -> error("未点击提交") })
                    }
                }
            }
        }
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertDoesNotExist()
        compose.runOnIdle { rows.value = listOf(answer.copy(isStreaming = true)) }
        compose.onNodeWithText("怎么处理？").assertExists()
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertDoesNotExist()
        compose.runOnIdle { rows.value = listOf(answer) }
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertExists()
        compose.runOnIdle { rows.value = listOf(answer, TimelineEntry("sent", "user", "维持现状", true, 2, false, null)) }
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).assertDoesNotExist()
        compose.onNodeWithText("等待回答").assertDoesNotExist()
    }

    @Test fun 代码示例与重复字段不会变成可提交的提问() {
        val invalid = tag.replace(""""id":"ui"""", """"id":"first","id":"ui"""")
        val entry = TimelineEntry("example", "assistant", "`$tag`\n\n$invalid\n\n~~~\n$tag\n~~~", false, 1, false, null)
        val items = TimelineDisplayModel().build(listOf(entry), GenerationState.COMPLETED, threadId = "thread")
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val timing = rememberExecutionTimingStore(threadId = "thread")
                    items.forEach { item -> TimelineDisplayRow(item, { _, _ -> }, timing) }
                }
            }
        }
        compose.onNodeWithTag(AgentQuestionCardTags.ROOT).assertDoesNotExist()
    }

    @Test fun 最终回答中可选可提交且保留前后文() {
        val entry = TimelineEntry("answer", "assistant", "请决定方向\n\n$tag\n\n等待选择", false, 1, false, null)
        val calls = mutableListOf<Pair<String, AgentQuestionAction>>()
        val items = TimelineDisplayModel().build(listOf(entry), GenerationState.COMPLETED, threadId = "thread")
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val timing = rememberExecutionTimingStore(threadId = "thread")
                    items.forEach { item ->
                        TimelineDisplayRow(item, { _, _ -> }, timing,
                            onQuestionAction = { thread, _, action -> calls += thread to action })
                    }
                }
            }
        }
        compose.onNodeWithText("怎么处理？").assertExists()
        compose.onNodeWithText("请决定方向", substring = true).assertExists()
        compose.onNodeWithText("等待选择", substring = true).assertExists()
        compose.onNodeWithText("<ask_user_question>", substring = true).assertDoesNotExist()
        compose.onNodeWithText("将作为下一条消息发送", substring = true).assertExists()
        compose.onNodeWithText("现成插件").performScrollTo().performClick()
        assertEquals(0, calls.size)
        compose.onNodeWithTag(AgentQuestionCardTags.SUBMIT).performScrollTo().performClick()
        assertEquals(listOf("thread" to AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("ui", listOf("现成插件"))))), calls)
    }
}
