package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TimelineContractDisplayTest {
    @Test
    fun `宿主终答编号与过程行撞名时仍各自保有唯一的列表键`() {
        val note = assistantRow("prepare", "Checking the source.").copy(replyPhase = ReplyPhase.PROGRESS)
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
        val note = assistantRow("prepare", "Checking the source.").copy(replyPhase = ReplyPhase.PROGRESS)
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
    fun `同轮播报遇到执行步骤后归入过程卡且无终答占位`() {
        val model = TimelineDisplayModel()
        val note = assistantRow("note", "I will check the source.").copy(isStreaming = true)
        val reading = assistantRow("tool", "<tool_call name=\"read\"><command>read source</command></tool_call>")

        assertEquals(note.text, assertIs<TimelineDisplayItem.Single>(model.build(listOf(note)).single()).entry.text)
        val after = model.build(listOf(note.copy(isStreaming = false), reading), GenerationState.COMPLETED, "turn")
        val run = assertIs<TimelineDisplayItem.Execution>(after.single()).run
        assertTrue(run.steps[0] is ExecutionStep.Narrative)
        assertTrue(run.steps[1] is ExecutionStep.ToolCall)
        assertFalse(run.hasFinalAnswer)
    }

    @Test
    fun `明确播报和终答各自保留归属`() {
        val model = TimelineDisplayModel()
        val note = assistantRow("note", "Checking the source.").copy(replyPhase = ReplyPhase.PROGRESS)
        val final = assistantRow("final", "The source is intact.").copy(replyPhase = ReplyPhase.FINAL)
        val thought = assistantRow("thought", "<think>Verify seal.</think>")
        val after = model.build(listOf(note, final, thought), GenerationState.COMPLETED, "turn")

        val run = assertIs<TimelineDisplayItem.Execution>(after.single()).run
        val narrative = assertIs<ExecutionStep.Narrative>(run.steps[0])
        assertEquals(note.text, assertIs<TimelineBlock.Paragraph>(narrative.block).text)
        assertIs<ExecutionStep.Thought>(run.steps[1])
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
