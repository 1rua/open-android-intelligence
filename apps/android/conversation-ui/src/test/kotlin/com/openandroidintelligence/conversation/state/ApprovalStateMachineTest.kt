package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 通过真实控制器验证卡片生命周期。只有网关可决定最终结果，回放和切换会话都不能重新打开已处理的审批。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ApprovalStateMachineTest : ApprovalStateMachineFixture() {
    @Test
    fun theCountdownIsDerivedFromTheGatewaysOwnDeadline() {
        // The card ticks this once a second; the number it shows is a function of
        // the Gateway's timestamps, which is what makes leaving the thread and
        // coming back resume the same remaining time.
        val request = requested().request
        assertEquals(TIMEOUT_SECONDS, request.countdownAt(REQUESTED_AT).remainingSeconds)
        assertEquals(TIMEOUT_SECONDS - 15L, request.countdownAt(REQUESTED_AT + 15_000L).remainingSeconds)
        assertFalse(request.countdownAt(REQUESTED_AT + (TIMEOUT_SECONDS - 1L) * 1_000L).expired)
        assertTrue(request.countdownAt(REQUESTED_AT + TIMEOUT_SECONDS * 1_000L).expired)
        assertEquals(0L, request.countdownAt(REQUESTED_AT + 10 * TIMEOUT_SECONDS * 1_000L).remainingSeconds)
    }

    @Test
    fun anApprovalRequestBecomesACardInTheConversation() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository)
        advanceUntilIdle()

        repository.events.emit(requested())
        advanceUntilIdle()

        val row = cardRow(controller)
        assertNotNull(row, "审批必须作为一行出现在会话里")
        val card = row!!.approval
        assertTrue(card is ApprovalCardState.Waiting, "审批卡片必须先处于等待态：$card")
        val waiting = card as ApprovalCardState.Waiting
        assertEquals("python3 -c \"print(1)\"", waiting.request.command)
        assertEquals("内联解释器执行", waiting.request.reason)
        assertEquals(REQUESTED_AT + TIMEOUT_SECONDS * 1_000L, waiting.request.expiresAt)
        // Only the tiers the Gateway offered may be drawn.
        assertEquals(
            listOf(ApprovalChoice.ONCE, ApprovalChoice.ALWAYS, ApprovalChoice.DENY),
            waiting.request.options.map { it.choice },
        )
        assertEquals("approval_$APPROVAL_ID", row.key)
    }

    @Test
    fun aPressLocksTheCardAndOnlyTheGatewayMaySayItWasAllowed() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()

        val pressed = cardRow(controller)!!.approval
        assertTrue(pressed is ApprovalCardState.Submitting, "按下后必须立刻进入受理态：$pressed")
        val submitting = pressed as ApprovalCardState.Submitting
        assertEquals(ApprovalChoice.ONCE, submitting.choice)
        assertFalse(submitting.isSettled, "受理态不是结果，不得显示为已允许")
        assertEquals(listOf(APPROVAL_ID to ApprovalChoice.ONCE), repository.decisions)

        // A second press while the first is in flight is not a second decision.
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.DENY)
        advanceUntilIdle()
        assertEquals(1, repository.decisions.size, "在飞行中的决策不得被第二次点击变成两条")

        repository.events.emit(resolved(outcome = ApprovalOutcome.ALLOWED_ONCE))
        advanceUntilIdle()

        val answered = cardRow(controller)!!.approval
        assertTrue(answered is ApprovalCardState.Resolved, "网关的事件才能落定卡片：$answered")
        val settled = answered as ApprovalCardState.Resolved
        assertEquals(ApprovalOutcome.ALLOWED_ONCE, settled.outcome)
        assertEquals(ApprovalChoice.ONCE, settled.settledChoice)
    }

    @Test
    fun aChoiceTheHostDidNotOfferCannotBeSubmitted() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested(options = listOf(
            ApprovalOption(ApprovalChoice.ONCE),
            ApprovalOption(ApprovalChoice.DENY),
        )))
        advanceUntilIdle()

        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ALWAYS)
        advanceUntilIdle()

        assertTrue(repository.decisions.isEmpty(), "客户端不得提交宿主没有提供的审批操作")
        assertTrue(cardRow(controller)?.approval is ApprovalCardState.Waiting)
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()
        assertEquals(listOf(APPROVAL_ID to ApprovalChoice.ONCE), repository.decisions)
    }

    @Test
    fun aFailedPressComesBackAsALiveCardWithAStructuredNotice() = runWorkbench {
        val repository = FakeRepository().apply { submissionOutcome = ApprovalSubmissionOutcome.FAILED }
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        controller.decideApproval(APPROVAL_ID, ApprovalChoice.DENY)
        advanceUntilIdle()

        val returned = cardRow(controller)!!.approval
        assertTrue(returned is ApprovalCardState.Waiting, "失败的提交必须退回可重试的等待态：$returned")
        assertTrue(
            controller.state.value.notice.orEmpty().contains(ApprovalNotices.FAILED),
            "失败必须如实提示：${controller.state.value.notice}",
        )

        repository.submissionOutcome = ApprovalSubmissionOutcome.SUBMITTED
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.DENY)
        advanceUntilIdle()
        assertEquals(2, repository.decisions.size, "退回等待态后必须允许重试")
    }

    @Test
    fun aReplayedRequestDoesNotProduceASecondCard() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository)
        advanceUntilIdle()

        repository.events.emit(requested())
        advanceUntilIdle()
        repository.events.emit(requested(eventId = "evt_requested_again"))
        advanceUntilIdle()

        val timeline = controller.state.value.timeline as Loadable.Ready
        assertEquals(
            1,
            timeline.value.count { it.approval != null },
            "重放的审批事件不得让同一张卡片出现两次",
        )
    }

    @Test
    fun aSettledCardIsNotReopenedByALateRequest() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        controller.decideApproval(APPROVAL_ID, ApprovalChoice.DENY)
        repository.events.emit(resolved(outcome = ApprovalOutcome.DENIED))
        advanceUntilIdle()
        // A reconnect replays the stream; the request arrives again after the
        // answer, which must not put a live button under a settled command.
        repository.events.emit(requested(eventId = "evt_requested_replay"))
        advanceUntilIdle()

        val replayed = cardRow(controller)!!.approval
        assertTrue(replayed is ApprovalCardState.Resolved, "重连重放不得让已落定的卡片复活：$replayed")
        assertEquals(ApprovalOutcome.DENIED, (replayed as ApprovalCardState.Resolved).outcome)
    }

    @Test
    fun leavingTheThreadAndComingBackKeepsTheSameCardAndCountdown() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        controller.openThread(OTHER_THREAD_ID)
        advanceUntilIdle()
        assertNull(cardRow(controller), "别的会话不得显示这张卡片")

        controller.openThread(THREAD_ID)
        advanceUntilIdle()

        val card = cardRow(controller)?.approval
        assertNotNull(card, "切回会话必须还是同一张卡片")
        val restored = card!!
        assertEquals(APPROVAL_ID, restored.request.approvalId.value)
        // The countdown is derived from the Gateway's own timestamps, so it does
        // not restart when the row is drawn again.
        assertEquals(REQUESTED_AT, restored.request.requestedAt)
        assertEquals(REQUESTED_AT + TIMEOUT_SECONDS * 1_000L, restored.request.expiresAt)
    }

    @Test
    fun anExpiredCardRefusesThePressInsteadOfAskingTheGateway() = runWorkbench {
        val repository = FakeRepository()
        val controller = controller(repository)
        advanceUntilIdle()
        repository.events.emit(requested())
        advanceUntilIdle()

        now = REQUESTED_AT + TIMEOUT_SECONDS * 1_000L + 1L
        controller.decideApproval(APPROVAL_ID, ApprovalChoice.ONCE)
        advanceUntilIdle()

        assertTrue(
            repository.decisions.isEmpty(),
            "本地已超时的卡片不得再向 Gateway 提交一个必然被拒的决策",
        )
        assertTrue(
            controller.state.value.notice.orEmpty().contains(ApprovalNotices.EXPIRED),
            "超时必须如实提示：${controller.state.value.notice}",
        )
        assertTrue(
            cardRow(controller)?.approval is ApprovalCardState.Waiting,
            "本地倒计时不得把卡片写成终态，只有网关的超时事件可以",
        )

        // The Gateway's own timeout is what settles it.
        repository.events.emit(resolved(outcome = ApprovalOutcome.TIMED_OUT))
        advanceUntilIdle()
        val timedOut = cardRow(controller)!!.approval
        assertTrue(timedOut is ApprovalCardState.Resolved, "网关的超时事件必须落定卡片：$timedOut")
        assertEquals(ApprovalOutcome.TIMED_OUT, (timedOut as ApprovalCardState.Resolved).outcome)
    }
}
