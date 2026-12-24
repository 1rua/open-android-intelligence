package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimelineContractDisplayTest {
    @Test
    fun 工具追加后先前已显示的同条正文不再次淡入() {
        val live = assistantRow("mixed", "<think>阅读</think>先确认").copy(
            isStreaming = true, presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 2),
        )
        val model = TimelineDisplayModel()
        val view = TimelineRowPresentation()
        val first = view.separateAnswers(model.build(listOf(live), GenerationState.RUNNING, "turn"))
        assertTrue(first.last().hasLiveEntrance())
        val updated = live.copy(text = live.text + "<tool_call name='read'>查</tool_call>")
        val rows = view.separateAnswers(model.build(listOf(updated), GenerationState.RUNNING, "turn"))
        val middle = assertIs<TimelineDisplayItem.Single>(rows[1])
        assertEquals("先确认", middle.entry.text.substring(requireNotNull(middle.bodyRange)))
        assertFalse(middle.hasLiveEntrance())
        assertTrue(rows.last().hasLiveEntrance())
    }

    @Test
    fun 同轮旧气泡保留自己身份且正式正文沿用临时气泡键() {
        val prior = assistantRow("prior", "先看报告")
        val draft = assistantRow("remote-stream:temp", "第一段").copy(isStreaming = true)
        val model = TimelineDisplayModel()
        val before = model.build(listOf(prior, draft), GenerationState.RUNNING, "turn")
        val confirmed = draft.copy(key = "host", isStreaming = false, replyPhase = ReplyPhase.FINAL)
        val after = model.build(listOf(prior, confirmed), GenerationState.COMPLETED, "turn")
        assertEquals(listOf(prior.key, draft.key), before.map { it.key })
        assertEquals(before.map { it.key }, after.map { it.key })
        assertEquals(confirmed.key, assertIs<TimelineDisplayItem.Single>(after.last()).entry.key)
    }

    @Test
    fun 混合文中的波浪线和空格工具围栏不重复正文或复制工具() {
        for (marker in listOf("~~~", "``` ")) {
            val text = "甲\n\n${marker}tool:read\n查\n${marker.trim()}\n\n乙"
            val mixed = assistantRow("mixed", text).copy(
                reasoning = listOf(MessageReasoning("initial", "检查", 0, true)),
                replyPhase = ReplyPhase.PROGRESS,
            )
            val rows = TimelineRowPresentation().separateAnswers(TimelineDisplayModel().build(listOf(mixed)))
            val bubbles = rows.filterIsInstance<TimelineDisplayItem.Single>()
            assertEquals(listOf("甲", "乙"), bubbles.map { it.entry.text.substring(requireNotNull(it.bodyRange)).trim() })
            assertEquals("乙", text.drop(StreamingReplySource().start(mixed)))
        }
    }

    @Test fun 思考与播报后才发出的无来源工具不会在完成时跳到播报上方() {
        val early = assistantRow("early", "先查资料").copy(
            reasoning = listOf(MessageReasoning("r", "检查", 0, true)), orderSequence = 1,
        )
        val tool = toolRow().executionSteps.single().copy(sourceMessageId = null, orderSequence = 2)
        val later = toolRow().copy(executionFact = true, executionSteps = listOf(tool), orderSequence = 2)
        val model = TimelineDisplayModel()
        for (state in listOf(GenerationState.RUNNING, GenerationState.COMPLETED)) {
            val rows = listOf(early.copy(executionGenerationState = state), later)
            val shown = TimelineRowPresentation().separateAnswers(model.build(rows, state, "turn"))
            assertEquals(3, shown.size, "任务状态为 $state")
            assertTrue(assertIs<TimelineDisplayItem.Single>(shown[1]).isProcessReply)
            assertEquals(1, assertIs<TimelineDisplayItem.Execution>(shown.last()).run.toolCallCount)
        }
    }

    @Test
    fun 后续工具没有独立终答时终态和重开仍保留原顺序() {
        val early = assistantRow("early", "<think>检查</think>先查资料").copy(orderSequence = 1)
        val states = listOf(GenerationState.COMPLETED, GenerationState.FAILED, GenerationState.CANCELLED)
        for (source in listOf("other", null)) {
            val tool = toolRow().executionSteps.single().copy(sourceMessageId = source)
            val later = toolRow().copy(executionFact = true, executionSteps = listOf(tool), orderSequence = 2)
            for (state in states) {
                val rows = TimelineRowPresentation().separateAnswers(TimelineDisplayModel().build(listOf(early, later), state, "turn"))
                assertEquals(3, rows.size, "来源为 $source，任务状态为 $state")
                assertTrue(assertIs<TimelineDisplayItem.Single>(rows[1]).isProcessReply)
                assertEquals(1, assertIs<TimelineDisplayItem.Execution>(rows.last()).run.toolCallCount)
            }
        }
    }

    @Test
    fun 末尾工具卡不再提供已分离正文和隐藏思考的整条复制() {
        val mixed = assistantRow("mixed", "甲<think><system-reminder>内部记录</system-reminder></think>乙<tool_call name=\"read\">查</tool_call>")
        val rows = TimelineRowPresentation().separateAnswers(TimelineDisplayModel().build(listOf(mixed)))
        val bubbles = rows.filterIsInstance<TimelineDisplayItem.Single>()
        assertEquals(listOf("甲", "乙"), bubbles.map { it.entry.text.substring(requireNotNull(it.bodyRange)) })
        assertEquals("", assertIs<TimelineDisplayItem.Execution>(rows.last()).run.finalEntry.text)
    }

    @Test
    fun 气泡前已完成的步骤不再显示生成中但并行工具保持活跃() {
        val thought = assistantRow("thought", "<think>检查</think>")
        val progress = assistantRow("progress", "正在核对").copy(replyPhase = ReplyPhase.PROGRESS)
        val tool = toolRow().copy(executionSteps = listOf(toolRow().executionSteps.single().copy(status = NativeExecutionStatus.RUNNING)))
        val done = progress.copy(key = "progress2")
        val final = assistantRow("answer", "结论").copy(isStreaming = true)
        val rows = TimelineDisplayModel().build(listOf(thought, progress, tool, done, final), GenerationState.RUNNING, "turn")
        assertEquals(listOf(false, true), rows.filterIsInstance<TimelineDisplayItem.Execution>().map { it.run.isStreaming })
    }

    @Test
    fun 同轮播报分隔的原生工具在整轮结束后不再显示运行中() {
        val running = toolRow().executionSteps.single().copy(status = NativeExecutionStatus.RUNNING)
        val tool = toolRow().copy(executionSteps = listOf(running))
        val progress = assistantRow("progress", "正在核对").copy(replyPhase = ReplyPhase.PROGRESS)
        val model = TimelineDisplayModel()
        for (state in listOf(GenerationState.CANCELLED, GenerationState.FAILED, GenerationState.COMPLETED)) {
            val rows = model.build(listOf(tool, progress), state, "turn")
            val run = assertIs<TimelineDisplayItem.Execution>(rows.first()).run
            val step = assertIs<ExecutionStep.ToolCall>(run.steps.single())
            assertFalse(run.isStreaming, "任务状态为 $state")
            assertFalse(step.entryIsStreaming)
            assertEquals(NativeExecutionStatus.UNKNOWN, step.block.executionStatus)
            assertEquals(progress, assertIs<TimelineDisplayItem.Single>(rows.last()).entry)
        }
    }

    @Test
    fun 进行中的混合播报遇到后续独立工具事实时不跳到工具下方() {
        val early = assistantRow("early", "<think>检查</think>先查资料").copy(orderSequence = 1)
        val later = toolRow().copy(executionFact = true, orderSequence = 2)
        val model = TimelineDisplayModel()
        val view = TimelineRowPresentation()
        val current = view.separateAnswers(model.build(listOf(early, later), GenerationState.RUNNING, "turn"))
        assertEquals(3, current.size)
        val bubble = assertIs<TimelineDisplayItem.Single>(current[1])
        assertEquals("先查资料", bubble.entry.text.substring(requireNotNull(bubble.bodyRange)))
        val final = assistantRow("result", "找到资料").copy(replyPhase = ReplyPhase.FINAL)
        val closed = view.separateAnswers(model.build(listOf(early, later, final), GenerationState.COMPLETED, "turn"))
        assertEquals(current.map { it.key }, closed.take(3).map { it.key })
    }

    @Test
    fun 附带文件的过程正文始终在卡外且附件只展示一次() {
        val draft = TimelineAttachment("report", "报告.pdf", "application/pdf")
        val progress = assistantRow("progress", "暂存完成").copy(replyPhase = ReplyPhase.PROGRESS, attachments = listOf(draft))
        val mixed = progress.copy(reasoning = listOf(MessageReasoning("thought", "检查", 0, true)))
        for (item in listOf(progress, progress.copy(executionSteps = toolRow().executionSteps), mixed)) {
            val nextTool = assistantRow("next", "<tool_call name=\"review\">检查</tool_call>")
            val rows = TimelineRowPresentation().separateAnswers(TimelineDisplayModel().build(listOf(item, nextTool)))
            val bubble = rows.filterIsInstance<TimelineDisplayItem.Single>().single { it.isProcessReply }
            assertEquals(progress.text, bubble.entry.text)
            assertTrue(rows.indexOf(bubble) < rows.lastIndex)
            val steps = rows.filterIsInstance<TimelineDisplayItem.Execution>().flatMap { it.run.steps }
            val attachments = steps.filterIsInstance<ExecutionStep.Attachments>().flatMap { it.entry.attachments }
            assertEquals(listOf(draft), attachments + bubble.entry.attachments.filter { bubble.bodyRange == null })
            assertTrue(steps.none { it is ExecutionStep.Narrative })
        }
    }

    @Test
    fun 未标注阶段的过程附件有正文时随气泡展示且不单独成卡() {
        val pdf = TimelineAttachment("report", "报告.pdf", "application/pdf")
        val file = assistantRow("report", "").copy(attachments = listOf(pdf), replyPhase = ReplyPhase.UNKNOWN)
        val model = TimelineDisplayModel()
        val presentation = TimelineRowPresentation()
        val before = presentation.separateAnswers(model.build(listOf(file, toolRow())))
        val steps = assertIs<TimelineDisplayItem.Execution>(before.single()).run.steps
        assertEquals(listOf(pdf), assertIs<ExecutionStep.Attachments>(steps.first()).entry.attachments)
        assertIs<ExecutionStep.ToolCall>(steps.last())

        val progress = file.copy(text = "先看这份报告")
        val after = presentation.separateAnswers(model.build(listOf(progress, toolRow())))
        assertEquals(2, after.size)
        val bubble = assertIs<TimelineDisplayItem.Single>(after.first())
        assertTrue(bubble.isProcessReply)
        assertEquals(progress, bubble.entry)
        assertNull(bubble.bodyRange)
        assertIs<ExecutionStep.ToolCall>(assertIs<TimelineDisplayItem.Execution>(after.last()).run.steps.single())
    }

    @Test
    fun 聚合消息内的正文和分段遇到重名用户消息仍保留唯一列表键() {
        val mixed = assistantRow("mixed", "<think>检查</think>正在读取<tool_call name=\"read\">读取</tool_call>读取完成")
        val model = TimelineDisplayModel()
        val presentation = TimelineRowPresentation()
        val initial = presentation.separateAnswers(model.build(listOf(mixed)))
        val bubble = initial.filterIsInstance<TimelineDisplayItem.Single>().single { it.isProcessReply }
        val part = initial.filterIsInstance<TimelineDisplayItem.Execution>().last().run.segmentKey
        val user = assistantRow(bubble.key, "继续核对").copy(sender = "user", isUser = true, generationId = null)
        val next = assistantRow(part, "<think>继续</think>").copy(generationId = "next")
        val rows = presentation.separateAnswers(model.build(listOf(mixed, user, next)))
        assertEquals(6, rows.size)
        assertEquals(user.key, rows[4].key)
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
        assertEquals(3, rows.filterIsInstance<TimelineDisplayItem.Execution>().map { it.run.segmentKey }.toSet().size)
    }

    @Test
    fun `宿主终答编号与过程行撞名时仍各自保有唯一的列表键`() {
        val note = toolRow()
        val answer = assistantRow("turn-process-row:prepare", "The source is intact.").copy(replyPhase = ReplyPhase.FINAL)
        val groupedItems = TimelineDisplayModel().build(listOf(note, answer), GenerationState.COMPLETED, "turn")
        val rows = TimelineRowPresentation().separateAnswers(groupedItems)

        val process = assertIs<TimelineDisplayItem.Execution>(rows[0])
        val reply = assertIs<TimelineDisplayItem.Single>(rows[1])
        assertEquals(answer.key, reply.key)
        assertEquals(answer, reply.entry)
        assertTrue(process.key != reply.key, "过程行与终答需要各自的列表键")
    }

    @Test
    fun `流式回复确认和用户回显撞名时仍保留气泡键及已分配的过程键`() {
        val model = TimelineDisplayModel()
        val presentation = TimelineRowPresentation()
        val note = toolRow()
        val live = assistantRow("turn-process-row:prepare", "The source is intact.").copy(
            isStreaming = true,
            localPlaceholder = true,
        )
        val liveRows = presentation.separateAnswers(model.build(listOf(note, live), GenerationState.RUNNING, "turn"))
        val firstProcessKey = assertIs<TimelineDisplayItem.Execution>(liveRows.first()).key
        val user = assistantRow(firstProcessKey, "Continue.").copy(
            sender = "user",
            isUser = true,
            generationId = null,
            clientMessageId = ClientMessageId("submission"),
            localPlaceholder = true,
        )
        val answer = live.copy(key = "host-answer", isStreaming = false, localPlaceholder = false, replyPhase = ReplyPhase.FINAL)
        val withConflict = presentation.separateAnswers(
            model.build(listOf(note, answer, user), GenerationState.COMPLETED, "turn"),
        )
        val processKey = assertIs<TimelineDisplayItem.Execution>(withConflict[0]).key
        val reply = assertIs<TimelineDisplayItem.Single>(withConflict[1])
        assertEquals(answer.key, reply.entry.key)
        assertEquals(live.key, reply.key)
        assertEquals(user.key, withConflict[2].key)
        assertEquals(3, withConflict.map { it.key }.toSet().size)

        val echoed = user.copy(key = "host-user", localPlaceholder = false)
        val confirmed = presentation.separateAnswers(
            model.build(listOf(note, answer, echoed), GenerationState.COMPLETED, "turn"),
        )
        assertEquals(withConflict.map { it.key }, confirmed.map { it.key })
        assertEquals(echoed.key, assertIs<TimelineDisplayItem.Single>(confirmed[2]).entry.key)

        val withoutConflict = presentation.separateAnswers(
            model.build(listOf(note, answer), GenerationState.COMPLETED, "turn"),
        )
        assertEquals(listOf(processKey, live.key), withoutConflict.map { it.key })
    }

    @Test
    fun `实时九次归档七次或实时五次归档五次均只保留原调用及外置终答`() {
        for ((count, overlap) in listOf(9 to 7, 5 to 5)) {
            val calls = (1..count).map { NativeExecutionStep("call-$it", "start-$it", "read", "file-$it") }
            val live = assistantRow("stream", "").copy(executionSteps = calls)
            val archive = assistantRow("archive", "").copy(
                generationId = "history-turn:4",
                executionSteps = calls.takeLast(overlap).map { it.copy(eventId = "saved-${it.stepId}", output = "ok") },
            )
            val answer = assistantRow("answer", "Report.").copy(replyPhase = ReplyPhase.FINAL)
            val items = TimelineDisplayModel().build(listOf(live, archive, answer), GenerationState.COMPLETED, "turn")

            assertEquals(2, items.size)
            val run = assertIs<TimelineDisplayItem.Execution>(items.first()).run
            assertEquals(count, run.toolCallCount)
            assertEquals(calls.map { it.stepId }, run.steps.map { assertIs<ExecutionStep.ToolCall>(it).nativeStepId })
            assertEquals(answer.text, assertIs<TimelineDisplayItem.Single>(items.last()).entry.text)
        }
    }

    @Test
    fun `旧格式与结构化空思考不会生成过程卡`() {
        val legacy = assistantRow("legacy", "<think>   </think>\n\nHere is the result.")
        val native = assistantRow("native", "").copy(
            reasoning = listOf(MessageReasoning("hidden", "<system-reminder>private</system-reminder>", 0, false)),
            isStreaming = true,
        )
        val items = TimelineDisplayModel().build(
            listOf(legacy, native),
        )

        assertEquals("legacy", assertIs<TimelineDisplayItem.Single>(items.single()).entry.key)
    }

    @Test
    fun `同轮播报遇到执行步骤后仍保留原气泡且无终答占位`() {
        val model = TimelineDisplayModel()
        val note = assistantRow("note", "I will check the source.").copy(isStreaming = true)
        val reading = assistantRow("tool", "<tool_call name=\"read\"><command>read source</command></tool_call>")

        assertEquals(note.text, assertIs<TimelineDisplayItem.Single>(model.build(listOf(note)).single()).entry.text)
        val after = model.build(listOf(note.copy(isStreaming = false), reading), GenerationState.COMPLETED, "turn")
        val reply = assertIs<TimelineDisplayItem.Single>(after[0])
        assertEquals(note.key, reply.key)
        assertEquals(note.text, reply.entry.text)
        val run = assertIs<TimelineDisplayItem.Execution>(after[1]).run
        assertIs<ExecutionStep.ToolCall>(run.steps.single())
        assertFalse(run.hasFinalAnswer)
    }

    @Test
    fun `明确播报和终答各自保留归属`() {
        val model = TimelineDisplayModel()
        val note = assistantRow("note", "Checking the source.").copy(replyPhase = ReplyPhase.PROGRESS)
        val final = assistantRow("final", "The source is intact.").copy(replyPhase = ReplyPhase.FINAL)
        val thought = assistantRow("thought", "<think>Verify seal.</think>")
        val after = model.build(listOf(note, final, thought), GenerationState.COMPLETED, "turn")

        val narrative = assertIs<TimelineDisplayItem.Single>(after[0])
        assertEquals(note, narrative.entry)
        val run = assertIs<TimelineDisplayItem.Execution>(after[1]).run
        assertIs<ExecutionStep.Thought>(run.steps.single())
        assertEquals(final.text, assertIs<TimelineBlock.Paragraph>(run.finalBlocks.single()).text)
    }

    @Test
    fun `提问锚点把同一轮的两段工具按原位置隔开`() {
        val first = assistantRow("tool-a", "<tool_call name=\"read\"><command>first</command></tool_call>")
        val second = assistantRow("tool-b", "<tool_call name=\"write\"><command>second</command></tool_call>")
        val form = AgentQuestionForm(questions = listOf(AgentQuestionItem("q", "Which file?")))
        val question = AgentQuestionCard(AgentQuestionId("question"), "thread", form, 1L, anchorMessageId = first.key)

        val after = TimelineDisplayModel().build(
            entries = listOf(first, second), threadId = "thread", agentQuestions = listOf(question),
        )

        assertEquals(3, after.size)
        assertEquals("read", assertIs<TimelineDisplayItem.Execution>(after[0]).run.steps.single().let {
            (it as ExecutionStep.ToolCall).block.toolName
        })
        assertEquals(question, assertIs<TimelineDisplayItem.Question>(after[1]).card)
        assertEquals("write", assertIs<TimelineDisplayItem.Execution>(after[2]).run.steps.single().let {
            (it as ExecutionStep.ToolCall).block.toolName
        })
    }

    @Test
    fun `离线缺少提问卡时已保存的边界仍分开同轮工具`() {
        val first = assistantRow("tool-a", "<tool_call name=\"read\"><command>first</command></tool_call>")
            .copy(endsExecutionSegment = true)
        val second = assistantRow("tool-b", "<tool_call name=\"write\"><command>second</command></tool_call>")

        val items = TimelineDisplayModel().build(listOf(first, second), GenerationState.COMPLETED, "turn")

        assertEquals(listOf("read", "write"), items.map { item ->
            val run = assertIs<TimelineDisplayItem.Execution>(item).run
            assertIs<ExecutionStep.ToolCall>(run.steps.single()).block.toolName
        })
    }

    @Test
    fun `末尾的空思考不改变终答附件归属`() {
        val first = assistantRow("tool", "<think>Prepare the report.</think>")
        val attachment = TimelineAttachment(draftId = "report", filename = "report.png", mediaType = "image/png")
        val lastReply = assistantRow("report", "").copy(attachments = listOf(attachment))
        val silent = assistantRow("empty", "<think> </think>")
        val items = TimelineDisplayModel().build(
            listOf(first, lastReply, silent), GenerationState.COMPLETED, "turn",
        )

        val process = assertIs<TimelineDisplayItem.Execution>(items.single()).run
        assertTrue(process.hasFinalAnswer)
        assertEquals(lastReply.attachments, process.finalEntry.attachments)
        assertTrue(process.steps.filterIsInstance<ExecutionStep.Attachments>().isEmpty())
    }
}

private fun toolRow() = assistantRow("prepare", "").copy(
    executionSteps = listOf(NativeExecutionStep("read", "event", "read_file", "{}")),
)

private fun assistantRow(key: String, text: String) = TimelineEntry(
    key = key,
    sender = "assistant",
    text = text,
    isUser = false,
    timestamp = 1L,
    pendingAcceptance = false,
    batchGroupId = null,
    generationId = "turn",
)
