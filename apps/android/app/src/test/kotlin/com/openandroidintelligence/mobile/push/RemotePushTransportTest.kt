package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemotePushTransportTest {
    private val target=RemotePushTarget("https://remote.example","owner",3,"client","sha256:"+"1".repeat(64),"desktop",
        "sha256:"+"2".repeat(64),"phone","sha256:"+"3".repeat(64),"harness","workspace","session")
    private val key = SecretKeySpec(ByteArray(32) { 17 }, "AES")
    private val persistence = DispatchCutPersistence(key)
    private fun store() = EncryptedPushStateStore("remote-test", persistence, key)
    private val clock=TestPushClock()
    private fun runtime(access: PushSystemAccess = PushSystemAccess { true }) = DevicePushRuntime(
        store(), access, clock, 2000,
    )
    private fun ready(vararg targets: RemotePushTarget = arrayOf(target), access: PushSystemAccess = PushSystemAccess { true }) = runtime(access).also {
        val endpoints = targets.map { selected -> selected.endpoint() }.toSet()
        it.configure(PushConfiguration(notifications=NotificationPushSettings(true,NotificationPushScope(setOf("test.app")),endpoints)))
        it.onRemoteAccountChanged(target.origin,target.accountId,target.accountEpoch)
        it.onNotification(PushNotification("key","test.app",clock.epoch,"title","secret body"))
    }
    private class Session(override val target: RemotePushTarget): RemotePushSession {
        var current=true;var sends=0;var notification: JsonValue.JObject?=null
        var beforeNotify: (RemotePushReference) -> Unit = {}
        var onNotify: () -> Unit = {}
        override fun isCurrent()=current
        override suspend fun notifyReference(requestId: String,reference: RemotePushReference,beforeSend: () -> Unit) {
            beforeNotify(reference)
            beforeSend();sends++;notification=reference.encode() as JsonValue.JObject;onNotify()
        }
    }
    private fun transport(runtime: DevicePushRuntime, lookup: (RemotePushTarget) -> Session?) =
        RemotePushTransport(runtime, { selected, action -> lookup(selected)?.let { action(it) } }) { true }

    private fun text(row: JsonValue.JObject,key: String)=JsonFields.string(row,key)!!
    @Test fun 主动通知只受理而不消费且重启后只查回执()=runBlocking {
        val runtime=ready();val session=Session(target)
        val transport=transport(runtime) { session }
        val first=runtime.deliver(transport)
        assertEquals(1,first.accepted);assertEquals(0,first.acknowledged);assertEquals(1,session.sends)
        assertEquals(1,runtime.snapshot().queuedEvents)
        assertFalse(Json.canonical(session.notification!!).contains("secret body"))
        val restored=runtime();restored.onRemoteAccountChanged(target.origin,target.accountId,target.accountEpoch)
        restored.deliver(transport(restored) { session })
        assertEquals(1,session.sends);assertEquals(1,restored.snapshot().queuedEvents)
    }
    @Test fun 其他目标不可达保留队列且切回后仅向原会话主动通知()=runBlocking {
        val runtime=ready();var session=Session(target.copy(sessionId="other"))
        val transport=transport(runtime) { session }
        runtime.deliver(transport);assertEquals(0,session.sends);assertEquals(1,runtime.snapshot().queuedEvents)
        session=Session(target);runtime.deliver(transport)
        assertEquals(1,session.sends);assertEquals(1,runtime.snapshot().queuedEvents)
    }
    @Test fun 持久派发前中断恢复原投递编号且发送前复核权限() = runBlocking {
        val original = cutDuringDispatch(DispatchCut.BEFORE)
        assertEquals(RemotePushDispatchState.PREPARED, original.dispatchState)
        var permission = false
        val restored = runtime(PushSystemAccess { permission })
        restored.signInForPush(target.endpoint())
        val session = Session(target)
        val transport = transport(restored) { session }
        assertEquals(0, restored.deliver(transport).attempted)
        assertEquals(0, session.sends)

        permission = true
        assertEquals(1, restored.deliver(transport).accepted)
        assertEquals(1, session.sends)
        val reference = checkNotNull(session.notification)
        assertEquals(original.deliveryId, text(reference, "deliveryId"))
        assertEquals(original.eventId, text(reference, "eventId"))
        assertEquals(original.payloadDigest, text(reference, "payloadDigest"))
        assertEquals(original.expiresAt, JsonFields.long(reference, "expiresAtEpochMs"))
        assertEquals(setOf(original.deliveryId), store().load().remoteReceipts.keys)
        assertEquals(target, restored.snapshot().configuration.notifications.endpoints.single().remoteTarget)
    }

    @Test fun 持久派发后立即中断恢复只查原回执() = runBlocking {
        val original = cutDuringDispatch(DispatchCut.AFTER)
        assertEquals(RemotePushDispatchState.DISPATCHED, original.dispatchState)
        val restored = runtime().apply { signInForPush(target.endpoint()) }
        val transport = transport(restored) { error("恢复已派发的投递时不应再获取发送会话") }
        val result = restored.deliver(transport)
        assertEquals(0, result.accepted)
        assertEquals(1, result.failures)
        assertEquals(1, result.pending)
        assertEquals(original, store().load().remoteReceipts.getValue(original.deliveryId))
    }

    @Test fun 派发写入前失败时原账本仍在但不能用配置编辑解封() = runBlocking {
        val receipt = assertDispatchWriteFailureClosesRuntime(DispatchCut.BEFORE)
        assertEquals(RemotePushDispatchState.PREPARED, receipt.dispatchState)
    }

    @Test fun 派发落盘后报告失败时恢复进程只查原回执() = runBlocking {
        val receipt = assertDispatchWriteFailureClosesRuntime(DispatchCut.AFTER)
        assertEquals(RemotePushDispatchState.DISPATCHED, receipt.dispatchState)
        val restored = runtime().apply { signInForPush(target.endpoint()) }
        val result = restored.deliver(transport(restored) { error("已派发的投递只能查原回执") })
        assertEquals(1, result.pending)
        assertEquals(0, result.accepted)
        assertEquals(receipt, store().load().remoteReceipts.getValue(receipt.deliveryId))
    }

    private suspend fun assertDispatchWriteFailureClosesRuntime(cut: DispatchCut): RemotePushReceiptRecord {
        val writer = ready()
        val before = writer.snapshot().configuration
        val session = Session(target)
        val transport = transport(writer) { session }
        persistence.cut = cut
        persistence.cutFailure = IOException("模拟派发账本写入故障")

        val attempt = writer.deliver(transport)
        assertTrue(attempt.paused)
        assertEquals(0, session.sends)
        assertFalse(writer.isCollectionAllowed(PushKind.NOTIFICATION))
        assertThrows(PushStateUnavailable::class.java) { writer.configure(before.copy(sms = SmsPushSettings(enabled = true)), before) }
        val retry = runCatching { writer.deliver(transport) }
        assertTrue(retry.exceptionOrNull() is PushStateUnavailable)
        assertEquals(0, session.sends)
        return store().load().remoteReceipts.values.single()
    }

    private suspend fun cutDuringDispatch(cut: DispatchCut): RemotePushReceiptRecord {
        val local = ready()
        val session = Session(target)
        persistence.cut = cut
        val interruption = runCatching { local.deliver(transport(local) { session }) }.exceptionOrNull()
        assertTrue(interruption is SimulatedProcessExit)
        assertEquals(0, session.sends)
        val durable = store().load()
        val receipt = durable.remoteReceipts.values.single()
        assertEquals(receipt.deliveryId, durable.events.single().targets.getValue(receipt.endpoint))
        return receipt
    }

    @Test fun 出网前本机授权变化恢复后仍使用原投递编号() = runBlocking {
        var allowed = true
        val access = PushSystemAccess { allowed }
        val runtime = ready(access = access)
        val session = Session(target)
        val references = mutableListOf<RemotePushReference>()
        session.beforeNotify = { reference ->
            references += reference
            allowed = false
        }
        assertEquals(1, runtime.deliver(transport(runtime) { session }).failures)
        assertEquals(0, session.sends)

        allowed = true
        session.beforeNotify = { references += it }
        val restored = runtime(access).also { it.onRemoteAccountChanged(target.origin, target.accountId, target.accountEpoch) }
        assertEquals(1, restored.deliver(transport(restored) { session }).accepted)
        assertEquals(1, session.sends)
        assertEquals(listOf(references.first(), references.first()), references)
    }

    @Test fun 通知结果未知不重新投递且公开引用不携带授权凭证()=runBlocking {
        val runtime=ready();val session=Session(target)
        session.onNotify={ throw IllegalStateException("连接中断") }
        val transport=transport(runtime) { session }
        runtime.deliver(transport)
        val n=session.notification!!
        assertEquals(RemotePushDispatchState.OUTCOME_UNKNOWN, runtime.remoteLedger.receipt(text(n, "deliveryId"))!!.dispatchState)
        val publicText=Json.canonical(n)
        assertFalse(publicText.contains("token"));assertFalse(publicText.contains("secret body"))
        runtime.deliver(transport)
        assertEquals(1,session.sends);assertEquals(1,runtime.snapshot().queuedEvents)
    }

    @Test fun 多个目标分别打开精确会话且离线目标恢复后沿用原队列() = runBlocking {
        val second = target.copy(hostDeviceId = "desktop-2", workspaceId = "workspace-2", sessionId = "session-2")
        val firstSession = Session(target.copy(names = RemotePushTargetNames(session = "会话已改名")))
        val secondSession = Session(second)
        val runtime = ready(target, second)
        val requested = mutableListOf<RemotePushTarget>()
        var online = mapOf(target to firstSession)
        val transport = transport(runtime) { selected -> requested += selected; online[selected] }

        assertEquals(1, runtime.deliver(transport).accepted)
        assertEquals(setOf(target, second), requested.toSet())
        assertEquals(1, runtime.snapshot().queuedEvents)
        assertEquals(0, secondSession.sends)

        online = mapOf(second to secondSession)
        requested.clear()
        runtime.deliver(transport)
        assertEquals(listOf(second), requested)
        assertEquals(1, firstSession.sends)
        assertEquals(1, secondSession.sends)
        assertNotEquals(text(firstSession.notification!!, "deliveryId"), text(secondSession.notification!!, "deliveryId"))
        assertEquals(text(firstSession.notification!!, "eventId"), text(secondSession.notification!!, "eventId"))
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

    /** 在实际加密持久化的两侧同步中断，重新创建运行时读取保留下来的字节。 */
    private class DispatchCutPersistence(
        private val key: SecretKeySpec,
        private val disk: InMemoryOutboxPersistence = InMemoryOutboxPersistence(),
    ) : EncryptedOutboxPersistence by disk {
        var cut: DispatchCut? = null
        var cutFailure: Throwable = SimulatedProcessExit()

        override fun write(ciphertext: ByteArray) {
            val boundary = cut
            if (boundary == null || !containsDispatch(ciphertext)) {
                disk.write(ciphertext)
                return
            }
            cut = null
            if (boundary == DispatchCut.AFTER) disk.write(ciphertext)
            throw cutFailure
        }

        private fun containsDispatch(ciphertext: ByteArray): Boolean {
            val candidate = InMemoryOutboxPersistence().apply { write(ciphertext) }
            val plaintext = checkNotNull(AesGcmEncryptedBlobStore(candidate, key).readPlaintext())
            return try {
                PushStateCodec.decode(plaintext).remoteReceipts.values.singleOrNull()?.dispatchState == RemotePushDispatchState.DISPATCHED
            } finally { plaintext.fill(0) }
        }
    }

}
