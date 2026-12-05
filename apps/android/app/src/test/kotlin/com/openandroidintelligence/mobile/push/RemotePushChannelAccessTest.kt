package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePushChannelAccessTest {
    @Test fun 已过期通道不能派发请求() = runTest {
        val channel = TestChannel()
        val guarded = channel.bound { false }.guarded()
        val result = runCatching { guarded.invoke("catalog.list", JsonValue.JObject(emptyList())) }
        assertTrue(result.isFailure)
        assertEquals(0, channel.invocations)
    }

    @Test fun 独立通道关闭后拒绝迟到响应() = runTest {
        var current = true
        val channel = TestChannel { current = false }
        val guarded = channel.bound { current }.guarded()
        val result = runCatching { guarded.invoke("catalog.list", JsonValue.JObject(emptyList())) }
        assertTrue(result.isFailure)
        assertEquals(1, channel.invocations)
    }

    @Test fun 派发前本机撤销能阻止调用() = runTest {
        val channel = TestChannel()
        val guarded = channel.bound { true }.guarded { throw CancellationException("已撤销") }
        val result = runCatching { guarded.invoke("catalog.list", JsonValue.JObject(emptyList())) }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(0, channel.invocations)
    }

    @Test fun 出网前的授权检查不会在请求返回后再次作为出网前检查执行() = runTest {
        var requestStarted = false
        val channel = TestChannel { requestStarted = true }
        val guarded = channel.bound { true }.guarded { check(!requestStarted) }

        guarded.invoke("catalog.list", JsonValue.JObject(emptyList()))

        assertEquals(1, channel.invocations)
    }

    private class TestChannel(private val onRequest: () -> Unit = {}) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "owner", "host", "push", "connection", 1)
        override val capabilities = emptySet<String>()
        override val events = emptyFlow<RemoteRpcEvent>()
        var invocations = 0

        fun bound(current: () -> Boolean): RemotePushChannel = RemotePushChannel(
            this, AuthenticatedRemotePeer(scope, "push-key", "host-key", RemoteRole.CLIENT), current,
        )

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            invocations++
            onRequest()
            return JsonValue.JObject(emptyList())
        }

        override suspend fun close() { }
    }
}
