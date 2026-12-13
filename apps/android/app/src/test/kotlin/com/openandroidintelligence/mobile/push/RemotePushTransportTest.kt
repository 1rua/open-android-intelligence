package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import java.io.IOException
import java.util.TimeZone
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemotePushTransportTest {
    private val target = testPushEndpoint("desktop").remoteTarget
    private val key = SecretKeySpec(ByteArray(32) { 17 }, "AES")
    private val persistence = DispatchCutPersistence()
    private val clock = TestPushClock()

    private fun runtime(access: PushSystemAccess = PushSystemAccess { true }) = DevicePushRuntime(
        EncryptedPushStateStore("remote-test", persistence, key), access, clock, 2_000,
    )

    private fun ready(vararg targets: RemotePushTarget = arrayOf(target), access: PushSystemAccess = PushSystemAccess { true }) =
        runtime(access).apply {
            val endpoints = targets.mapTo(linkedSetOf()) { it.endpoint() }
            configure(PushConfiguration(
                notifications = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), endpoints),
                sms = SmsPushSettings(true, SmsPushScope(), endpoints),
            ))
            signInForPush(target.endpoint())
            onNotification(PushNotification("key", "test.app", clock.epoch, "标题", " 首行\n\r\n尾行 ", "测试应用", "私密渠道"))
        }

    private fun transport(lookup: (RemotePushTarget) -> TestPushSession?) =
        RemotePushTransport(testPushTemplates, { selected, action -> lookup(selected)?.let { action(it) } }) { true }

    @Test fun 主动通知按采集时区投递完整多行原文且成功出队后重启不重投() = runBlocking {
        val zone = TimeZone.getDefault()
        val local = try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            ready()
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            runtime().apply { signInForPush(target.endpoint()) }
        } finally {
            TimeZone.setDefault(zone)
        }
        val session = TestPushSession(target)
        val sender = transport { session }
        assertEquals(1, local.deliver(sender).delivered)
        assertEquals("【通知】\n来源：测试应用\n标题：标题\n时间：2027-01-15 16:00:00 +08:00\n正文：\n 首行\n\r\n尾行 ", session.messages.single())
        assertEquals(0, local.snapshot().queuedEvents)
        val restored = runtime().apply { signInForPush(target.endpoint()) }
        assertEquals(0, restored.deliver(sender).attempted)
        assertEquals(1, session.messages.size)
    }

    @Test fun 错误账号代次或设备密钥及其他会话不可改投且恢复后仅送达原会话() = runBlocking {
        val local = ready()
        val alternatives = listOf(
            target.copy(accountEpoch = 4), target.copy(clientDeviceId = "other"),
            target.copy(clientKeyFingerprint = "sha256:" + "4".repeat(64)),
            target.copy(hostKeyFingerprint = "sha256:" + "4".repeat(64)),
            target.copy(phoneHostKeyFingerprint = "sha256:" + "4".repeat(64)),
            target.copy(phoneHostDeviceId = "other"), target.copy(accountId = "other"),
            target.copy(hostDeviceId = "other"), target.copy(backend = "other"),
            target.copy(workspaceId = "other"), target.copy(sessionId = "other"),
        )
        for (wrong in alternatives) {
            val session = TestPushSession(wrong)
            assertEquals(0, local.deliver(transport { session }).delivered)
            assertTrue(session.attempts.isEmpty())
            assertEquals(1, local.snapshot().pendingDeliveries)
        }
        val session = TestPushSession(target)
        assertEquals(1, local.deliver(transport { session }).delivered)
        assertEquals(1, session.messages.size)
        assertEquals(0, local.snapshot().queuedEvents)
    }

    @Test fun 持久派发前中断恢复原投递编号且发送前复核权限() = runBlocking {
        val original = cutDuringDispatch(DispatchCut.BEFORE)
        var permission = false
        val restored = runtime(PushSystemAccess { permission }).apply { signInForPush(target.endpoint()) }
        val session = TestPushSession(target)
        val sender = transport { session }
        assertEquals(0, restored.deliver(sender).attempted)
        assertTrue(session.messages.isEmpty())
        permission = true
        assertEquals(1, restored.deliver(sender).delivered)
        assertEquals(listOf(original), session.attempts)
        assertEquals(1, session.messages.size)
        assertEquals(target, restored.snapshot().configuration.notifications.endpoints.single().remoteTarget)
    }

    @Test fun 持久派发后立即中断恢复不重投() = runBlocking {
        cutDuringDispatch(DispatchCut.AFTER)
        assertUnknownOnRestart()
    }

    @Test fun 派发写入前失败时原队列仍在但不能用配置编辑解封() = runBlocking {
        assertDispatchWriteFailureClosesRuntime(DispatchCut.BEFORE)
        val restored = runtime().apply { signInForPush(target.endpoint()) }
        assertEquals(0, restored.snapshot().unknownDeliveries)
        assertEquals(1, restored.deliver(transport { TestPushSession(it) }).delivered)
    }

    @Test fun 派发落盘后报告失败时恢复进程不得重投() = runBlocking {
        assertDispatchWriteFailureClosesRuntime(DispatchCut.AFTER)
        assertUnknownOnRestart()
    }

    private suspend fun assertUnknownOnRestart() {
        val restored = runtime().apply { signInForPush(target.endpoint()) }
        assertEquals(1, restored.snapshot().unknownDeliveries)
        val result = restored.deliver(transport { error("结果未知不得再打开会话") })
        assertEquals(0, result.attempted)
        assertEquals(1, result.pending)
        assertTrue(pushCycleComplete(restored.snapshot(), false))
    }

    private suspend fun assertDispatchWriteFailureClosesRuntime(cut: DispatchCut) {
        val writer = ready()
        val before = writer.snapshot().configuration
        val session = TestPushSession(target)
        val sender = transport { session }
        persistence.cut = cut
        persistence.cutFailure = IOException("模拟派发状态写入故障")
        val attempt = writer.deliver(sender)
        assertTrue(attempt.paused)
        assertTrue(session.messages.isEmpty())
        assertFalse(writer.isCollectionAllowed(PushKind.NOTIFICATION))
        assertThrows(PushStateUnavailable::class.java) { writer.configure(before.copy(retentionHours = 24), before) }
        assertTrue(runCatching { writer.deliver(sender) }.exceptionOrNull() is PushStateUnavailable)
        assertTrue(session.messages.isEmpty())
    }

    private suspend fun cutDuringDispatch(cut: DispatchCut): String {
        val local = ready()
        val session = TestPushSession(target)
        persistence.cut = cut
        val interruption = runCatching { local.deliver(transport { session }) }.exceptionOrNull()
        assertTrue(interruption is SimulatedProcessExit)
        assertTrue(session.messages.isEmpty())
        return session.attempts.single()
    }

    @Test fun 出网前本机授权变化恢复后仍使用原投递编号() = runBlocking {
        var allowed = true
        val access = PushSystemAccess { allowed }
        val local = ready(access = access)
        val session = TestPushSession(target)
        session.beforeDispatch = { allowed = false }
        assertEquals(1, local.deliver(transport { session }).failures)
        assertTrue(session.messages.isEmpty())
        allowed = true
        session.beforeDispatch = null
        val restored = runtime(access).apply { signInForPush(target.endpoint()) }
        assertEquals(1, restored.deliver(transport { session }).delivered)
        assertEquals(1, session.messages.size)
        assertEquals(2, session.attempts.size)
        assertEquals(session.attempts.first(), session.attempts.last())
    }

    @Test fun 正文出站后失联不重新投递() = runBlocking {
        val local = ready()
        val session = TestPushSession(target)
        session.afterSend = { throw IllegalStateException("连接中断") }
        val sender = transport { session }
        assertEquals(1, local.deliver(sender).failures)
        assertEquals(1, local.snapshot().unknownDeliveries)
        assertEquals(0, local.deliver(sender).attempted)
        assertEquals(1, session.messages.size)
        assertUnknownOnRestart()
    }

    @Test fun 多个目标分别打开精确会话且离线目标恢复后沿用原队列() = runBlocking {
        val second = target.copy(hostDeviceId = "desktop-2", workspaceId = "workspace-2", sessionId = "session-2")
        val firstSession = TestPushSession(target.copy(names = RemotePushTargetNames(session = "会话已改名")))
        val secondSession = TestPushSession(second)
        val local = ready(target, second)
        val requested = mutableListOf<RemotePushTarget>()
        var online = mapOf(target to firstSession)
        val sender = transport { selected -> requested += selected; online[selected] }
        assertEquals(1, local.deliver(sender).delivered)
        assertEquals(setOf(target, second), requested.toSet())
        assertEquals(1, local.snapshot().queuedEvents)
        assertTrue(secondSession.messages.isEmpty())
        online = mapOf(second to secondSession)
        requested.clear()
        assertEquals(1, local.deliver(sender).delivered)
        assertEquals(listOf(second), requested)
        assertNotEquals(firstSession.attempts.single(), secondSession.attempts.single())
        assertEquals(firstSession.messages.single(), secondSession.messages.single())
    }

    @Test fun 存储名称改变且端点与编码的路由身份保持一致() {
        val first = target.copy(names = RemotePushTargetNames("主机", "Agent", "工作区", "原会话名"))
        val renamed = first.copy(names = first.names.copy(session = "新会话名"))
        assertEquals(first.endpoint(), renamed.endpoint())
        assertEquals(first.encode(), renamed.encode())
        assertNotEquals(first.encodeStored(), renamed.encodeStored())
        assertEquals(renamed.names, RemotePushTarget.decode(renamed.encodeStored()).names)
    }

    private enum class DispatchCut { BEFORE, AFTER }
    private class SimulatedProcessExit : Error()

    /** 在实际加密提交两侧同步中断，恢复时仅通过公开投递行为判断结果。 */
    private class DispatchCutPersistence(
        private val disk: InMemoryOutboxPersistence = InMemoryOutboxPersistence(),
    ) : EncryptedOutboxPersistence by disk {
        var cut: DispatchCut? = null
        var cutFailure: Throwable = SimulatedProcessExit()

        override fun write(ciphertext: ByteArray) {
            val boundary = cut
            if (boundary != DispatchCut.BEFORE) disk.write(ciphertext)
            if (boundary != null) {
                cut = null
                throw cutFailure
            }
        }
    }
}

/** 仅替换外部会话，在真实发送点的两侧注入断线、取消等故障。 */
internal class TestPushSession(override val target: RemotePushTarget) : RemotePushSession {
    val attempts = mutableListOf<String>()
    val messages = mutableListOf<String>()
    var beforeDispatch: (() -> Unit)? = null
    var afterSend: (() -> PushOutcome)? = null
    override fun isCurrent() = true
    override suspend fun sendText(
        requestId: String, text: String, beforeSend: () -> Unit, beginDispatch: () -> Unit,
    ): PushOutcome {
        attempts += requestId
        beforeDispatch?.invoke()
        beforeSend()
        beginDispatch()
        beforeSend()
        messages += text
        return afterSend?.invoke() ?: PushOutcome.DELIVERED
    }
}

/** 无 Android 环境的队列测试使用与收件会话约定的格式。 */
internal val testPushTemplates = PushMessageTemplates(
    "【通知】\n来源：%s\n时间：%s\n正文：\n%s",
    "【通知】\n来源：%s\n标题：%s\n时间：%s\n正文：\n%s",
    "【短信】\n发件人：%s\n时间：%s\n正文：\n%s",
)
