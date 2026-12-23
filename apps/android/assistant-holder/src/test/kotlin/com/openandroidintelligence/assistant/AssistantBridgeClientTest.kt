package com.openandroidintelligence.assistant

import android.content.ComponentName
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
import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_COMMAND
import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_PAYLOAD_KEY
import com.openandroidintelligence.conversation.assistant.AssistantReadingState
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.decodeReadingProgressCommand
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
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class AssistantBridgeClientTest : AssistantBridgeClientFixture() {
    @Test fun `阅读位置字段格式异常时仍显示最新会话正文和草稿`() {
        val target = connect()
        publish(ASSISTANT_BRIDGE_VERSION, """{
            "version":2, "revision":2, "connected":true, "sessionId":"session-a", "activeThread":"thread",
            "draft":"保留最新草稿",
            "reading":{"navigationEpoch":1,"marks":[{"key":19}]},
            "timeline":[{"id":"reply","sender":"assistant","text":"已收到的新回复"}]
        }""")

        assertEquals("保留最新草稿", target.state.value.draft)
        assertEquals(listOf("已收到的新回复"), target.state.value.timeline.map { it.text })
        assertNull(target.state.value.reading)
    }

    @Test fun 助手合并排版回传且收起前提交当前会话进度() {
        val progress = ConversationReadingProgress(listOf(
            ReplyReadingMark("reply", "turn", null, 100, "ZAuR5sV0z7JRR7B37/Sf/vRovY9nlz2acuzaudTzd0g="),
        ))
        val state = AssistantStateDto(revision = 1, connected = true, sessionId = "session-a", activeThread = "thread",
            reading = AssistantReadingState(3, progress))
        val target = connect(encodeState(state))
        val binding = requireNotNull(target.reading.binding(target.state.value))
        assertEquals(progress, binding.state.progress)
        repeat(20) { binding.save(progress, false) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(sent.any { it.getString("command") == ASSISTANT_READING_PROGRESS_COMMAND })

        target.setPresence(false)
        shadowOf(Looper.getMainLooper()).idle()
        val delivered = sent.single { it.getString("command") == ASSISTANT_READING_PROGRESS_COMMAND }
        val command = requireNotNull(decodeReadingProgressCommand(delivered.getString(ASSISTANT_READING_PROGRESS_PAYLOAD_KEY)!!))
        assertEquals(AssistantReadingTarget("session-a", "thread", 3), command.target)
        assertTrue(command.flush)
        assertEquals(progress, command.progress)
        assertTrue(sent.indexOf(delivered) < sent.indexOfFirst { it.getString("command") == "presence" })

        target.setPresence(true)
        publish(ASSISTANT_BRIDGE_VERSION, encodeState(state.copy(revision = 2, sessionId = "session-b")), "new-token")
        binding.save(progress, true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, sent.count { it.getString("command") == ASSISTANT_READING_PROGRESS_COMMAND })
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

abstract class AssistantBridgeClientFixture {
    internal val sent = mutableListOf<Bundle>()

    /** 客户端注册的回信 Messenger；假服务端用它下发状态帧。 */
    internal var reply: Messenger? = null

    internal var client: AssistantBridgeClient? = null

    /** 假服务端：记录每条命令，并在 connect 时回一帧状态。 */
    internal class BridgeContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
        lateinit var connection: ServiceConnection
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            this.connection = connection
            return true
        }

        override fun unbindService(connection: ServiceConnection) {}
    }

    internal fun connect(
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

    internal fun frame(version: Int, state: String, bridgeToken: String = "test-session"): Message = Message.obtain().apply {
        data = Bundle().apply {
            putInt("version", version)
            putString("token", bridgeToken)
            putString("state", state)
        }
    }

    internal fun publish(version: Int, state: String, bridgeToken: String = "test-session") {
        reply?.send(frame(version, state, bridgeToken))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun cleanup() {
        client?.dispose()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
