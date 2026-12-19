package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.size
import androidx.compose.ui.test.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ToolCallParsingTest : ToolCallCardFixture() {
    @Test
    fun xmlToolCallParsesWithSuccessResult() {
        val markdown = """
            <tool_call name="adb_shell">
              <command>am start -a android.settings.DISPLAY_SETTINGS</command>
              <result status="success">设置应用已成功打开</result>
            </tool_call>
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.ToolCallBlock)

        val toolCall = blocks[0] as TimelineBlock.ToolCallBlock
        assertEquals("adb_shell", toolCall.toolName)
        assertEquals("am start -a android.settings.DISPLAY_SETTINGS", toolCall.command)
        assertTrue(toolCall.isSuccess)
        assertEquals("设置应用已成功打开", toolCall.summary)
        assertEquals(null, toolCall.output)
        // 闭合标签是已执行完成的调用，不再是运行中。
        assertFalse(toolCall.isRunning)
    }

    @Test
    fun xmlToolCallParsesWithFailedResult() {
        val markdown = """
            <tool_call name="adb_shell">
              <command>am start -a unknown.component</command>
              <result status="failed">ActivityNotFoundException: Unable to find explicit activity class</result>
            </tool_call>
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.ToolCallBlock)

        val toolCall = blocks[0] as TimelineBlock.ToolCallBlock
        assertEquals("adb_shell", toolCall.toolName)
        assertEquals("am start -a unknown.component", toolCall.command)
        assertFalse(toolCall.isSuccess)
        assertEquals("ActivityNotFoundException: Unable to find explicit activity class", toolCall.summary)
        assertFalse(toolCall.isRunning)
    }

    @Test
    fun xmlToolCallParsesWithSummaryAndDetailedOutput() {
        val markdown = """
            <tool_call name="platform_setting">
              <command>get_display_info</command>
              <summary>已成功获取屏幕参数</summary>
              <output>Display 0: 1080x2400 420dpi 120Hz</output>
            </tool_call>
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.ToolCallBlock)

        val toolCall = blocks[0] as TimelineBlock.ToolCallBlock
        assertEquals("platform_setting", toolCall.toolName)
        assertEquals("get_display_info", toolCall.command)
        assertTrue(toolCall.isSuccess)
        assertEquals("已成功获取屏幕参数", toolCall.summary)
        assertEquals("Display 0: 1080x2400 420dpi 120Hz", toolCall.output)
    }

    @Test
    fun unclosedXmlToolCallParsesAsRunning() {
        val markdown = """
            <tool_call name="adb_shell">
              <command>pm list packages -3</command>
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(1, blocks.size)
        val toolCall = blocks[0] as TimelineBlock.ToolCallBlock
        assertEquals("adb_shell", toolCall.toolName)
        assertEquals("pm list packages -3", toolCall.command)
        assertTrue(toolCall.isRunning, "未闭合的 XML 工具调用应标记为执行中")
    }

    @Test
    fun aClosedToolCallFollowedByAnUnclosedOneKeepsTheSecondRunning() {
        val markdown = """
            <tool_call name="adb_shell">
              <command>pm list packages</command>
              <result status="success">ok</result>
            </tool_call>
            我先确认一下。
            <tool_call name="adb_shell">
              <command>dumpsys battery</command>
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(3, blocks.size)
        assertFalse((blocks[0] as TimelineBlock.ToolCallBlock).isRunning)
        assertEquals("我先确认一下。", (blocks[1] as TimelineBlock.Paragraph).text)
        val second = blocks[2] as TimelineBlock.ToolCallBlock
        assertEquals("dumpsys battery", second.command)
        assertTrue(second.isRunning, "闭合工具调用之后的未闭合工具调用也必须标记为执行中")
    }

    @Test
    fun aClosedFenceFollowedByAnUnclosedFenceKeepsTheSecondRunning() {
        val markdown = """
            ```tool_call:adb_shell
            pm list packages
            ```
            我先确认一下。
            ```tool_call:adb_shell
            dumpsys battery
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(3, blocks.size)
        assertFalse((blocks[0] as TimelineBlock.ToolCallBlock).isRunning)
        assertEquals("我先确认一下。", (blocks[1] as TimelineBlock.Paragraph).text)
        val second = blocks[2] as TimelineBlock.ToolCallBlock
        assertEquals("dumpsys battery", second.command)
        assertTrue(second.isRunning, "闭合围栏之后的未闭合围栏也必须标记为执行中")
    }

    @Test
    fun ordinaryProseStartingWithReadingIsNotAToolCard() {
        val blocks = MarkdownParser.parse("Reading your question, I found the answer.\nRunning the check next.")

        assertEquals(1, blocks.size)
        val paragraph = blocks.single() as TimelineBlock.Paragraph
        assertTrue(paragraph.text.contains("Reading your question"))
        assertTrue(paragraph.text.contains("Running the check next"))
    }

    @Test
    fun singleActivityLineIsNotEnoughToBeMistakenForAToolProgressMessage() {
        val blocks = MarkdownParser.parse("Reading your question, I found the answer.")

        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.Paragraph)
    }

    @Test
    fun fencedToolCallParsesWithLanguageName() {
        val markdown = """
            ```tool_call:adb_shell
            am start -a android.settings.DISPLAY_SETTINGS
            ```
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.ToolCallBlock)

        val toolCall = blocks[0] as TimelineBlock.ToolCallBlock
        assertEquals("adb_shell", toolCall.toolName)
        assertEquals("am start -a android.settings.DISPLAY_SETTINGS", toolCall.command)
        assertTrue(toolCall.isSuccess)
        assertFalse(toolCall.isRunning)
    }

    @Test
    fun fencedToolCallDefaultsToExecutionCommandWhenNoName() {
        val markdown = """
            ```tool_call
            uname -a
            ```
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.ToolCallBlock)

        val toolCall = blocks[0] as TimelineBlock.ToolCallBlock
        assertEquals("执行命令", toolCall.toolName)
        assertEquals("uname -a", toolCall.command)
    }

    @Test
    fun unclosedFencedToolCallParsesAsRunning() {
        val markdown = """
            ```tool_call:adb_shell
            ${'$'} pm list packages
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(1, blocks.size)
        val toolCall = blocks[0] as TimelineBlock.ToolCallBlock
        assertEquals("adb_shell", toolCall.toolName)
        assertEquals("pm list packages", toolCall.command)
        assertTrue(toolCall.isRunning, "未闭合的 fenced 工具调用应标记为执行中")
    }

    @Test
    fun codeBlockStartingWithAdbShellConvertsToToolCallBlock() {
        val markdown = """
            ```bash
            ${'$'} adb shell input tap 500 800
            执行成功
            ```
        """.trimIndent()

        val blocks = MarkdownParser.parse(markdown)
        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.ToolCallBlock)

        val toolCall = blocks[0] as TimelineBlock.ToolCallBlock
        assertEquals("adb_shell", toolCall.toolName)
        assertEquals("adb shell input tap 500 800", toolCall.command)
        assertTrue(toolCall.isSuccess)
        assertEquals("执行成功", toolCall.summary)
        assertFalse(toolCall.isRunning)
    }
}
