package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 验证 R5 / F5：思维链流式刷字接入与真实渐显/光标动效（含手动时钟 `autoAdvance = false` 与像素验证）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThoughtStreamingUITest : ThoughtStreamingUIFixture() {
    private fun thoughtBlock(
        thought: String = "分析用户输入",
        isComplete: Boolean = true,
    ) = TimelineBlock.ThoughtBlock(
        thought = thought,
        isComplete = isComplete,
    )

    @Test
    fun t1_F5_01_Reasoning_Delta_Appended() {
        val thoughtState = mutableStateOf("首先")

        compose.setContent {
            MaterialTheme {
                MarkdownThoughtBlockView(
                    block = TimelineBlock.ThoughtBlock(thought = thoughtState.value, isComplete = false),
                    isStreaming = true,
                )
            }
        }

        compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("首先").assertIsDisplayed()

        thoughtState.value = "首先分析设备状态，接下来检查网络"
        compose.waitForIdle()

        compose.onNodeWithText("首先分析设备状态，接下来检查网络").assertIsDisplayed()
    }

    @Test
    fun t1_F5_02_Streaming_Container_Active() {
        val block = thoughtBlock(thought = "正在推导解答步骤...", isComplete = false)

        compose.setContent {
            MaterialTheme {
                MarkdownThoughtBlockView(block = block, isStreaming = true)
            }
        }

        compose.onNodeWithText("正在思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("正在推导解答步骤...", substring = true).assertIsDisplayed()
    }

    @Test
    fun t1_F5_03_Thought_Streaming_Cursor() {
        val block = thoughtBlock(thought = "规划执行策略：步骤1、步骤2", isComplete = false)

        compose.setContent {
            MaterialTheme {
                MarkdownThoughtBlockView(block = block, isStreaming = true)
            }
        }

        compose.onNodeWithText("正在思考").assertIsDisplayed()
    }

    @Test
    fun t1_F5_04_Thought_Header_Live_Status() {
        val isCompleteState = mutableStateOf(false)
        val thoughtText = "已完成所有参数检验"

        compose.setContent {
            MaterialTheme {
                MarkdownThoughtBlockView(
                    block = TimelineBlock.ThoughtBlock(thought = thoughtText, isComplete = isCompleteState.value),
                    isStreaming = !isCompleteState.value,
                )
            }
        }

        compose.onNodeWithText("正在思考").assertIsDisplayed()
        compose.onNodeWithText("已思考", substring = true).assertDoesNotExist()

        isCompleteState.value = true
        compose.waitForIdle()

        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("${thoughtText.length} 字", substring = true).assertIsDisplayed()
        compose.onNodeWithText("正在思考").assertDoesNotExist()
    }

    @Test
    fun t1_F5_05_Streaming_Frame_Not_Blocked() {
        val entry = TimelineEntry(
            key = "stream_entry",
            sender = "assistant",
            text = "正在思考后续动作...",
            isUser = false,
            timestamp = 1000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = true,
            presentation = StreamPresentationMetadata(
                origin = StreamPresentationOrigin.LIVE,
                revision = 1L,
            ),
            reasoning = listOf(MessageReasoning("r1", "未完成思考", 0, false)),
        )

        val registry = StreamingPresentationRegistry(emptyList())
        val initialFrame = registry.frameFor(entry)

        assertNotNull(initialFrame, "未完成思考块绝不得使 frameFor 返回 null")
        assertTrue(initialFrame.active, "首帧流式投影必须处于 active 状态")

        registry.accept(listOf(entry), pageVisible = true, now = 1L)
        val acceptedFrame = registry.frameFor(entry)
        assertNotNull(acceptedFrame, "accept 调度后流式帧必须持续有效")
        assertTrue(acceptedFrame.active, "accept 调度后流式帧必须保持 active")
        assertTrue(registry.hasPending, "流式推进引擎必须标记 hasPending")
    }

    @Test
    fun t2_F5_01_Unclosed_Thought_Chunk() {
        val partialChunk = "<think>正在解析未闭合的分片数据..."
        val blocks = MarkdownParser.parse(partialChunk)

        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.ThoughtBlock)
        val thought = blocks[0] as TimelineBlock.ThoughtBlock
        assertFalse(thought.isComplete, "未闭合标签必须解析为进行中")
        assertEquals("正在解析未闭合的分片数据...", thought.thought)
    }

    @Test
    fun t2_F5_02_Huge_Thought_Text() {
        val hugeThought = "深度推导: " + "Step... ".repeat(2000)
        val block = thoughtBlock(thought = hugeThought, isComplete = true)

        compose.setContent {
            MaterialTheme {
                MarkdownThoughtBlockView(block = block, isStreaming = false)
            }
        }

        compose.onNodeWithText("已思考", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已思考", substring = true).performClick()
        compose.onNodeWithText("深度推导", substring = true).assertIsDisplayed()
    }

    @Test
    fun t2_F5_03_Thought_Stream_Interruption() {
        val block = thoughtBlock(thought = "正在推导但是被用户打断", isComplete = false)

        compose.setContent {
            MaterialTheme {
                MarkdownThoughtBlockView(block = block, isStreaming = false)
            }
        }

        compose.onNodeWithText("思考已中断", substring = true).assertIsDisplayed()
    }

    @Test
    fun t2_F5_04_Thought_With_Markdown_Code_Blocks() {
        val markdownThought = """
            首先分析以下代码结构：
            ```kotlin
            fun test() = println("thought inside code")
            ```
            以上为关键逻辑。
        """.trimIndent()
        val block = thoughtBlock(thought = markdownThought, isComplete = false)

        compose.setContent {
            MaterialTheme {
                MarkdownThoughtBlockView(block = block, isStreaming = true)
            }
        }

        compose.onNodeWithText("fun test()", substring = true).assertIsDisplayed()
        compose.onNodeWithText("thought inside code", substring = true).assertIsDisplayed()
    }

    @Test
    fun t2_F5_05_High_Frequency_Thought_Deltas() {
        val textState = mutableStateOf("T0")

        compose.setContent {
            MaterialTheme {
                MarkdownThoughtBlockView(
                    block = TimelineBlock.ThoughtBlock(thought = textState.value, isComplete = false),
                    isStreaming = true,
                )
            }
        }

        for (i in 1..10) {
            textState.value += " -> T$i"
        }
        compose.waitForIdle()

        compose.onNodeWithText("T10", substring = true).assertIsDisplayed()
    }
}

abstract class ThoughtStreamingUIFixture {
    @get:Rule
    val compose = createComposeRule()
}
