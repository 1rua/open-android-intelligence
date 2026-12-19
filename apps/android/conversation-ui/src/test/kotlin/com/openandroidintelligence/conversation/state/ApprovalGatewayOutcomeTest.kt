package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.ApprovalSeverity
import com.openandroidintelligence.conversation.model.ApprovalSubmissionOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionResult
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ApprovalGatewayOutcomeTest : ApprovalStateMachineFixture() {
    @Test
    fun aGatewayAlreadySettledElsewhereIsReportedNotRewritten() = runWorkbench {
        val repository = FakeRepository().apply {
            submissionOutcome = ApprovalSubmissionOutcome.ALREADY_RESOLVED
            recordedChoice = ApprovalChoice.DENY
        }
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()

        val answered = cardRow(controller)!!.approval
        assertTrue(answered is ApprovalCardState.Resolved, "他处已决的卡片必须显示 Gateway 记录的结果：$answered")
        assertEquals(ApprovalOutcome.DENIED, (answered as ApprovalCardState.Resolved).outcome)
    }

    @Test
    fun aGatewayWithoutTheCapabilityGetsNoCardAndSaysSo() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository, supportsApprovalCards = false)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()

        assertNull(
            cardRow(controller),
            "不支持卡片的网关不得画出卡片：一张按钮点不动的卡片等于伪造了一个不存在的能力",
        )
        assertTrue(repository.decisions.isEmpty(), "没有决策端点的 Gateway 不得被假装提交")
        assertTrue(
            controller.state.value.notice.orEmpty().contains(ApprovalNotices.UNSUPPORTED),
            "不支持必须明示：${controller.state.value.notice}",
        )
        assertFalse(controller.state.value.approvalCardsSupported)
    }

    @Test
    fun anUnrenderableApprovalStaysPendingAsTextAndNeverSubmitsADecision() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository, supportsApprovalCards = false)
        advanceUntilIdle()
        repository.events.emit(
            VerifiedConversationEvent.ApprovalTextFallback(
                eventId = "fallback",
                occurredAt = REQUESTED_AT,
                conversationId = ConversationId(THREAD_ID),
                approvalId = ApprovalId(APPROVAL_ID),
                command = "rm -rf /tmp/dangerous_test_backup",
                reason = "清理测试备份",
                commands = listOf("/approve", "/deny"),
                diagnosticCode = "APPROVAL_PAYLOAD_INVALID",
            ),
        )
        advanceUntilIdle()

        val fallback = cardRow(controller)!!.approval
        assertTrue(fallback is ApprovalCardState.TextOnly, "解析失败必须保留待审批文本：$fallback")
        assertEquals(listOf("/approve", "/deny"), (fallback as ApprovalCardState.TextOnly).commands)
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.DENY)
        advanceUntilIdle()
        assertTrue(repository.decisions.isEmpty(), "UI 失败不得自动提交拒绝或批准")
        assertTrue(cardRow(controller)!!.approval is ApprovalCardState.TextOnly)

        repository.events.emit(resolved(outcome = ApprovalOutcome.DENIED))
        advanceUntilIdle()
        val settled = cardRow(controller)!!.approval
        assertTrue(settled is ApprovalCardState.Resolved, "后端终态仍必须落定文本审批：$settled")
        assertEquals(ApprovalOutcome.DENIED, (settled as ApprovalCardState.Resolved).outcome)
    }

    @Test
    fun anApprovalTheGatewayDoesNotKnowIsNotClaimedAsWithdrawn() = runWorkbench {
        val repository = FakeRepository().apply { submissionOutcome = ApprovalSubmissionOutcome.NOT_FOUND }
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()

        val answered = cardRow(controller)!!.approval
        assertTrue(answered is ApprovalCardState.Resolved, "无论如何这张卡片不能继续可点：$answered")
        assertEquals(
            ApprovalOutcome.UNKNOWN,
            (answered as ApprovalCardState.Resolved).outcome,
            "网关不认识这个审批时，命令的下场是本机未知的，不得替它宣称已撤回",
        )
    }

    @Test
    fun aSettledVerdictTheGatewayNamesIsShownInsteadOfUnknown() = runWorkbench {
        val repository = FakeRepository().apply {
            submissionOutcome = ApprovalSubmissionOutcome.ALREADY_RESOLVED
            recordedChoice = null
            recordedOutcome = ApprovalOutcome.TIMED_OUT
        }
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()

        val answered = cardRow(controller)!!.approval
        assertTrue(answered is ApprovalCardState.Resolved, "网关给出的终态必须直接落到卡片上：$answered")
        assertEquals(ApprovalOutcome.TIMED_OUT, (answered as ApprovalCardState.Resolved).outcome)
    }

    @Test
    fun anUnknownVerdictIsCorrectedByTheGatewaysOwnEvent() = runWorkbench {
        val repository = FakeRepository().apply {
            submissionOutcome = ApprovalSubmissionOutcome.ALREADY_RESOLVED
            recordedChoice = null
        }
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()
        assertEquals(ApprovalOutcome.UNKNOWN, (cardRow(controller)?.approval as ApprovalCardState.Resolved).outcome)

        repository.events.emit(resolved(outcome = ApprovalOutcome.TIMED_OUT))
        advanceUntilIdle()

        assertEquals(
            ApprovalOutcome.TIMED_OUT,
            (cardRow(controller)!!.approval as ApprovalCardState.Resolved).outcome,
            "「未知」不是终态：网关随后给出的事实必须能落到卡片上",
        )
    }

    @Test
    fun `权威回执直接落定并使用服务端时间`() = runWorkbench {
        val repository = FakeRepository().apply {
            recordedOutcome = ApprovalOutcome.DENIED
            recordedAt = REQUESTED_AT + 7_000L
        }
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()
        val card = cardRow(controller)?.approval as ApprovalCardState.Resolved
        assertEquals(ApprovalOutcome.DENIED, card.outcome)
        assertEquals(repository.recordedAt, card.decidedAt)
    }

    @Test
    fun `提交结果未知时禁止重发并允许后续事件落定`() = runWorkbench {
        val repository = FakeRepository().apply { submissionOutcome = ApprovalSubmissionOutcome.OUTCOME_UNKNOWN }
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()
        assertEquals(ApprovalOutcome.UNKNOWN, (cardRow(controller)?.approval as ApprovalCardState.Resolved).outcome)
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.DENY)
        assertEquals(1, repository.decisions.size)
        repository.events.emit(resolved(outcome = ApprovalOutcome.DENIED))
        advanceUntilIdle()
        assertEquals(ApprovalOutcome.DENIED, (cardRow(controller)?.approval as ApprovalCardState.Resolved).outcome)
    }

    @Test
    fun `事件先落定时迟到的提交失败不重新开放卡片`() = runWorkbench {
        val receipt = CompletableDeferred<ApprovalSubmissionResult>()
        val repository = FakeRepository().apply { pendingReceipt = receipt }
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()
        assertTrue(cardRow(controller)?.approval is ApprovalCardState.Submitting)
        repository.events.emit(resolved(outcome = ApprovalOutcome.DENIED))
        advanceUntilIdle()
        receipt.complete(ApprovalSubmissionResult(ApprovalSubmissionOutcome.FAILED))
        advanceUntilIdle()
        assertEquals(ApprovalOutcome.DENIED, (cardRow(controller)?.approval as ApprovalCardState.Resolved).outcome)
        assertNull(controller.state.value.notice)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
abstract class ApprovalStateMachineFixture {
    internal val opened = mutableListOf<WorkbenchController>()

    /** 每个用例都有独立的网关时钟，推进它来验证超时。 */
    internal var now = REQUESTED_AT

    internal fun runWorkbench(body: suspend kotlinx.coroutines.test.TestScope.() -> Unit) = runTest {
        now = REQUESTED_AT
        try {
            body()
        } finally {
            opened.forEach { it.cancel() }
            opened.clear()
        }
    }

    internal fun kotlinx.coroutines.test.TestScope.controller(
        repository: ConversationRepository,
        supportsApprovalCards: Boolean = true,
    ): WorkbenchController = WorkbenchController(
        scope = this,
        repository = repository,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        scopeFactory = { ConversationScope("profile", "gateway", "account", "install") },
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        newConversationTimeouts = WorkbenchController.NewConversationTimeouts(enabled = false),
        supportsApprovalCards = supportsApprovalCards,
        clock = { now },
    ).also { opened += it }

    internal fun requested(
        approvalId: String = APPROVAL_ID,
        eventId: String = "evt_requested",
        requestedAt: Long = REQUESTED_AT,
        options: List<ApprovalOption> = DEFAULT_OPTIONS,
    ): VerifiedConversationEvent.ApprovalRequested = VerifiedConversationEvent.ApprovalRequested(
        eventId = eventId,
        occurredAt = requestedAt,
        request = ApprovalRequest(
            approvalId = ApprovalId(approvalId),
            conversationId = ConversationId(THREAD_ID),
            command = "python3 -c \"print(1)\"",
            reason = "内联解释器执行",
            severity = ApprovalSeverity.ELEVATED,
            options = options,
            timeoutSeconds = TIMEOUT_SECONDS,
            requestedAt = requestedAt,
        ),
        conversationId = ConversationId(THREAD_ID),
    )

    internal fun resolved(
        approvalId: String = APPROVAL_ID,
        outcome: ApprovalOutcome,
        eventId: String = "evt_resolved_$outcome",
        decidedAt: Long = REQUESTED_AT + 5_000L,
    ): VerifiedConversationEvent.ApprovalResolved = VerifiedConversationEvent.ApprovalResolved(
        eventId = eventId,
        occurredAt = decidedAt,
        approvalId = ApprovalId(approvalId),
        outcome = outcome,
        decidedAt = decidedAt,
        conversationId = ConversationId(THREAD_ID),
    )

    internal fun cardRow(controller: WorkbenchController, approvalId: String = APPROVAL_ID): TimelineEntry? {
        val timeline = controller.state.value.timeline
        assertTrue(timeline is Loadable.Ready, "时间线必须已就绪：$timeline")
        val rows = (timeline as Loadable.Ready).value
        return rows.firstOrNull { it.approval?.request?.approvalId?.value == approvalId }
    }

    internal class FakeRepository : ConversationRepository {
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        val decisions = mutableListOf<Pair<String, ApprovalChoice>>()
        var submissionOutcome: ApprovalSubmissionOutcome = ApprovalSubmissionOutcome.SUBMITTED
        var recordedChoice: ApprovalChoice? = ApprovalChoice.ONCE

        /** The terminal verdict the Gateway already had, when it names one. */
        var recordedOutcome: ApprovalOutcome? = null
        var recordedAt: Long? = null
        var pendingReceipt: CompletableDeferred<ApprovalSubmissionResult>? = null

        override suspend fun listConversations(
            scope: ConversationScope,
            page: PageRequest,
        ): ConversationPage = ConversationPage(
            listOf(
                // `updatedAt` decides which thread the workbench opens by itself,
                // so the approval's own conversation has to be the most recent
                // one — otherwise every card below is filtered out as belonging
                // to a thread the user is not looking at.
                ConversationSummary(ConversationId(THREAD_ID), "审批会话", 2L),
                ConversationSummary(ConversationId(OTHER_THREAD_ID), "另一个会话", 1L),
            ),
            null,
        )

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation =
            Conversation(ConversationId(clientConversationId), "", 0L)

        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage =
            TimelinePage(
                listOf(
                    TimelineMessage(
                        id = "msg_seed_$conversationId",
                        sender = "user",
                        parts = listOf(MessagePart.Text("开场")),
                        timestamp = 1L,
                        conversationId = ConversationId(conversationId),
                    ),
                ),
                null,
            )

        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance =
            BatchAcceptance(batch.batchId, emptyMap())

        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance =
            MessageAcceptance("msg_server", message.clientMessageId.value)

        override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = events

        override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)

        override suspend fun submitApprovalDecision(
            approvalId: ApprovalId,
            choice: ApprovalChoice,
        ): ApprovalSubmissionResult {
            decisions += approvalId.value to choice
            pendingReceipt?.let { return it.await() }
            return ApprovalSubmissionResult(
                outcome = submissionOutcome,
                choice = if (submissionOutcome == ApprovalSubmissionOutcome.SUBMITTED) choice else recordedChoice,
                settledOutcome = recordedOutcome,
                decidedAt = recordedAt,
            )
        }
    }

    internal companion object {
        const val THREAD_ID = "conv_approval"
        const val OTHER_THREAD_ID = "conv_other"
        const val APPROVAL_ID = "apr_1"
        const val REQUESTED_AT = 1_780_000_000_000L
        const val TIMEOUT_SECONDS = 300L

        val DEFAULT_OPTIONS = listOf(
            ApprovalOption(ApprovalChoice.ONCE, style = ApprovalOptionStyle.PRIMARY),
            ApprovalOption(ApprovalChoice.ALWAYS, style = ApprovalOptionStyle.SECONDARY),
            ApprovalOption(ApprovalChoice.DENY, style = ApprovalOptionStyle.DANGER),
        )
    }
}
