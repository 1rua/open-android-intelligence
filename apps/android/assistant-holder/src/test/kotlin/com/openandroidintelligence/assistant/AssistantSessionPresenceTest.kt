package com.openandroidintelligence.assistant

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.view.descendants
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.android.controller.ServiceController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantSessionPresenceTest : AssistantServiceFixture() {
    @Test fun showingTheSessionDeclaresPresence() {
        val session = session()
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue("a new invocation must declare presence: ${commands()}", "presence" in commands())
        assertTrue(sent.last { it.getString("command") == "presence" }.getBoolean("visible"))
    }

    @Test fun hidingTheSessionRevokesPresenceBeforeDisconnectingAndNeverCancels() {
        val session = session()
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val before = commands()

        session.onHide()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val after = commands().drop(before.size)

        // 先撤销可见性，再断开连接。
        assertEquals(listOf("presence", "disconnect"), after)
        assertEquals(false, sent.last { it.getString("command") == "presence" }.getBoolean("visible"))
        assertTrue("hiding the session must never cancel generation", "cancel" !in after)
    }

    @Test fun aNewInvocationGetsAFreshSessionThroughConnectNotSessionNew() {
        val session = session()
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        // `connect` 已在主进程侧建了新会话（openSession + random UUID）；界面不需要
        // 再发 `session.new`。给出这条约束，避免以后重复发命令造成会话被重建两次。
        assertEquals(1, commands().count { it == "connect" })
        assertTrue("connect already opens a new session", "session.new" !in commands())
    }

    @Test fun aNewSystemShowResetsAnExpandedConversation() {
        val session = session()
        session.onShow(Bundle(), 0)
        session.uiStateOrNull()?.dispatch(AssistantUiEvent.SendRequested(accepted = true))
        assertEquals(AssistantSurfaceState.EXPANDED_CONVERSATION, session.uiStateOrNull()?.visible()?.surface)

        session.onShow(Bundle(), 0)
        assertEquals(AssistantSurfaceState.COMPACT_INPUT, session.uiStateOrNull()?.visible()?.surface)
        assertEquals(AssistantOverlay.NONE, session.uiStateOrNull()?.visible()?.overlay)
    }

    @Test fun creatingContentDisablesWindowFrameImeFitting() {
        val session = createdSession()
        val window = requireNotNull(session.window?.window)
        // 拟合窗口边界和 Decor 是否给内容加留白是两套独立的配置。
        window.attributes = window.attributes.apply { fitInsetsTypes = WindowInsets.Type.ime() }

        session.onCreateContentView()

        assertEquals("窗口边界必须延伸到键盘下方", 0, window.attributes.fitInsetsTypes)
        assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING, window.attributes.softInputMode)
        session.onDestroy()
    }

    @Test fun showingAnExistingContentViewRestoresTheImePolicyAndBottomAnchor() {
        val session = createdSession()
        val window = requireNotNull(session.window?.window)
        // 平台先安装内容，再调用 onShow；已有宿主时 onShow 不会再次建内容。
        val host = session.onCreateContentView() as AssistantComposeHost
        session.setContentView(host)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
        window.attributes = window.attributes.apply { fitInsetsTypes = WindowInsets.Type.ime() }

        session.onShow(Bundle(), 0)

        assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING, window.attributes.softInputMode)
        assertEquals(0, window.attributes.fitInsetsTypes)
        assertEquals(Gravity.BOTTOM, window.attributes.gravity)
        val insets = VoiceInteractionSession.Insets()
        session.onComputeInsets(insets)
        assertEquals(0, insets.contentInsets.bottom)
        assertEquals(VoiceInteractionSession.Insets.TOUCHABLE_INSETS_FRAME, insets.touchableInsets)
        val heightWithIme = 600
        host.reportContentHeight(heightWithIme)
        assertEquals(heightWithIme, window.attributes.height)

        session.onHide()
        session.onShow(Bundle(), 0)

        assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING, window.attributes.softInputMode)
        assertEquals(0, window.attributes.fitInsetsTypes)
        assertEquals(Gravity.BOTTOM, window.attributes.gravity)
        assertTrue("再次唤起不能保留上一轮包含键盘的窗口高度", window.attributes.height in 1 until heightWithIme)
        val newHost = (window.decorView as ViewGroup).descendants.filterIsInstance<AssistantComposeHost>().single()
        assertNotSame(host, newHost)
        val freshHeight = 200
        newHost.reportContentHeight(freshHeight)
        assertEquals(freshHeight, window.attributes.height)
        session.onDestroy()
    }
}

abstract class AssistantServiceFixture {
    internal val sent = mutableListOf<Bundle>()

    internal var handoffReply: android.os.Messenger? = null

    internal var serviceController: ServiceController<AssistantSessionService>? = null

    internal fun session(handoffFrame: HandoffFrame? = null): VoiceInteractionSession =
        session(listOfNotNull(handoffFrame))

    internal fun session(handoffFrames: List<HandoffFrame>): VoiceInteractionSession {
        handoffs = ArrayDeque(handoffFrames)
        val controller = Robolectric.buildService(AssistantSessionService::class.java).create()
        serviceController = controller
        return controller.get().onNewSession(null)
    }

