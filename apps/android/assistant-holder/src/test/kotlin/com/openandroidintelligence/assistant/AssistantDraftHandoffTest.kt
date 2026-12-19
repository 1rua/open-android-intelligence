package com.openandroidintelligence.assistant

import android.os.Looper
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantDraftHandoffTest : AssistantBridgeClientFixture() {
    @Test fun sendCarriesCurrentEditorTextAndRequestIdentity() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true}""")
        assertTrue(target.send("本地原稿", "request-a"))
        shadowOf(Looper.getMainLooper()).idle()
        val command = sent.single { it.getString("command") == "send" }
        assertEquals("本地原稿", command.getString("text"))
        assertEquals("request-a", command.getString("sendRequestId"))
    }

    @Test fun oldFramesCannotOverwriteLocalEditsAndOnlyMatchingReceiptIsAccepted() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true}""")
        target.updateDraft("原稿")
        assertTrue(target.send("原稿", "request-a"))
        target.updateDraft("新编辑")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":"session-a","connected":true,"draft":"原稿","sendReceipt":{"requestId":"other","clientMessageId":"m"}}""")
        assertEquals("新编辑", target.state.value.draft)
        assertEquals(null, target.state.value.acceptedSendRequestId)
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"sendReceipt":{"requestId":"request-a","clientMessageId":"m"}}""")
        assertEquals("新编辑", target.state.value.draft)
        assertEquals("request-a", target.state.value.acceptedSendRequestId)
    }

    @Test fun acceptedReceiptIsConsumedOnlyOnce() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true}""")
        target.updateDraft("原稿")
        assertTrue(target.send("原稿", "request-a"))
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":"session-a","connected":true,"sendReceipt":{"requestId":"request-a","clientMessageId":"m"}}""")
        assertEquals("request-a", target.state.value.acceptedSendRequestId)
        target.consumeAcceptedSend("request-a")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"sendReceipt":{"requestId":"request-a","clientMessageId":"m"}}""")
        assertEquals(null, target.state.value.acceptedSendRequestId)
        assertEquals("", target.state.value.draft)
    }

    @Test fun wrongSessionAndRejectedReceiptNeverAcceptSend() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true}""")
        target.updateDraft("原稿")
        assertTrue(target.send("原稿", "request-a"))
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":"session-a","connected":true,"sendReceipt":{"requestId":"request-a"},"notice":{"message":"发送被拒绝"}}""")
        assertEquals(null, target.state.value.acceptedSendRequestId)
        assertEquals("原稿", target.state.value.draft)
        assertTrue(target.send("原稿", "request-b"))
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-b","connected":true,"sendReceipt":{"requestId":"request-b","clientMessageId":"m"}}""")
        assertEquals(null, target.state.value.acceptedSendRequestId)
    }

    @Test fun reconnectingSessionReplaysPendingLocalDraft() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":false,"sessionReady":false}""")
        target.updateDraft("离线草稿")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":"session-a","connected":true,"sessionReady":true,"draft":""}""")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("离线草稿", target.state.value.draft)
        assertEquals("离线草稿", sent.last { it.getString("command") == "draft" }.getString("text"))
    }

    @Test fun sessionIdentityGapHidesDraftAndOnlyReplaysItAfterTheSameSessionIsReady() {
        val target = connect()
        target.updateDraft("未同步的原稿")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":null,"connected":false}""")
        assertTrue(target.state.value.bridgeAvailable)
        assertEquals("", target.state.value.draft)
        assertEquals(listOf("未同步的原稿"), draftEdits())

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"sessionReady":false}""")
        assertEquals(listOf("未同步的原稿"), draftEdits())
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":4,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""")
        assertEquals("未同步的原稿", target.state.value.draft)
        assertEquals(listOf("未同步的原稿"), draftEdits())

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":5,"sessionId":"session-a","connected":true,"draft":"主进程旧稿"}""")
        assertEquals("未同步的原稿", target.state.value.draft)
        assertEquals(listOf("未同步的原稿", "未同步的原稿"), draftEdits())
    }

    @Test fun changingSessionAfterAnIdentityGapDiscardsOldEditsAndReceipts() {
        val target = connect()
        target.updateDraft("旧会话的原稿")
        assertTrue(target.send("旧会话的原稿", "request-a"))
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":null,"connected":false}""")
        assertEquals("", target.state.value.draft)

        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":3,"sessionId":"session-b","connected":true,"draft":"新会话的草稿","sendReceipt":{"requestId":"request-a","clientMessageId":"m"}}""",
            bridgeToken = "bridge-token-b",
        )
        assertEquals("新会话的草稿", target.state.value.draft)
        assertEquals(null, target.state.value.acceptedSendRequestId)
        assertEquals(listOf("旧会话的原稿"), draftEdits())
        assertTrue(target.send("新会话的草稿", "request-b"))
        shadowOf(Looper.getMainLooper()).idle()
        val send = sent.last { it.getString("command") == "send" }
        assertEquals("bridge-token-b", send.getString("token"))
        assertEquals("新会话的草稿", send.getString("text"))
    }

    @Test fun sameSessionCanRecoverAnAlreadyEchoedDraft() {
        val target = connect()
        target.updateDraft("已回显的原稿")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":"session-a","connected":true,"draft":"已回显的原稿"}""")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":null,"connected":false}""")
        assertEquals("", target.state.value.draft)
        assertEquals(listOf("已回显的原稿"), draftEdits())

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":4,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""")
        assertEquals(listOf("已回显的原稿"), draftEdits())
        assertFalse(target.state.value.canHandoff)
        assertFalse(target.requestHandoff("handoff-before-recovery"))
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":5,"sessionId":"session-a","connected":true}""")
        assertEquals("已回显的原稿", target.state.value.draft)
        assertTrue(target.state.value.canHandoff)
        assertTrue(target.requestHandoff("handoff-after-recovery"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("已回显的原稿", "已回显的原稿"), draftEdits())
        assertEquals(listOf("connect", "draft", "draft", "handoff"), sent.map { it.getString("command") })
        assertEquals("handoff-after-recovery", sent.last().getString("handoffId"))
    }

    @Test fun `重连精简帧之后的完整新稿不会被旧回显覆盖`() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true,"draft":"已回显的原稿"}""")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"connected":false}""")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""")
        assertTrue(draftEdits().isEmpty())
        assertFalse(target.requestHandoff("handoff-before-server-draft"))

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":4,"sessionId":"session-a","connected":true,"draft":"主进程新稿"}""")
        assertEquals("主进程新稿", target.state.value.draft)
        assertTrue(target.requestHandoff("handoff-with-server-draft"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect", "handoff"), sent.map { it.getString("command") })
        assertEquals("handoff-with-server-draft", sent.last().getString("handoffId"))
    }

    @Test fun `精简帧明确回显缓存草稿后可以直接交接`() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true,"draft":"已回显的原稿"}""")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"connected":false}""")
        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true,"draft":"已回显的原稿"}""",
        )

        assertEquals("已回显的原稿", target.state.value.draft)
        assertTrue(target.state.value.canHandoff)
        assertTrue(target.requestHandoff("handoff-with-echoed-draft"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect", "handoff"), sent.map { it.getString("command") })
    }

    @Test fun `同一会话重连的精简帧要等清空草稿补发后才能交接`() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true,"draft":"主进程旧稿"}""")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"connected":false}""")
        target.updateDraft("")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""")

        assertFalse(target.requestHandoff("handoff-too-early"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect"), sent.map { it.getString("command") })

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":4,"sessionId":"session-a","connected":true,"draft":"主进程旧稿"}""")
        assertEquals("", target.state.value.draft)
        assertTrue(target.requestHandoff("handoff-after-replay"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect", "draft", "handoff"), sent.map { it.getString("command") })
        assertEquals(listOf(""), draftEdits())
        assertEquals("handoff-after-replay", sent.last().getString("handoffId"))
    }

    @Test fun `完整帧已回显离线编辑时交接不重复同步`() {
        val target = connect()
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"connected":false}""")
        target.updateDraft("离线新稿")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""")
        assertFalse(target.requestHandoff("handoff-before-echo"))

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":4,"sessionId":"session-a","connected":true,"draft":"离线新稿"}""")
        assertTrue(target.requestHandoff("handoff-after-echo"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect", "handoff"), sent.map { it.getString("command") })
    }

    @Test fun `精简帧仍携带主进程最新草稿时可以直接交接`() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true,"draft":"已回显的原稿"}""")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"connected":false}""")
        target.updateDraft("离线新稿")
        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true,"draft":"离线新稿"}""",
        )

        assertTrue(target.requestHandoff("handoff-with-draft-projection"))
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":4,"sessionId":"session-a","connected":true,"draft":""}""")
        assertEquals("", target.state.value.draft)
        assertEquals(listOf("connect", "handoff"), sent.map { it.getString("command") })
    }

    @Test fun `只省略附件的精简帧可以先补发草稿再交接`() {
        val target = connect()
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"connected":false}""")
        target.updateDraft("尚未送达的新稿")
        publish(ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true,"draft":"主进程旧稿"}""")

        assertTrue(target.requestHandoff("handoff-after-draft-replay"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect", "draft", "handoff"), sent.map { it.getString("command") })
        assertEquals(listOf("尚未送达的新稿"), draftEdits())
    }

    @Test fun `同一 Messenger 已排队的编辑先于交接且无需等回显`() {
        val target = connect()
        target.updateDraft("刚输入的新稿")
        assertTrue(target.requestHandoff("handoff-after-edit"))
        assertEquals(listOf("connect"), sent.map { it.getString("command") })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect", "draft", "handoff"), sent.map { it.getString("command") })
        assertEquals(listOf("刚输入的新稿"), draftEdits())

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""")
        assertTrue(target.requestHandoff("handoff-with-omitted-composer"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect", "draft", "handoff", "handoff"), sent.map { it.getString("command") })
    }

    @Test fun `桥接凭据换代后旧通道的入队结果不能放行交接`() {
        val target = connect()
        target.updateDraft("尚未回显的编辑")
        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":2,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""",
            bridgeToken = "replacement-token",
        )
        assertFalse(target.requestHandoff("handoff-with-old-draft-command"))

        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":3,"sessionId":"session-a","connected":true}""",
            bridgeToken = "replacement-token",
        )
        assertTrue(target.requestHandoff("handoff-with-new-draft-command"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("connect", "draft", "draft", "handoff"), sent.map { it.getString("command") })
        assertEquals(listOf("test-session", "replacement-token", "replacement-token"), sent.drop(1).map { it.getString("token") })
        assertEquals(listOf("尚未回显的编辑", "尚未回显的编辑"), draftEdits())
    }

    @Test fun `等待补发期间切换会话后只交接新会话`() {
        val target = connect()
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"connected":false}""")
        target.updateDraft("旧会话的离线编辑")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""")
        assertFalse(target.requestHandoff("handoff-old-session"))

        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":4,"sessionId":"session-b","connected":true,"bridgeComposerOmitted":true}""",
            bridgeToken = "bridge-token-b",
        )
        assertEquals("", target.state.value.draft)
        assertTrue(target.requestHandoff("handoff-new-session"))
        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":5,"sessionId":"session-b","connected":true,"draft":"新会话草稿"}""",
            bridgeToken = "bridge-token-b",
        )
        assertEquals("新会话草稿", target.state.value.draft)
        assertEquals(listOf("connect", "handoff"), sent.map { it.getString("command") })
        assertEquals("bridge-token-b", sent.last().getString("token"))
        assertEquals("handoff-new-session", sent.last().getString("handoffId"))
    }

    @Test fun `等待完整帧时轮换会话和令牌不会补写旧回显`() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true,"draft":"旧会话的原稿"}""")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"connected":false}""")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true,"bridgeComposerOmitted":true}""")
        assertFalse(target.requestHandoff("handoff-old-session"))
        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":4,"sessionId":"session-b","connected":true,"bridgeComposerOmitted":true}""",
            bridgeToken = "bridge-token-b",
        )

        assertEquals("session-b", target.state.value.sessionId)
        assertEquals("", target.state.value.draft)
        assertTrue(target.requestHandoff("handoff-new-session"))
        publish(
            ASSISTANT_BRIDGE_VERSION,
            """{"version":2,"revision":5,"sessionId":"session-b","connected":true,"draft":""}""",
            bridgeToken = "bridge-token-b",
        )
        assertEquals("", target.state.value.draft)
        assertEquals(listOf("connect", "handoff"), sent.map { it.getString("command") })
        assertEquals("bridge-token-b", sent.last().getString("token"))
    }

    @Test fun sameSessionWaitsForTheOriginalSendReceiptBeforeReplayingAnEdit() {
        val target = connect()
        target.updateDraft("已提交的原稿")
        assertTrue(target.send("已提交的原稿", "request-a"))
        target.updateDraft("发送后的编辑")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":null,"connected":false,"sendReceipt":{"requestId":"request-a","clientMessageId":"m"}}""")
        assertEquals(null, target.state.value.acceptedSendRequestId)
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":3,"sessionId":"session-a","connected":true}""")
        assertEquals("发送后的编辑", target.state.value.draft)
        assertEquals(listOf("已提交的原稿", "发送后的编辑"), draftEdits())
        assertFalse(target.send("发送后的编辑", "request-b"))
        assertFalse(target.requestHandoff("handoff-before-receipt"))

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":4,"sessionId":"session-a","connected":true,"sendReceipt":{"requestId":"request-a","clientMessageId":"m"}}""")
        assertEquals("request-a", target.state.value.acceptedSendRequestId)
        assertEquals("发送后的编辑", target.state.value.draft)
        assertEquals(listOf("已提交的原稿", "发送后的编辑", "发送后的编辑"), draftEdits())
        assertEquals("request-a", sent.single { it.getString("command") == "send" }.getString("sendRequestId"))
        assertTrue(target.requestHandoff("handoff-after-receipt"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("handoff-after-receipt", sent.single { it.getString("command") == "handoff" }.getString("handoffId"))
    }

    private fun draftEdits() = sent.filter { it.getString("command") == "draft" }.map { it.getString("text") }

    @Test fun restoringSessionRestoresUnrelatedScreenshotAdvisory() {
        val target = connect("""{"version":2,"revision":1,"sessionId":"session-a","connected":true,"sessionReady":false}""")
        target.showAdvisory("截图不可用")
        target.showHandoffAdvisory("会话尚未就绪")
        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":2,"sessionId":"session-a","connected":true,"sessionReady":true}""")
        assertEquals("截图不可用", target.state.value.advisory)
    }

    @Test fun editingAfterMainAppFailsToOpenRequiresAnotherHandoffReceipt() {
        val target = connect()
        val attempted = mutableListOf<Pair<String?, AssistantHandoffKey>>()
        var committed = 0
        val coordinator = AssistantHandoffCoordinator(
            client = target,
            onFinished = {},
            onPrepared = { result, key ->
                attempted += result.conversationId to key
                attempted.size != 1
            },
            onCommitted = { committed++ },
        )
        fun publishHandoff(revision: Int, requestId: String, thread: String, phase: AssistantHandoffState) {
            publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":$revision,"sessionId":"session-a","connected":true,"handoff":{"handoffId":"$requestId","state":"${phase.name}","conversationId":"$thread"}}""")
        }

        try {
            coordinator.request()
            shadowOf(Looper.getMainLooper()).idle()
            val firstId = sent.single { it.getString("command") == "handoff" }.getString("handoffId").orEmpty()
            publishHandoff(2, firstId, "thread-before", AssistantHandoffState.PREPARED)
            val first = "thread-before" to AssistantHandoffKey("session-a", firstId)
            assertEquals(listOf(first), attempted)
            assertEquals(firstId, sent.single { it.getString("command") == "handoff.cancel" }.getString("handoffId"))
            assertEquals(0, committed)

            val afterFirstAttempt = sent.size
            target.updateDraft("打开失败后继续编辑")
            coordinator.request()
            shadowOf(Looper.getMainLooper()).idle()
            val commands = sent.drop(afterFirstAttempt)
            assertEquals(listOf("draft", "handoff"), commands.map { it.getString("command") })
            assertEquals("打开失败后继续编辑", commands.first().getString("text"))
            val secondId = commands.last().getString("handoffId").orEmpty()
            assertTrue(secondId.isNotBlank() && firstId != secondId)

            publishHandoff(3, firstId, "thread-before", AssistantHandoffState.PREPARED)
            assertEquals(listOf(first), attempted)
            publishHandoff(4, secondId, "thread-after", AssistantHandoffState.PREPARED)
            assertEquals(listOf(first, "thread-after" to AssistantHandoffKey("session-a", secondId)), attempted)
            publishHandoff(5, firstId, "thread-before", AssistantHandoffState.ACCEPTED)
            assertEquals(0, committed)
            publishHandoff(6, secondId, "thread-after", AssistantHandoffState.ACCEPTED)
            assertEquals(1, committed)
        } finally {
            coordinator.reset()
        }
    }
}
