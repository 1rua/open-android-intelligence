package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcHostHandler
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteSignalServiceHostCandidateTest {
    @Test fun Host单个候选清理取消不应切断已认证通道() = runBlocking {
        val fixture = HostRtcAnnouncementFixture(this, null, unregister = { scope ->
            if (scope.connectionId == "candidate-cancel") throw kotlinx.coroutines.CancellationException("候选已取消")
        })
        try {
            fixture.startRelay()
            fixture.rejectCandidate(fixture.turnCandidate("candidate-cancel"))
            fixture.expectPong("still-online")
            fixture.sendRequest()
            fixture.assertResponse()
            assertNull(fixture.firstCloseCode)
        } finally {
            fixture.shutdown()
        }
    }

    @Test fun Host立即撤权时单个候选清理失败不应切断已认证通道() = runBlocking {
        val fixture = HostRtcAnnouncementFixture(this, null, unregister = { scope ->
            when (scope.connectionId) {
                "candidate-cancel" -> throw kotlinx.coroutines.CancellationException("候选已取消")
                "candidate-failure" -> throw java.io.IOException("候选清理失败")
            }
        })
        try {
            fixture.startRelay()
            for (id in listOf("candidate-cancel", "candidate-failure")) {
                val candidate = fixture.turnCandidate(id)
                fixture.rejectCandidate(candidate, "PERMISSION_DENIED")
                fixture.expectPong("still-online")
                assertFalse(fixture.hasTunnel(candidate))
                assertNull(fixture.firstCloseCode)
            }
            fixture.sendRequest()
            fixture.assertResponse()
        } finally {
            fixture.shutdown()
        }
    }

    @Test fun Host旧连接清理回调失败和迟到错误不影响新连接的首次请求() = runBlocking {
        val registered = mutableSetOf<RemoteRpcConnectionScope>()
        val fixture = HostRtcAnnouncementFixture(this, null, register = { registered += it }, unregister = { scope ->
            registered -= scope
            if (scope.connectionId != "reconnect") throw java.io.IOException("旧连接清理回调失败")
        })
        try {
            fixture.startRelay()
            fixture.authenticateOverRelay(fixture.turnCandidate("reconnect"))
            assertEquals("CONNECTION_REPLACED", fixture.firstCloseCode)
            assertEquals(listOf("reconnect"), registered.map { it.connectionId })
        } finally {
            fixture.shutdown()
        }
        assertTrue(registered.isEmpty())
    }

    @Test fun Host新连接登记失败保留旧连接授权及其在途请求() = runBlocking {
        val entered = CompletableDeferred<RemoteRpcConnectionScope>()
        val release = CompletableDeferred<Unit>()
        val registered = mutableSetOf<RemoteRpcConnectionScope>()
        val handler = object : RemoteRpcHostHandler {
            override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject): JsonValue {
                entered.complete(scope)
                release.await()
                return obj("ok" to (scope in registered))
            }
            override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
        }
        val fixture = HostRtcAnnouncementFixture(this, null, handler, register = { scope ->
            registered += scope
            if (scope.connectionId == "reconnect") throw RemoteRpcException("CONNECTION_FAILED")
        }, unregister = { registered -= it })
        try {
            fixture.startRelay()
            fixture.sendRequest()
            val original = withTimeout(5_000) { entered.await() }
            fixture.authenticateOverRelay(fixture.turnCandidate("reconnect"), expectFailure = true)
            assertNull("认证登记失败不能中止旧连接的任务", fixture.firstCloseCode)
            assertEquals(setOf(original), registered)
            release.complete(Unit)
            fixture.assertResponse()
        } finally {
            fixture.shutdown()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun Host在三十秒后仅回收未认证的并行候选() = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val worker = CoroutineScope(coroutineContext + StandardTestDispatcher(scheduler))
        val fixture = HostRtcAnnouncementFixture(worker, "p2p")
        // 只驱动当前时刻的信令，真实 WebSocket 帧到齐后再推进超时。
        val pump = launch {
            while (isActive) {
                scheduler.runCurrent()
                delay(1)
            }
        }
        try {
            fixture.start().invoke()
            fixture.assertWaitingForClientChoice()
            fixture.sendClientChoiceAndNoise("p2p")
            fixture.assertNoiseHandshakeAndAuthentication()
            val candidate = fixture.turnCandidate()
            scheduler.advanceTimeBy(29_999)
            assertTrue(fixture.hasTunnel(candidate))
            scheduler.advanceTimeBy(2)
            assertFalse("超时后应回收未握手候选", fixture.hasTunnel(candidate))
            assertNull("已认证的直连不受候选超时影响", fixture.firstCloseCode)
        } finally {
            pump.cancel()
            fixture.shutdown()
            scheduler.runCurrent()
        }
    }

    @Test fun Host按上游限制同一客户端的未认证连接且成功认证后归还名额() = runBlocking {
        val fixture = HostRtcAnnouncementFixture(this, "p2p")
        try {
            val openDirect = fixture.start()
            fixture.turnCandidate("second")
            fixture.turnCandidate("third")
            fixture.turnCandidate("fourth", expected = "connect.rejected")
            openDirect()
            fixture.assertWaitingForClientChoice()
            fixture.sendClientChoiceAndNoise("p2p")
            fixture.assertNoiseHandshakeAndAuthentication()
            fixture.turnCandidate("retry")
            assertNull("第四条候选不得挤掉先前的直连", fixture.firstCloseCode)
        } finally {
            fixture.shutdown()
        }
    }

    @Test fun Host保留已认证直连直到同一客户端的新连接完成认证() = runBlocking {
        val fixture = HostRtcAnnouncementFixture(this, "p2p")
        try {
            fixture.start().invoke()
            fixture.assertWaitingForClientChoice()
            fixture.sendClientChoiceAndNoise("p2p")
            fixture.assertNoiseHandshakeAndAuthentication()

            val reconnect = fixture.turnCandidate()
            assertNull("未认证的新候选不能挤掉正在使用的直连", fixture.firstCloseCode)
            fixture.authenticateOverRelay(reconnect)
            assertEquals("CONNECTION_REPLACED", fixture.firstCloseCode)
            fixture.expectPong("replacement-complete")
        } finally {
            fixture.shutdown()
        }
    }

    @Test fun Host接受同一客户端的并行TURN候选后首条直连仍可完成认证() = runBlocking {
        val fixture = HostRtcAnnouncementFixture(this, "p2p")
        try {
            val openDirect = fixture.start()
            openDirect()
            fixture.assertWaitingForClientChoice()
            fixture.turnCandidate()
            assertNull("第二条候选不能提前关闭直连", fixture.firstCloseCode)
            fixture.sendClientChoiceAndNoise("p2p")
            fixture.assertNoiseHandshakeAndAuthentication()
            fixture.expectPong("direct-won")
        } finally {
            fixture.shutdown()
        }
    }
}
