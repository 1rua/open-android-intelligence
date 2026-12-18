package com.openandroidintelligence.assistant

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.view.WindowManager
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantSessionHandoffTest : AssistantServiceFixture() {
    /**
     * 上滑手势期间窗口必须铺满，松手后按结果收回。
     *
     * 紧凑态窗口只有输入栏高（实测 420px）：手指一旦上移出窗口边界，系统就不再向
     * 本窗口派发 MOVE，位移只累计到 63px 就停，阈值永远达不到 —— 这正是「有动画但
     * 进不去主 App」。铺满后整段手势都能被收到（实测同一手势达 -1056px 并触发交接）。
     */
    @Test fun draggingTheHandleExpandsTheWindowAndReleasingRestoresIt() {
        val session = createdSession()
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val window = session.window?.window
        val compactHeight = window?.attributes?.height

        invokeDragWindowExpanded(session, true)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "拖拽期间窗口必须铺满，否则手势移出边界后收不到 MOVE",
            WindowManager.LayoutParams.MATCH_PARENT,
            window?.attributes?.height,
        )

        invokeDragWindowExpanded(session, false)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("松手后必须回到测量驱动的高度", compactHeight, window?.attributes?.height)
    }

    /** 交接被拒绝：窗口必须收回，否则浮层会停在满屏挡住下方 App。 */
    @Test fun aRejectedHandoffRestoresTheCompactWindow() {
        val session = session(handoffFrame = AssistantHandoffRejectedFrame("当前账号不一致，未交接"))
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val window = session.window?.window
        invokeDragWindowExpanded(session, true)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertNotEquals(
            "拒绝后不能留在全屏",
            WindowManager.LayoutParams.MATCH_PARENT,
            window?.attributes?.height,
        )
    }

    private fun invokeDragWindowExpanded(session: VoiceInteractionSession, expanded: Boolean) {
        val method = session.javaClass.getDeclaredMethod("setDragWindowExpanded", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        method.invoke(session, expanded)
    }

    @Test fun slidingUpSendsTheHandoffCommandWithoutClosingTheOverlay() {
        val session = session()
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val before = commands()

        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals("交接必须先请求主进程", listOf("handoff"), commands().drop(before.size))
        // 还没拿到回执：会话必须保持可见（严格交接，不先 hide）。
        assertTrue("没有回执前不得关闭浮层", commands().none { it == "disconnect" })
    }

    @Test fun expiredHandoffDoesNotOpenOnLatePreparation() {
        val session = session()
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val command = sent.last { it.getString("command") == "handoff" }
        assertTrue(command.getLong("deadlineElapsedRealtimeMs") > 0)
        val requestId = command.getString("handoffId").orEmpty()

        shadowOf(android.os.Looper.getMainLooper()).idleFor(6, java.util.concurrent.TimeUnit.SECONDS)
        handoffReply?.send(handoffStateMessage(2, AssistantHandoffTargetFrame(
            conversationId = "thread-9",
            profileId = "profile-1",
            accountId = "account-1",
            agentId = "agent-1",
        ), requestId))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(startedMainIntent(session))
        assertTrue(commands().none { it == "disconnect" })
    }

    @Test fun aRejectedHandoffKeepsTheOverlayAndExplainsWhy() {
        val session = session(handoffFrame = AssistantHandoffRejectedFrame("当前账号不一致，未交接"))
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue("拒绝原因必须原样显示", session.clientOrNull()?.state?.value?.advisory == "当前账号不一致，未交接")
        // 失败路径不关闭浮层、不撤销可见性。
        val afterHandoff = commands().dropWhile { true }.drop(commands().indexOf("handoff") + 1)
        assertTrue("失败时不得断开连接", afterHandoff.none { it == "disconnect" })
    }

    @Test fun aPreparedHandoffOpensTheMainAppWithTheExactHandoffIdentity() {
        val session = session(
            handoffFrame = AssistantHandoffTargetFrame(
                conversationId = "thread-9",
                profileId = "profile-1",
                accountId = "account-1",
                agentId = "agent-1",
            ),
        )
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val started = startedMainIntent(session)
        requireNotNull(started) { "交接成功后必须打开主 App" }
        assertEquals("com.openandroidintelligence.mobile.MainActivity", started.component?.className)
        assertEquals("oai-reply", started.data?.scheme)
        assertEquals(listOf("profile-1", "account-1", "thread-9", "agent-1"), started.data?.pathSegments)
        assertEquals(
            "test-session",
            started.getStringExtra(AssistantHandoffKey.EXTRA_SESSION_TOKEN),
        )
        val requestId = sent.single { it.getString("command") == "handoff" }.getString("handoffId")
        assertEquals(requestId, started.getStringExtra(AssistantHandoffKey.EXTRA_HANDOFF_ID))
        assertTrue(commands().none { it == "disconnect" })
    }

    @Test fun aFailedHandoffAfterSystemHideRetainsTheClientDraftAndAttachmentsForTheNextShow() {
        val prepared = AssistantHandoffTargetFrame("thread-9", "profile-1", "account-1", "agent-1")
        val session = session(handoffFrame = prepared)
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        val client = requireNotNull(session.clientOrNull())
        client.updateDraft("仍由助手保留的原稿")
        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val requestId = sent.single { it.getString("command") == "handoff" }.getString("handoffId").orEmpty()

        session.onHide()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(false, sent.last { it.getString("command") == "presence" }.getBoolean("visible"))
        assertTrue(commands().none { it == "disconnect" })
        val attachment = """[{"draftId":"draft-a","filename":"photo.png","mediaType":"image/png","localState":"READY"}]"""
        handoffReply?.send(handoffStateMessage(++handoffRevisions,
            AssistantHandoffRejectedFrame("主工作台尚未接管"), requestId, attachment))
        shadowOf(android.os.Looper.getMainLooper()).idle()

        session.onShow(Bundle(), 0)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertSame(client, session.clientOrNull())
        assertEquals("仍由助手保留的原稿", client.state.value.draft)
        assertEquals("draft-a", client.state.value.attachments.single().draftId)
        assertEquals("主工作台尚未接管", client.state.value.advisory)
        assertTrue(sent.last { it.getString("command") == "presence" }.getBoolean("visible"))
    }

    @Test fun aConfirmedHandoffAfterSystemHideReleasesTheClient() {
        val prepared = AssistantHandoffTargetFrame("thread-9", "profile-1", "account-1", "agent-1")
        val session = session(handoffFrame = prepared)
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val requestId = sent.single { it.getString("command") == "handoff" }.getString("handoffId").orEmpty()

        session.onHide()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(commands().none { it == "disconnect" })
        handoffReply?.send(handoffStateMessage(++handoffRevisions,
            prepared.copy(phase = AssistantHandoffState.ACCEPTED), requestId))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(session.clientOrNull())
        assertEquals(1, commands().count { it == "disconnect" })
    }

    /** 上一轮被拒后，第二轮按新的请求标识等待准备回执。 */
    @Test fun aSecondHandoffIsNotJudgedByThePreviousRejection() {
        val session = session(
            handoffFrames = listOf(
                AssistantHandoffRejectedFrame("附件仍在上传，交接未完成"),
                AssistantHandoffTargetFrame(
                    conversationId = "thread-9",
                    profileId = "profile-1",
                    accountId = "account-1",
                    agentId = "agent-1",
                ),
            ),
        )
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        // 第一次：被拒，浮层保留。
        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "附件仍在上传，交接未完成",
            session.clientOrNull()?.state?.value?.advisory,
        )

        // 第二次请求按自己的标识读取准备回执。
        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val started = startedMainIntent(session)
        requireNotNull(started) { "本轮准备完成后必须打开主 App" }
        assertEquals("com.openandroidintelligence.mobile.MainActivity", started.component?.className)
    }

    /**
     * 会话打开主 App 时实际使用的 Intent。
     *
     * 真实路径优先走 `VoiceInteractionSession.startAssistantActivity`（助手窗口不是
     * 「可见应用窗口」，普通 `startActivity` 会被后台启动限制静默拒绝）；Robolectric
     * 把它记在会话上，普通 `startActivity` 才记在 Application 上。断言必须两条都看，
     * 否则测试会「因为走了正确路径而失败」。
     */
    private fun startedMainIntent(session: VoiceInteractionSession): android.content.Intent? =
        shadowOf(session).assistantActivityIntents.lastOrNull()
            ?: org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity

    /**
     * 交接命令发不出去（未连接）：拖拽铺满的窗口必须收回。
     *
     * 早退路径若不收回，透明全屏会一直拦住下方 App 的触摸——用户会以为整个手机卡死。
     */
    @Test fun aFailedHandoffCommandRestoresTheCompactWindow() {
        val session = createdSession()
        session.onShow(Bundle(), 0)
        // 故意不接假桥接：客户端为空，requestHandoff 走早退路径。
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val window = session.window?.window
        invokeDragWindowExpanded(session, true)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        invokeRequestHandoff(session)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertNotEquals(
            "命令发送失败后不能留在全屏",
            WindowManager.LayoutParams.MATCH_PARENT,
            window?.attributes?.height,
        )
    }

    /** 拖动中收起助手再唤起：不得继承上一次的全屏窗口。 */
    @Test fun reInvokingAfterADragDoesNotInheritTheFullscreenWindow() {
        val session = createdSession()
        session.onShow(Bundle(), 0)
        attachFakeBridge()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        invokeDragWindowExpanded(session, true)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        session.onHide()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        session.onShow(Bundle(), 0)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val window = session.window?.window
        assertNotEquals(
            "新一次唤起不能继承全屏窗口",
            WindowManager.LayoutParams.MATCH_PARENT,
            window?.attributes?.height,
        )
    }

    private fun invokeRequestHandoff(session: VoiceInteractionSession) {
        val method = session.javaClass.getDeclaredMethod("requestHandoff").apply { isAccessible = true }
        method.invoke(session)
    }
}