    /**
     * 主进程对第 N 次 handoff 命令回的那一帧；按序消费。
     *
     * 用队列是因为要验证「上一轮被拒、这一轮被接受」：两次请求必须拿到不同的回执。
     */
    internal var handoffs: ArrayDeque<HandoffFrame> = ArrayDeque()

    /** 状态帧序号；每次发帧都要递增，否则接收方会当成重复帧丢弃。 */
    internal var handoffRevisions = 1

    /** 完成绑定并回一帧状态，让客户端拿到 token。 */
    internal fun attachFakeBridge() {
        val application = RuntimeEnvironment.getApplication()
        val bridge = android.os.Messenger(
            android.os.Handler(android.os.Looper.getMainLooper()) { message ->
                sent += message.data
                when (message.data.getString("command")) {
                    "connect" -> message.replyTo?.send(handoffStateMessage(1))
                    // 回执必须原样带回本次请求的代次：真实主进程就是这么做的。
                    // revision 也必须是递增的：客户端会丢弃乱序/重复帧，同一 revision 的
                    // 第二次回执会被当成重复帧丢掉，测不出代次语义。
                    "handoff" -> {
                        handoffReply = message.replyTo
                        handoffs.removeFirstOrNull()?.let { frame ->
                            message.replyTo?.send(
                                handoffStateMessage(++handoffRevisions, frame, message.data.getString("handoffId").orEmpty()),
                            )
                        }
                    }
                }
                true
            },
        )
        // 先冲掉 bindService 自身排队的那次"默认连接"回调（binder 为 null，
        // 只会让客户端进入未连接态），再把我们自己的假服务接上。
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // 会话在 onCreateContentView 时绑定桥接；此时已有连接。
        shadowOf(application).boundServiceConnections.last()
            .onServiceConnected(android.content.ComponentName(application, "TestBridge"), bridge.binder)
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    internal fun commands() = sent.map { it.getString("command") }

    /** 状态帧：第 [revision] 帧，[frame] 非空时带上交接结果与本次请求的代次。 */
    internal fun handoffStateMessage(
        revision: Int,
        frame: HandoffFrame? = null,
        handoffId: String = "",
        attachmentsJson: String = "[]",
    ): android.os.Message {
        val handoffJson = when (frame) {
            is AssistantHandoffRejectedFrame ->
                """{"handoffId":"$handoffId","state":"REJECTED","reason":"${frame.reason}"}"""
            is AssistantHandoffTargetFrame -> buildString {
                append("""{"handoffId":"$handoffId","state":"${frame.phase.name}",""")
                append(""""conversationId":"${frame.conversationId}",""")
                append(""""profileId":"${frame.profileId}",""")
                append(""""accountId":"${frame.accountId}"""")
                frame.agentId?.let { append(""","agentId":"$it"""") }
                append("}")
            }
            null -> null
        }
        val state = buildString {
            append("""{"version":2,"revision":$revision,"connected":true,"sessionId":"test-session"""")
            append(""","attachments":$attachmentsJson""")
            handoffJson?.let { append(""","handoff":$it""") }
            append("}")
        }
        return android.os.Message.obtain().apply {
            data = Bundle().apply {
                putInt("version", ASSISTANT_BRIDGE_VERSION)
                putString("token", "test-session")
                putString("state", state)
            }
        }
    }

    @After fun cleanup() {
        serviceController?.destroy()
    }

    /**
     * 真机上系统会先 `doCreate` 再展示会话；`startAssistantActivity` / `hide` 都要求
     * 已经拿到 token。测试里显式走一次 `doCreate`，否则这两条路径只会抛
     * `IllegalStateException("Can't call before onCreate()")`，掩盖真实行为。
     */
    internal fun createdSession(handoffFrame: HandoffFrame? = null): VoiceInteractionSession =
        session(handoffFrame).also { shadowOf(it).create() }

    internal fun VoiceInteractionSession.uiStateOrNull(): AssistantSessionUiController? =
        javaClass.getDeclaredField("uiState").apply { isAccessible = true }.get(this) as? AssistantSessionUiController

    /** 通过宿主层写入草稿：会话的真实路径是主进程回传状态帧，这里直接驱动同一个客户端。 */
    internal fun VoiceInteractionSession.dispatchDraft(text: String) {
        val client = clientOrNull() ?: return
        client.updateDraft(text)
    }

    internal sealed interface HandoffFrame

    internal data class AssistantHandoffRejectedFrame(val reason: String) : HandoffFrame

    internal data class AssistantHandoffTargetFrame(
        val conversationId: String,
        val profileId: String,
        val accountId: String,
        val agentId: String?,
        val phase: AssistantHandoffState = AssistantHandoffState.PREPARED,
    ) : HandoffFrame

    internal fun VoiceInteractionSession.clientOrNull(): AssistantBridgeClient? =
        javaClass.getDeclaredField("client").apply { isAccessible = true }.get(this) as? AssistantBridgeClient
}
