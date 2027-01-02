package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.workbench.TimelineDisplayItem
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchAgentQuestionsTest {
    @Test fun 同一位置的原生邀请优先于正文问卷且不能用旧动作绕过() =
        verifyNativePriority(card("a").copy(anchorMessageId = "reply"))

    @Test fun 重连恢复的原生迟答缺少消息位置仍优先于正文问卷() =
        verifyNativePriority(card("a").copy(nextTurn = true))

    private fun verifyNativePriority(native: AgentQuestionCard) = runTest {
        val text = """<ask_user_question>{"questions":[{"id":"q","question":"填写回复"}]}</ask_user_question>"""
        val host = QuestionRepository().apply {
            history = listOf(TimelineMessage("reply", "assistant", listOf(MessagePart.Text(text)), 5L))
        }
        val controller = WorkbenchController(backgroundScope, host, catalog, { identity }, restoreLastThread = false)
        try {
            controller.openThread("a")
            runCurrent()
            val state = controller.state.value
            val rows = (state.displayedTimeline as Loadable.Ready).value
            val model = TimelineDisplayModel()
            val original = model.build(rows, threadId = "a").single() as TimelineDisplayItem.Single
            val id = original.entry.replyQuestions.single().card.id
            host.cards("a").value = listOf(native)
            runCurrent()
            val action = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q", customText = "继续")))
            controller.submitQuestionAction("a", state.timelineRequestEpoch, id, action)
            runCurrent()
            assertTrue(host.sent.isEmpty())
            val items = model.build(rows, threadId = "a", agentQuestions = listOf(native))
            assertEquals(native, items.filterIsInstance<TimelineDisplayItem.Question>().single().card)
            assertTrue(items.filterIsInstance<TimelineDisplayItem.Single>().none { item ->
                item.entry.replyQuestions.any { it.card.canSubmit }
            })
        } finally { controller.close() }
    }

    @Test fun 正文提问只向原会话续发一次并保留输入栏草稿() = runTest {
        val text = """<ask_user_question>{"questions":[{"id":"q","question":"怎么处理？",
            "options":[{"label":"保留"},{"label":"重新配置"}]}]}</ask_user_question>"""
        val host = QuestionRepository().apply {
            history = listOf(TimelineMessage("final", "assistant", listOf(MessagePart.Text(text)), 5L))
        }
        val controller = WorkbenchController(backgroundScope, host, catalog, { identity }, restoreLastThread = false)
        try {
            controller.openThread("a")
            runCurrent()
            controller.editDraft("还没写完的草稿")
            val state = controller.state.value
            val rows = (state.displayedTimeline as Loadable.Ready).value
            val item = TimelineDisplayModel().build(rows, state.generation, threadId = "a").single() as TimelineDisplayItem.Single
            val id = item.entry.replyQuestions.single().card.id
            val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q", listOf("保留"))))
            fun submit() = controller.submitQuestionAction("a", state.timelineRequestEpoch, id, answer)
            submit()
            submit()
            runCurrent()
            assertEquals(listOf("a" to "怎么处理？\n保留"), host.sent)
            assertEquals("还没写完的草稿", controller.state.value.draft)
            assertTrue(host.actions.isEmpty())
            controller.openThread("b")
            runCurrent()
            submit()
            runCurrent()
            assertEquals(1, host.sent.size)
        } finally { controller.close() }
    }

    @Test fun `选中会话观察权威卡片且旧代次不会提交`() = runTest {
        val repository = QuestionRepository()
        val controller = WorkbenchController(
            backgroundScope, repository, catalog, { identity }, restoreLastThread = false, clock = { 100L },
        )
        val a = card("a")
        val b = card("b")
        repository.cards("a").value = listOf(a, b)
        repository.cards("b").value = listOf(b)
        val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q", customText = "答复")))
        try {
            runCurrent()
            assertTrue(repository.observed.isEmpty())
            controller.openThread("a")
            runCurrent()
            val epochA = controller.state.value.timelineRequestEpoch
            assertEquals(listOf("a"), repository.observed)
            assertEquals(listOf(a), controller.state.value.agentQuestions)
            controller.openThread("b")
            assertTrue(controller.state.value.agentQuestions.isEmpty())
            runCurrent()
            val epochB = controller.state.value.timelineRequestEpoch
            repository.cards("a").value = listOf(a.copy(state = AgentQuestionState.CANCELLED))
            controller.submitQuestionAction("a", epochA, a.id, answer)
            controller.submitQuestionAction("b", epochA, b.id, answer)
            controller.submitQuestionAction("b", epochB, b.id, AgentQuestionAction.Answer(emptyList()))
            controller.submitQuestionAction("b", epochB, b.id, AgentQuestionAction.Cancel)
            runCurrent()
            assertEquals(listOf(b), controller.state.value.agentQuestions)
            assertTrue(repository.actions.isEmpty())

            verifyCurrentQuestion(controller, repository, b, epochB, answer)

            controller.openThread("a")
            repository.cards("a").value = listOf(a)
            runCurrent()
            controller.submitQuestionAction("a", epochA, a.id, answer)
            assertEquals(2, repository.actions.size)
            assertEquals(listOf("a", "b", "a"), repository.observed)
        } finally {
            controller.close()
        }
    }

    private fun kotlinx.coroutines.test.TestScope.verifyCurrentQuestion(
        controller: WorkbenchController,
        repository: QuestionRepository,
        b: AgentQuestionCard,
        epochB: Long,
        answer: AgentQuestionAction,
    ) {
        controller.setRemoteConversationOnline(false)
        controller.submitQuestionAction("b", epochB, b.id, answer)
        controller.setRemoteConversationOnline(true)
        repository.cards("b").value = listOf(b.copy(deadlineAtMillis = 100L))
        runCurrent()
        controller.submitQuestionAction("b", epochB, b.id, answer)
        assertTrue(repository.actions.isEmpty())

        repository.cards("b").value = listOf(b.copy(canCancel = true))
        runCurrent()
        controller.submitQuestionAction("b", epochB, b.id, answer)
        runCurrent()
        assertEquals(listOf(Triple("b", b.id, answer)), repository.actions)
        // 仓储返回认领成功时，卡片仍等待权威帧。
        assertEquals(AgentQuestionState.PENDING, controller.state.value.agentQuestions.single().state)
        val queued = b.copy(state = AgentQuestionState.QUEUED, nextTurn = true, canSubmit = false)
        repository.cards("b").value = listOf(queued)
        runCurrent()
        assertEquals(listOf(queued), controller.state.value.agentQuestions)
        controller.submitQuestionAction("b", epochB, b.id, answer)
        assertEquals(1, repository.actions.size)
        repository.cards("b").value = listOf(queued.copy(canSubmit = true))
        runCurrent()
        controller.submitQuestionAction("b", epochB, b.id, answer)
        assertEquals(2, repository.actions.size)
    }

    private class QuestionRepository : ConversationRepository {
        var history = emptyList<TimelineMessage>()
        val sent = mutableListOf<Pair<String, String>>()
        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
            sent += conversationId to message.text
            return MessageAcceptance("accepted", message.clientMessageId.value)
        }
        val observed = mutableListOf<String>()
        val actions = mutableListOf<Triple<String, AgentQuestionId, AgentQuestionAction>>()
        private val questionFlows = mutableMapOf<String, MutableStateFlow<List<AgentQuestionCard>>>()
        fun cards(id: String) = questionFlows.getOrPut(id) { MutableStateFlow(emptyList()) }
        override fun observeAgentQuestions(conversationId: String) = cards(conversationId).also { observed += conversationId }
        override suspend fun submitQuestionAction(conversationId: String, questionId: AgentQuestionId, action: AgentQuestionAction): Boolean {
            actions += Triple(conversationId, questionId, action)
            return true
        }
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("本用例不会创建会话")
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(history, null)
        override suspend fun submitBatch(batch: MessageBatch) = error("本用例不会发送批次")
        override suspend fun submitMessage(message: OutgoingMessage) = error("问答不能转成聊天消息")
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }

    private val identity = ConversationScope("profile", "gateway", "account", "install")
    private val catalog = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
    }

    private fun card(conversationId: String) = AgentQuestionCard(
        AgentQuestionId("same-question-id"), conversationId,
        AgentQuestionForm(questions = listOf(AgentQuestionItem("q", "填写回复"))), requestedAt = 1L, canSubmit = true,
    )
}
