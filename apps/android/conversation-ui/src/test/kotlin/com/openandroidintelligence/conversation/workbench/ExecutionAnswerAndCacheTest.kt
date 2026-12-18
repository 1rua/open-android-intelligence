package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExecutionAnswerAndCacheTest : ExecutionDisplayFixture() {
    @Test
    fun completedFinalAnswerClosesItsExecutionSegmentBeforeLaterProcessMessages() {
        val first = assistantEntry("a1", "<think>思考一</think>答案一")
        val second = assistantEntry("a2", "<think>思考二</think>")

        val items = TimelineDisplayModel().build(listOf(first, second))

        assertEquals(2, items.size)
        val completed = (items.first() as TimelineDisplayItem.Execution).run
        assertEquals("a1", completed.finalEntry.key)
        assertEquals(1, completed.stepCount)
        assertTrue(completed.hasFinalAnswer)
        assertEquals("答案一", (completed.finalBlocks.single() as TimelineBlock.Paragraph).text)
        val later = (items.last() as TimelineDisplayItem.Execution).run
        assertFalse(later.hasFinalAnswer)
        assertEquals(listOf("a2"), later.steps.map { it.entryKey })
    }

    @Test
    fun stepCountCountsOnlyThoughtsAndToolCalls() {
        val entry = assistantEntry(
            "a1",
            "<think>思考</think>\n中间叙述\n<tool_call name=\"adb_shell\"><command>ls</command></tool_call>",
        )

        val run = executionRun(TimelineDisplayModel().build(listOf(entry)))

        assertEquals(2, run.stepCount)
        assertEquals(0, run.failedStepCount)
        assertEquals(3, run.steps.size)
        assertTrue(run.steps.any { it is ExecutionStep.Narrative })
        assertTrue(run.steps.any { it is ExecutionStep.Thought })
        assertTrue(run.steps.any { it is ExecutionStep.ToolCall })
    }

    @Test
    fun failedToolCallIncreasesFailedStepCountWithoutInterruption() {
        val entry = assistantEntry(
            "a1",
            "<tool_call name=\"adb_shell\"><command>bad</command><result status=\"failed\">boom</result></tool_call>",
        )

        val run = executionRun(TimelineDisplayModel().build(listOf(entry)))

        assertEquals(1, run.stepCount)
        assertEquals(1, run.failedStepCount)
        assertFalse(run.interrupted, "闭合的失败调用是执行失败，不是中断")
    }

    @Test
    fun mixedFailedAndInterruptedStepsAreBothCounted() {
        val failedTool = assistantEntry(
            "a1",
            "<tool_call name=\"adb_shell\"><command>bad</command><result status=\"failed\">boom</result></tool_call>",
        )
        val interruptedThought = assistantEntry("a2", "<think>断流思考")

        val run = executionRun(TimelineDisplayModel().build(listOf(failedTool, interruptedThought)))

        assertEquals(2, run.stepCount)
        assertEquals(2, run.failedStepCount)
        assertTrue(run.interrupted)
    }

    @Test
    fun finalEntryAttachmentsBecomeProcessStepsWhenNoFinalAnswer() {
        val attachment = TimelineAttachment(draftId = "att-1", filename = "log.txt", mediaType = "text/plain")
        val thought = assistantEntry("a1", "<think>思考</think>")
        val attachmentOnlyStreaming = assistantEntry("a2", "", streaming = true, attachments = listOf(attachment))

        val run = executionRun(TimelineDisplayModel().build(listOf(thought, attachmentOnlyStreaming)))

        assertFalse(run.hasFinalAnswer)
        assertEquals("a2", run.finalEntry.key)
        assertEquals(1, run.stepCount)
        val attachmentStep = run.steps.filterIsInstance<ExecutionStep.Attachments>().single()
        assertEquals("a2", attachmentStep.entry.key)
        assertEquals(listOf(attachment), attachmentStep.entry.attachments)
    }

    @Test
    fun completedAttachmentOnlyTrailingEntryCountsAsFinalAnswer() {
        val attachment = TimelineAttachment(draftId = "att-1", filename = "log.txt", mediaType = "text/plain")
        val thought = assistantEntry("a1", "<think>思考</think>")
        val attachmentOnly = assistantEntry("a2", "", attachments = listOf(attachment))

        val run = executionRun(TimelineDisplayModel().build(listOf(thought, attachmentOnly)))

        assertTrue(run.hasFinalAnswer)
        assertTrue(run.hasCompletedFinalAnswer)
        assertEquals("a2", run.finalEntry.key)
        assertTrue(run.finalBlocks.isEmpty())
        assertEquals(1, run.stepCount)
        assertTrue(run.steps.filterIsInstance<ExecutionStep.Attachments>().isEmpty())
    }

    @Test
    fun earlierEntryAttachmentsBecomeProcessSteps() {
        val attachment = TimelineAttachment(draftId = "att-1", filename = "log.txt", mediaType = "text/plain")
        val thought = assistantEntry("a1", "<think>思考</think>", attachments = listOf(attachment))
        val finalAnswer = assistantEntry("a2", "完成")

        val run = executionRun(TimelineDisplayModel().build(listOf(thought, finalAnswer)))

        assertTrue(run.hasFinalAnswer)
        val attachmentStep = run.steps.filterIsInstance<ExecutionStep.Attachments>().single()
        assertEquals("a1", attachmentStep.entry.key)
    }

    @Test
    fun emptyAssistantTextDoesNotCountAsFinalAnswer() {
        val thought = assistantEntry("a1", "<think>思考</think>")
        val empty = assistantEntry("a2", "")

        val run = executionRun(TimelineDisplayModel().build(listOf(thought, empty)))

        assertFalse(run.hasFinalAnswer)
        assertTrue(run.finalBlocks.isEmpty())
        assertEquals("a2", run.finalEntry.key)
    }

    @Test
    fun unknownOrUnsupportedGenerationDoesNotForceHermesCardsToFold() {
        val entries = listOf(
            userEntry("u1", "查一下"),
            assistantEntry("a1", "调用工具：execute_code", streaming = true),
        )
        val model = TimelineDisplayModel()

        listOf(GenerationState.OUTCOME_UNKNOWN, GenerationState.UNSUPPORTED).forEach { generation ->
            val items = model.build(entries, generation = generation)
            assertTrue(
                items.drop(1).all { it is TimelineDisplayItem.Single },
                "$generation 仍可能继续输出，不能强制折叠 Hermes 工具段",
            )
        }
    }

    @Test
    fun finalAnswerStartingWithToolWordsIsNotMistakenForActivity() {
        val entries = listOf(
            userEntry("u1", "继续"),
            assistantEntry("a1", "<tool_call name=\"read_file\">core.py</tool_call>"),
            assistantEntry(
                "a2",
                "Reading your question, I found the answer.\nRunning the check next.",
            ),
        )

        val run = (TimelineDisplayModel().build(entries).last() as TimelineDisplayItem.Execution).run

        assertEquals("a2", run.finalEntry.key)
        assertTrue(run.hasFinalAnswer)
        assertTrue(run.finalBlocks.any { it is TimelineBlock.Paragraph })
    }

    @Test
    fun plainToolWordsStayOrdinaryMessagesAfterLaterReplies() {
        val entries = listOf(
            userEntry("u1", "查一下"),
            assistantEntry("a1", "Running code examples\nReading documentation", streaming = true),
            assistantEntry("a2", "Tool call: execute_code", streaming = true),
        )
        val model = TimelineDisplayModel()
        assertTrue(model.build(entries).all { it is TimelineDisplayItem.Single })
        val withFinal = model.build(entries + assistantEntry("a3", "最终回答"), GenerationState.COMPLETED)
        assertEquals(listOf("u1", "a1", "a2", "a3"), withFinal.map { it.key })
        assertTrue(withFinal.all { it is TimelineDisplayItem.Single })
    }

    @Test
    fun finalAnswerCursorOnlyFollowsTheFinalEntryItself() {
        val entries = listOf(
            userEntry("u1", "继续"),
            assistantEntry("a1", "第一段最终答案", streaming = false),
            assistantEntry("a2", "<think>后续思考还在流式", streaming = true),
        )
        val model = TimelineDisplayModel()

        val items = model.build(entries)
        val completed = (items[1] as TimelineDisplayItem.Single).entry
        val ongoing = (items[2] as TimelineDisplayItem.Execution).run

        assertEquals("第一段最终答案", completed.text)
        assertFalse(completed.isStreaming, "已完成的回答独立保留，不能继续画光标")
        assertTrue(ongoing.isStreaming, "后续思考在统一容器里保留自己的实时状态")
        assertFalse(ongoing.hasFinalAnswer)
        assertEquals("后续思考还在流式", (ongoing.steps.single() as ExecutionStep.Thought).block.thought)
    }

    @Test
    fun parseCacheReusesBlocksForSameEntryAndTextLength() {
        var parseCount = 0
        val model = TimelineDisplayModel { text ->
            parseCount++
            MarkdownParser.parse(text)
        }
        val entries = listOf(assistantEntry("a1", "<think>思考</think>普通文本"))

        model.build(entries)
        model.build(entries)

        assertEquals(1, parseCount)
    }

    @Test
    fun parseCacheReparsesWhenTextLengthChanges() {
        var parseCount = 0
        val model = TimelineDisplayModel { text ->
            parseCount++
            MarkdownParser.parse(text)
        }

        model.build(listOf(assistantEntry("a1", "<think>短</think>")))
        model.build(listOf(assistantEntry("a1", "<think>更长的文本</think>")))

        assertEquals(2, parseCount)
    }

    @Test
    fun parseCacheStaysWithinLimit() {
        var parseCount = 0
        val model = TimelineDisplayModel { text ->
            parseCount++
            MarkdownParser.parse(text)
        }
        val entries = (1..200).map { index ->
            assistantEntry("m$index", "<think>思考 $index</think>")
        }

        model.build(entries)

        assertEquals(200, parseCount)
        assertTrue(model.cachedEntryCount <= 128, "缓存上限应为 128，实际 ${model.cachedEntryCount}")
    }

    @Test
    fun ordinaryHistoryIsNeverParsedByTheDisplayModel() {
        var parseCount = 0
        val model = TimelineDisplayModel { text ->
            parseCount++
            MarkdownParser.parse(text)
        }
        val entries = (1..300).map { index -> assistantEntry("m$index", "普通历史文本 $index") }

        model.build(entries)
        model.build(entries)

        assertEquals(0, parseCount, "没有执行标记的历史消息不应进入 Markdown 解析")
        assertEquals(0, model.cachedEntryCount)
    }

    @Test
    fun parserExceptionFallsBackToPlainText() {
        val model = TimelineDisplayModel { error("病态 Markdown") }
        val entry = assistantEntry("a1", "<think>思考</think>答案")

        val items = model.build(listOf(entry))

        // 回退成纯文本段落：没有执行块，因此保持单条呈现且不崩溃。
        val single = items.single() as TimelineDisplayItem.Single
        assertEquals("a1", single.entry.key)
    }

    @Test
    fun parserNotEmptyButEmptyBlocksFallBackToParagraph() {
        val model = TimelineDisplayModel { emptyList() }
        val entry = assistantEntry("a1", "文本")

        val items = model.build(listOf(entry))

        assertNotNull(items.single() as? TimelineDisplayItem.Single)
    }

    @Test
    fun finalAnswerThatTurnsOutToBePreambleStaysFoldedWhileTheNextToolStreams() {
        val model = TimelineDisplayModel()
        val prefix = "<think>检查设备</think><tool_call name=\"adb_shell\"><command>pm list packages</command></tool_call>我先看一下"
        val streamingPreamble = listOf(
            userEntry("u1", "继续"),
            assistantEntry("a1", prefix, streaming = true),
        )

        val folded = model.build(streamingPreamble).last() as TimelineDisplayItem.Execution
        assertTrue(folded.run.hasFinalAnswer)

        // 下一段工具开始时，刚才的“最终正文”变成过程叙述：已经折叠的面板不能
        // 突然展开回实时卡片，否则用户的阅读位置会来回跳。
        val nextTool = listOf(
            userEntry("u1", "继续"),
            assistantEntry(
                "a1",
                prefix + "<tool_call name=\"adb_shell\"><command>dumpsys battery</command>",
                streaming = true,
            ),
        )
        val stillFolded = model.build(nextTool).last() as TimelineDisplayItem.Execution
        assertFalse(stillFolded.run.hasFinalAnswer)
    }

    @Test
    fun foldingKeepsTheSegmentAnchorKeyStable() {
        val first = assistantEntry("a1", "<think>先检查设备</think>")
        val second = assistantEntry("a2", "最终回答：已完成。", streaming = true)
        val model = TimelineDisplayModel()

        val streamingItems = model.build(listOf(first, second), GenerationState.RUNNING)
        val terminalItems = model.build(listOf(first, second), GenerationState.COMPLETED)

        val streamingAnchor = streamingItems.first { it.key == "a1" }
        val folded = terminalItems.filterIsInstance<TimelineDisplayItem.Execution>().single()
        // 折叠瞬间沿用段内第一条消息的身份：key 不突变。
        assertEquals(streamingAnchor.key, folded.key)
        assertEquals("execution", folded.contentType)
        assertEquals(terminalItems.size, terminalItems.map { it.key }.distinct().size)
    }

    @Test
    fun toolOnlyTurnWithEmptyFinalTextDoesNotFoldIntoEmptyPanel() {
        val tool = assistantEntry("a1", "<tool_call name=\"shell\"><command>ls</command></tool_call>")

        val items = TimelineDisplayModel().build(listOf(tool), GenerationState.COMPLETED)

        items.filterIsInstance<TimelineDisplayItem.Execution>().forEach { item ->
            assertTrue(item.run.steps.isNotEmpty() || item.run.hasFinalAnswer, "空执行面板不应被折叠出来")
        }
    }

    @Test
    fun displayItemKeysStayUniqueAfterTerminalFold() {
        val entries = listOf(
            userEntry("u1", "帮我看看设备状态"),
            assistantEntry("a1", "<think>先检查设备</think>"),
            assistantEntry("a2", "设备状态正常。", streaming = true),
        )

        val items = TimelineDisplayModel().build(entries, GenerationState.COMPLETED)

        assertEquals(items.size, items.map { it.key }.distinct().size)
        assertEquals(items.size, items.map { it.contentType }.size)
    }

    @Test
    fun hasCompletedFinalAnswerTracksStreamingAndTerminalBoundaries() {
        val model = TimelineDisplayModel()
        val streamingWithAnswer = executionRun(
            model.build(
                listOf(
                    assistantEntry("a1", "<think>分析中</think>"),
                    assistantEntry("a2", "正在流式输出最终答案", streaming = true),
                ),
                generation = GenerationState.RUNNING,
            ),
        )
        assertTrue(streamingWithAnswer.isStreaming)
        assertTrue(streamingWithAnswer.hasFinalAnswer)
        assertFalse(streamingWithAnswer.hasCompletedFinalAnswer, "流式输出中不得提前进入回合折叠态")

        val completedWithoutAnswer = executionRun(
            model.build(
                listOf(assistantEntry("a1", "<tool_call name=\"bash\"><command>ls</command></tool_call>")),
                generation = GenerationState.COMPLETED,
            ),
        )
        assertFalse(completedWithoutAnswer.isStreaming)
        assertFalse(completedWithoutAnswer.hasFinalAnswer)
        assertFalse(completedWithoutAnswer.hasCompletedFinalAnswer, "无最终回答时不进入回合折叠态")

        val completedWithAnswer = executionRun(
            model.build(
                listOf(
                    assistantEntry("a1", "<tool_call name=\"bash\"><command>ls</command></tool_call>"),
                    assistantEntry("a2", "已列出当前目录。"),
                ),
                generation = GenerationState.COMPLETED,
            ),
        )
        assertFalse(completedWithAnswer.isStreaming)
        assertTrue(completedWithAnswer.hasFinalAnswer)
        assertTrue(completedWithAnswer.hasCompletedFinalAnswer)
    }
}
