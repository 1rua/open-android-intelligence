package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MarkdownRenderingComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun tableRendersHeadersAndCellsInCompose() {
        val markdownTable = """
            | 服务项 | 状态 | 延迟 |
            | :--- | :---: | ---: |
            | 网关链路 | 在线 | 12ms |
            | 存储引擎 | 正常 | 4ms |
        """.trimIndent()

        val entry = TimelineEntry(
            key = "msg_table",
            sender = "assistant",
            text = markdownTable,
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }

        compose.onNodeWithText("服务项", substring = true).assertIsDisplayed()
        compose.onNodeWithText("状态", substring = true).assertIsDisplayed()
        compose.onNodeWithText("延迟", substring = true).assertIsDisplayed()
        compose.onNodeWithText("网关链路", substring = true).assertIsDisplayed()
        compose.onNodeWithText("在线", substring = true).assertIsDisplayed()
        compose.onNodeWithText("12ms", substring = true).assertIsDisplayed()
    }

    @Test
    fun tableRendersComplexContentWithLongTextAndAlignments() {
        val markdownTable = """
            | 左对齐 | 居中显示 | 右对齐数值 |
            | :--- | :---: | ---: |
            | 较短内容 | 🟢 正常 | ¥128.50 |
            | 这是一段非常长非常长的文本用来测试表格单元格换行 | ⚠️ 警告 | ¥12,345.00 |
        """.trimIndent()

        val entry = TimelineEntry(
            key = "msg_complex_table",
            sender = "assistant",
            text = markdownTable,
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }

        compose.onNodeWithText("左对齐", substring = true).assertExists()
        compose.onNodeWithText("居中显示", substring = true).assertExists()
        compose.onNodeWithText("右对齐数值", substring = true).assertExists()
        compose.onNodeWithText("这是一段非常长非常长的文本", substring = true).assertExists()
        compose.onNodeWithText("¥12,345.00", substring = true).assertExists()
    }

    @Test
    fun headingRendersTextInCompose() {
        val markdownHeadings = """
            # 遥测总览
            ## 子系统健康度
            ### 探针明细
        """.trimIndent()

        val entry = TimelineEntry(
            key = "msg_heading",
            sender = "assistant",
            text = markdownHeadings,
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("遥测总览", substring = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(Typography().titleLarge.fontSize, layouts.single().layoutInput.style.fontSize)
        compose.onNodeWithText("子系统健康度", substring = true).assertIsDisplayed()
        compose.onNodeWithText("探针明细", substring = true).assertIsDisplayed()
    }

    @Test
    fun blockquoteRendersTextInCompose() {
        val markdownQuote = "> 系统处于全模态就绪状态，未发现协议异常。"

        val entry = TimelineEntry(
            key = "msg_quote",
            sender = "assistant",
            text = markdownQuote,
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }

        compose.onNodeWithText("系统处于全模态就绪状态", substring = true).assertIsDisplayed()
    }

    @Test
    fun listsRenderItemsInCompose() {
        val markdownLists = """
            - 动态取色
            - 双工管道

            1. 第一阶段
            2. 第二阶段
        """.trimIndent()

        val entry = TimelineEntry(
            key = "msg_lists",
            sender = "assistant",
            text = markdownLists,
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }

        compose.onNodeWithText("动态取色", substring = true).assertIsDisplayed()
        compose.onNodeWithText("双工管道", substring = true).assertIsDisplayed()
        compose.onNodeWithText("第一阶段", substring = true).assertIsDisplayed()
        compose.onNodeWithText("第二阶段", substring = true).assertIsDisplayed()
    }

    @Test
    fun streamingComplexMarkdownRendersStreamingStatusAndContent() {
        val fullMarkdown = """
            ### 🔍 代码审查与架构规范验证报告

            - **跨 App 临时覆盖**：具备独立浮层。

            > 系统处于全模态就绪状态。

            ```kotlin
            fun test() = true
            ```
        """.trimIndent()

        val entry = TimelineEntry(
            key = "msg_stream_full",
            sender = "assistant",
            text = fullMarkdown,
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = true,
        )

        compose.setContent {
            MaterialTheme {
                MessageTimeline(listOf(entry))
            }
        }

        compose.onNodeWithText("正在输出…").assertIsDisplayed()
        compose.onNodeWithText("代码审查与架构规范验证报告", substring = true).assertIsDisplayed()
        compose.onNodeWithText("跨 App 临时覆盖", substring = true).assertIsDisplayed()
        compose.onNodeWithText("系统处于全模态就绪状态", substring = true).assertIsDisplayed()
        compose.onNodeWithText("kotlin").assertIsDisplayed()
        compose.onNodeWithText("fun test() = true", substring = true).assertIsDisplayed()
    }
}

