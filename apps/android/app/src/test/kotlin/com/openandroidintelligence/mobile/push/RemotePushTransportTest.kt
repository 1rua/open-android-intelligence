package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemotePushTransportTest {
    private val target=RemotePushTarget("https://remote.example","owner",3,"client","sha256:"+"1".repeat(64),"desktop",
        "sha256:"+"2".repeat(64),"phone","sha256:"+"3".repeat(64),"harness","workspace","session")
    private val persistence=InMemoryOutboxPersistence()
    private val clock=TestPushClock()
    private fun runtime(access: PushSystemAccess = PushSystemAccess { true }) = DevicePushRuntime(
        EncryptedPushStateStore("remote-test", persistence, SecretKeySpec(ByteArray(32) { 17 }, "AES")), access, clock, 2000,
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
    @Test fun 主动通知只受理而不消费且重启不重发未知通知()=runBlocking {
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
    @Test fun prepared持久栅栏后崩溃不会重新发送且完整目标往返不串号()=runBlocking {
        val runtime=ready()
        var delivery: PushDelivery?=null
        runtime.deliver(object: PushTransport {
            override suspend fun verifyEndpoint(endpoint: PushEndpoint)=EndpointVerification.VALID
            override suspend fun send(value: PushDelivery,stillAuthorized: () -> Boolean): PushReceipt {
                delivery=value
                val prepared=runtime.prepareRemoteDelivery(value)
                return PushReceipt(value.endpoint,value.event.eventId,prepared.receipt.deliveryId,PushReceiptState.ACCEPTED)
            }
            override suspend fun poll(delivery: PushDelivery,deliveryId: String,stillAuthorized: () -> Boolean)=error("不应轮询")
        })
        val restored=runtime();restored.onRemoteAccountChanged(target.origin,target.accountId,target.accountEpoch)
        val saved=restored.snapshot().configuration.notifications.endpoints.single()
        assertEquals(target,saved.remoteTarget)
        assertEquals(target,RemotePushTarget.decode(Json.parse(Json.canonical(target.encodeStored()))))
        assertNotEquals(saved,target.copy(hostKeyFingerprint="sha256:"+"4".repeat(64)).endpoint())
        val session=Session(target)
        restored.deliver(transport(restored) { session })
        assertEquals(0,session.sends);assertEquals(1,restored.snapshot().pendingDeliveries)
        assertNotNull(delivery)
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
        assertEquals("outcome_unknown",runtime.remoteReceipt(text(n,"deliveryId"))!!.dispatchState)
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
}
