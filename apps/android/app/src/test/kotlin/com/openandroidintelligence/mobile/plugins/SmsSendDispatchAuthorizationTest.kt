package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class SmsSendDispatchAuthorizationTest {
    private val policyKey = BuiltInDeviceCapability.SMS.policyKey
    private val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
    private val automatic = setMode(CapabilityAuthorizationMode.AUTOMATIC)
    private var fences = 0
    private var sends = 0
    private val authorization = SmsSendDispatchAuthorization({ fences++ }, {})

    @Test fun 派发记录已落盘但只读先提交时不调用系统() {
        authorization.persistFence()
        setMode(CapabilityAuthorizationMode.READ_ONLY)
        val denied = assertThrows(CapabilityDenied::class.java) { submit() }
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", authorization.proofFor(denied)?.code)
        assertEquals(1, fences)
        assertEquals(0, sends)
    }

    @Test fun 等待系统提交返回期间切档不能先完成(): Unit = runBlocking {
        val systemEntered = CompletableDeferred<Unit>()
        val allowReturn = CountDownLatch(1)
        val writerEntered = CompletableDeferred<Thread>()
        val system = async(Dispatchers.Default) {
            authorization.persistFence()
            submit {
                systemEntered.complete(Unit)
                check(allowReturn.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            withTimeout(10_000) { systemEntered.await() }
            val writer = async(Dispatchers.Default) {
                writerEntered.complete(Thread.currentThread())
                setMode(CapabilityAuthorizationMode.READ_ONLY)
            }
            withTimeout(10_000) {
                val thread = writerEntered.await()
                while (thread.state != Thread.State.BLOCKED && !writer.isCompleted) yield()
                assertFalse(writer.isCompleted)
            }
            assertEquals(automatic, grants.state.value?.revision)
            allowReturn.countDown()
            system.await()
            assertTrue(writer.await() > automatic)
            assertEquals(1, fences)
            assertEquals(1, sends)
        } finally {
            allowReturn.countDown()
        }
    }

    @Test fun 系统提交抛错不可证明未发送() {
        authorization.persistFence()
        val denied = assertThrows(CapabilityDenied::class.java) { submit { throw CapabilityDenied("SYSTEM_SEND_FAILED") } }
        assertNull(authorization.proofFor(denied))
        assertEquals(1, sends)
    }

    private fun setMode(mode: CapabilityAuthorizationMode): Long =
        grants.updateCapabilityPolicy(policyKey, CapabilityPolicy(mode = mode)).revision

    private fun submit(systemCall: () -> Unit = {}) {
        authorization.submit(grants, automatic, systemTarget = {}, localAuthorization = {}) {
            sends++
            systemCall()
        }
    }
}
