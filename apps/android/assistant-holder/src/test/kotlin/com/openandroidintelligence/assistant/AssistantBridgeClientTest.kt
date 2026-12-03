package com.openandroidintelligence.assistant

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_ALLOWED_KEYS
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.ASSISTANT_QUESTION_COMMAND
import com.openandroidintelligence.conversation.assistant.ASSISTANT_QUESTION_PAYLOAD_KEY
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import com.openandroidintelligence.conversation.assistant.AssistantQuestionCommand
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.decodeQuestionCommand
import com.openandroidintelligence.conversation.assistant.encodeState
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File

/**
 * 桥接客户端 v2 协议的线上契约回归。
 *
 * 握手失败（客户端发 v1、主进程只认 v2）在真机上只表现为"永远连不上"，很难定位；
 * 这里锁定客户端实际发出的 `version`、命令字面量与字段名，与
 * `AssistantBridgeService` 的白名单一一对应。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantBridgeClientTest {
    private val sent = mutableListOf<Bundle>()

    /** 客户端注册的回信 Messenger；假服务端用它下发状态帧。 */
    private var reply: Messenger? = null
    private var client: AssistantBridgeClient? = null

    /** 假服务端：记录每条命令，并在 connect 时回一帧状态。 */
    private class BridgeContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
        lateinit var connection: ServiceConnection
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            this.connection = connection
            return true
        }

        override fun unbindService(connection: ServiceConnection) {}
    }

    private fun connect(
        replyState: String? = """{"version":2,"revision":1,"sessionId":"session-a","connected":true}""",
    ): AssistantBridgeClient {
        val context = BridgeContext()
        val target = AssistantBridgeClient(context).also { client = it }
        target.connect()
        val bridge = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                sent += message.data
                reply = message.replyTo
                if (message.data.getString("command") == "connect" && replyState != null) {
                    message.replyTo?.send(frame(ASSISTANT_BRIDGE_VERSION, replyState))
                }
                true
            },
        )
        context.connection.onServiceConnected(ComponentName(context, "TestBridge"), bridge.binder)
        shadowOf(Looper.getMainLooper()).idle()
        return target
    }

    private fun frame(version: Int, state: String, bridgeToken: String = "test-session"): Message = Message.obtain().apply {
        data = Bundle().apply {
            putInt("version", version)
            putString("token", bridgeToken)
            putString("state", state)
        }
    }

    private fun publish(version: Int, state: String, bridgeToken: String = "test-session") {
        reply?.send(frame(version, state, bridgeToken))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun cleanup() {
        client?.dispose()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `通过 Messenger 投递问答动作且上一导航代次和助理会话失效`() {
        val id = AgentQuestionId("question")
        val card = AgentQuestionCard(id, "thread", AgentQuestionForm(questions = listOf(AgentQuestionItem("q", "填空"))),
            requestedAt = 1L, canSubmit = true, canCancel = true)
        val frame = AssistantStateDto(revision = 1L, connected = true, sessionId = "session-a",
            activeThread = "thread", questionNavigationEpoch = 2L, agentQuestions = listOf(card))
        val target = connect(encodeState(frame))
        assertEquals(listOf(card), target.state.value.agentQuestions)
        val action = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q", customText = "原回答")))
        assertTrue(target.submitQuestionAction("session-a", "thread", 2L, id, action))
        assertTrue(target.submitQuestionAction("session-a", "thread", 2L, id, AgentQuestionAction.Cancel))
        shadowOf(Looper.getMainLooper()).idle()
        val questionCommands = sent.filter { it.getString("command") == ASSISTANT_QUESTION_COMMAND }
        assertEquals(listOf(
            AssistantQuestionCommand("session-a", "thread", 2L, id, action),
            AssistantQuestionCommand("session-a", "thread", 2L, id, AgentQuestionAction.Cancel),
        ), questionCommands.map { decodeQuestionCommand(it.getString(ASSISTANT_QUESTION_PAYLOAD_KEY)!!) })
        assertTrue(questionCommands.all { it.keySet().all(ASSISTANT_BRIDGE_ALLOWED_KEYS::contains) })
        assertEquals(listOf(card), target.state.value.agentQuestions)

        publish(ASSISTANT_BRIDGE_VERSION, encodeState(frame.copy(revision = 2L, questionNavigationEpoch = 3L)))
        assertFalse(target.submitQuestionAction("session-a", "thread", 2L, id, action))
        publish(ASSISTANT_BRIDGE_VERSION, encodeState(frame.copy(revision = 3L, sessionId = "session-b")))
        assertFalse(target.submitQuestionAction("session-a", "thread", 2L, id, action))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, sent.count { it.getString("command") == ASSISTANT_QUESTION_COMMAND })
    }

    @Test fun handshakeAndEveryCommandCarryTheV2VersionAndWhitelistedFields() {
        val target = connect()
        assertTrue(target.state.value.connected)

        target.sessionNew()
        target.setPresence(true)
        target.send()
        target.cancel()
        target.updateDraft("草稿")
        target.removeAttachment("draft-1")
        target.decideApproval("apr-1", ApprovalChoice.ONCE)
        target.retry(AssistantRetryTarget.TIMELINE)
        target.retry(AssistantRetryTarget.SUBMISSION)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            listOf(
                "connect", "session.new", "presence", "send", "cancel", "draft",
                "attachment.remove", "approval", "retry", "retry",
            ),
            sent.map { it.getString("command") },
        )
        // 每条命令都必须是 v2：客户端与服务端的版本判断是握手能否成立的全部依据。
        assertTrue(sent.all { it.getInt("version") == ASSISTANT_BRIDGE_VERSION })
        // 连接后的命令都要带上服务端下发的 token。
        assertTrue(sent.drop(1).all { it.getString("token") == "test-session" })

        assertTrue(sent[2].getBoolean("visible"))
        assertEquals("草稿", sent[5].getString("text"))
        assertEquals("draft-1", sent[6].getString("draftId"))
        assertEquals("apr-1", sent[7].getString("approvalId"))
        assertEquals("once", sent[7].getString("choice"))
        assertEquals("timeline", sent[8].getString("target"))
        assertEquals("submission", sent[9].getString("target"))
    }

    /**
     * 每条命令的 Bundle 键都必须落在**两端共用的**白名单里。
     *
     * 守卫必须真正触发全部命令：早先的用例只发了旧命令，`handoff` 与 `attachment`
     * 两条新命令的字段（`uris` / `count`）从没被这条断言覆盖过，等于新命令不受保护。
     * 白名单直接取协议常量，不再在测试里手写第二份。
     */
    @Test fun commandsOnlyContainFieldsTheServiceAccepts() {
        val target = connect()
        target.sessionNew()
        target.setPresence(false)
        target.updateDraft("x")
        target.removeAttachment("draft-1")
        target.decideApproval("apr-1", ApprovalChoice.DENY)
        target.retry(AssistantRetryTarget.TIMELINE)
        target.requestHandoff("handoff-test-1")
        target.attachFiles(listOf("content://media/picked/1"))
        shadowOf(Looper.getMainLooper()).idle()

        // 覆盖检查本身要成立：新命令确实发出去了，白名单断言才有意义。
        val commands = sent.map { it.getString("command") }
        assertTrue("交接命令必须被触发：$commands", "handoff" in commands)
        assertTrue("附件命令必须被触发：$commands", "attachment" in commands)

        val allowed = ASSISTANT_BRIDGE_ALLOWED_KEYS
        assertTrue(sent.isNotEmpty())
        assertTrue(sent.all { allowed.containsAll(it.keySet()) })
    }

    @Test fun unknownApprovalChoiceOrBlankIdIsNeverSent() {
        val target = connect()
        assertFalse(target.decideApproval("apr-1", ApprovalChoice.UNKNOWN))
        assertFalse(target.decideApproval("", ApprovalChoice.ONCE))
        assertFalse(target.removeAttachment(""))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("connect"), sent.map { it.getString("command") })
    }

    @Test fun v1StateFramesAreDroppedAndThePreviousFrameIsKept() {
        val target = connect()
        val before = target.state.value
        assertTrue(before.connected)

        // 旧协议帧整帧丢弃：宁可停在上一帧，也不把 v1 字段误读成 v2。
        publish(1, """{"connected":true,"consent":true,"draft":"v1 草稿"}""")
        assertEquals(before, target.state.value)

        // 版本对但 JSON 坏的帧同样丢弃。
        publish(ASSISTANT_BRIDGE_VERSION, "不是 JSON")
        assertEquals(before, target.state.value)
    }

    @Test fun staleRevisionsNeverRollTheStateBack() {
        val target = connect(
            replyState = """{"version":2,"revision":5,"connected":true,"draft":"新"}""",
        )
        assertEquals("新", target.state.value.draft)
        assertEquals(5L, target.state.value.revision)

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":4,"connected":true,"draft":"旧"}""")
        assertEquals("新", target.state.value.draft)

        publish(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":6,"connected":true,"draft":"更新"}""")
        assertEquals("更新", target.state.value.draft)
        assertEquals(6L, target.state.value.revision)
    }

    @Test fun rebindingAcceptsTheNewSessionsFirstFrameAgain() {
        val context = BridgeContext()
        val target = AssistantBridgeClient(context).also { client = it }
        target.connect()
        val firstServer = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                sent += message.data
                reply = message.replyTo
                if (message.data.getString("command") == "connect") {
                    message.replyTo?.send(
                        frame(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":9,"connected":true,"draft":"旧会话"}"""),
                    )
                }
                true
            },
        )
        context.connection.onServiceConnected(ComponentName(context, "First"), firstServer.binder)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("旧会话", target.state.value.draft)

        // 服务重启后新会话的序号又从 1 开始：重新绑定必须接受它，而不是被旧门槛挡掉。
        val secondServer = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                sent += message.data
                reply = message.replyTo
                if (message.data.getString("command") == "connect") {
                    message.replyTo?.send(
                        frame(ASSISTANT_BRIDGE_VERSION, """{"version":2,"revision":1,"connected":true,"draft":"新会话"}"""),
                    )
                }
                true
            },
        )
        context.connection.onServiceConnected(ComponentName(context, "Second"), secondServer.binder)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("新会话", target.state.value.draft)
        assertEquals(1L, target.state.value.revision)
    }

    // ---- 交接与文件附件 ----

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

    @Test fun handoffCarriesAbsoluteDeadline() {
        val target = connect()
        assertTrue(target.requestHandoff("handoff-1", 12345L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(12345L, sent.single { it.getString("command") == "handoff" }.getLong("deadlineElapsedRealtimeMs"))
    }

    /**
     * 交接命令**只**多带一个请求代次。
     *
     * 代次是回执与请求对应起来的唯一依据：没有它，上一轮留在状态帧里的终态会在新一轮
     * 开始时被重放，本轮结果被误判。除此之外不新增字段——会话身份仍由主进程持有的
     * token 决定。
     */
    @Test fun handoffCommandCarriesOnlyTheRequestId() {
        val target = connect()

        assertTrue(target.requestHandoff("handoff-1"))
        shadowOf(Looper.getMainLooper()).idle()

        val handoff = sent.single { it.getString("command") == "handoff" }
        assertEquals(
            setOf("version", "token", "command", "handoffId"),
            handoff.keySet(),
        )
        assertEquals("handoff-1", handoff.getString("handoffId"))
    }

    /** 空白代次不发：主进程无法把回执对应回去，等于一次注定的假交接。 */
    @Test fun aBlankHandoffIdIsNeverSent() {
        val target = connect()

        assertFalse(target.requestHandoff(""))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("connect"), sent.map { it.getString("command") })
    }

    @Test fun fileAttachmentsSendOnlyUriStringsInBoundedBatches() {
        val target = connect()

        assertTrue(target.attachFiles(listOf(" content://a/1 ", "content://a/2", "content://a/1")))
        shadowOf(Looper.getMainLooper()).idle()

        val attachment = sent.single { it.getString("command") == "attachment" }
        // 去重后只剩两个；数组按插入顺序保留。
        assertEquals(listOf("content://a/1", "content://a/2"), attachment.getStringArray("uris")?.toList())
        assertEquals(2, attachment.getInt("count"))
        // 只传 URI 与数量：不传字节、路径或 MIME。
        assertEquals(
            setOf("version", "token", "command", "uris", "count"),
            attachment.keySet(),
        )

        // 空列表与超过上限的批次直接拒绝，不静默裁剪。
        assertFalse(target.attachFiles(emptyList()))
        assertFalse(target.attachFiles(List(MAX_COMPOSER_ATTACHMENTS + 1) { "content://a/$it" }))
    }

    @Test fun voiceCarriesBytesMetadataAndReleasesTheLocalDescriptor() {
        val target = connect()
        val file = File.createTempFile("voice_", ".m4a").apply { writeBytes(ByteArray(42) { it.toByte() }) }
        val content = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)

        assertTrue(target.sendVoice(content, size = 42, durationMs = 1_500L, mediaType = "audio/mp4"))
        shadowOf(Looper.getMainLooper()).idle()

        val voice = sent.single { it.getString("command") == "voice" }
        assertEquals(ASSISTANT_BRIDGE_VERSION, voice.getInt("version"))
        assertEquals(42, voice.getInt("size"))
        assertEquals(1_500L, voice.getLong("durationMs"))
        assertEquals("audio/mp4", voice.getString("mediaType"))
        assertEquals("test-session", voice.getString("token"))
        // 本地描述符随调用释放；`fd` 在已关闭时抛 IllegalStateException。
        assertTrue(runCatching { content.fd }.isFailure)
        file.delete()
    }

    @Test fun voiceWithoutAnActiveConnectionIsRejectedAndReleasesTheDescriptor() {
        val target = connect(replyState = """{"version":2,"revision":1,"connected":false}""")
        val pipe = ParcelFileDescriptor.createPipe()

        assertFalse(target.sendVoice(pipe[0], size = 8, durationMs = 100L, mediaType = "audio/mp4"))
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(sent.none { it.getString("command") == "voice" })
        assertTrue(runCatching { pipe[0].fd }.isFailure)
        runCatching { pipe[1].close() }
    }
}
