package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentQuestionTimelineTest {
    @Test fun `问答独立于流式执行段并按会话过滤`() {
        val user = TimelineEntry("user", "user", "执行任务", true, 1L, false, null)
        val live = TimelineEntry(
            "live", "assistant", "正在处理", false, 3L, false, null, isStreaming = true, generationId = "turn",
            executionSteps = listOf(NativeExecutionStep("step", "event", "read_file", "{}", status = NativeExecutionStatus.RUNNING)),
        )
        val messages = TimelineDisplayModel().build(listOf(user, live), GenerationState.RUNNING, "turn")
        val form = AgentQuestionForm(questions = listOf(AgentQuestionItem("q", "请回答")))
        val question = AgentQuestionCard(AgentQuestionId("question"), "current", form, requestedAt = 2L)
        val other = question.copy(conversationId = "other")
        val model = TimelineDisplayModel()
        val output = model.build(
            listOf(user, live), GenerationState.RUNNING, "turn", threadId = "current", agentQuestions = listOf(question, other),
        )
        assertTrue(messages.any { it is TimelineDisplayItem.Execution && it.run.isStreaming })
        assertEquals(messages, output.filterNot { it is TimelineDisplayItem.Question })
        assertEquals(1, output.count { it is TimelineDisplayItem.Question })
        assertEquals(question, (output[1] as TimelineDisplayItem.Question).card)
        val settled = model.build(
            listOf(user, live), GenerationState.RUNNING, "turn", threadId = "current",
            agentQuestions = listOf(question.copy(state = AgentQuestionState.ANSWERED)),
        )
        assertEquals(output[1].key, settled[1].key)
        assertEquals(messages, model.build(listOf(user, live), GenerationState.RUNNING, "turn", agentQuestions = listOf(question)))
    }
}
