package com.openandroidintelligence.kernel

import com.openandroidintelligence.control.ScreenAction
import com.openandroidintelligence.control.ScreenControlLeaseManager
import com.openandroidintelligence.control.ScreenEffectAuthority
import com.openandroidintelligence.control.ScreenEffectNotStartedException
import com.openandroidintelligence.control.remote.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ScreenGrantDispatchTest {
    private val previousScreen = NativePhoneScreenRegistry.current
    private val previousUi = PhoneLocalControlUiRegistry.current
    private val holder = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
    private val primitive = "kernel.screen.control"
    private val access = ControlAccessBinding(RemoteControlPrincipal(ControlOrigin.fromCanonical("https://remote.example"),
        "account", "controller", "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)), 1, "connection", 1)
    private val binding = RemoteCapabilityBinding(access) { true }
    private val operation = ControlOperation.Screen("snapshot", ScreenAction.Global("back"))
    private val recorded = AtomicBoolean(false)
    private var effects = 0
    private val request = PhoneExecutionContext(ControlRequestScope(
        ControlTaskScope(access.principal, "task", 1, "process"), "request-native-00001"),
        access, "sha256:" + "c".repeat(64), { recorded.set(true) }, {})

    init {
        holder.attachRemoteConnection(binding)
        NativePhoneScreenRegistry.current = screenPort()
        PhoneLocalControlUiRegistry.current = executionOnlyPhoneUi()
    }

    @After fun restoreRegistries() {
        NativePhoneScreenRegistry.current = previousScreen
        PhoneLocalControlUiRegistry.current = previousUi
    }

    @Test fun 派发栅栏后切换到手动拒绝在途的自动操控(): Unit = runBlocking {
        setMode(CapabilityAuthorizationMode.AUTOMATIC)
        val modeRead = CompletableDeferred<Unit>()
        val switchCommitted = CountDownLatch(1)
        val kernel = kernel { id, snapshot ->
            val policy = snapshot.capabilityPolicy(id)
            if (recorded.get() && !modeRead.isCompleted) {
                modeRead.complete(Unit)
                check(switchCommitted.await(10, TimeUnit.SECONDS))
            }
            policy
        }
        val initial = kernel.evaluate(request, binding, operation)
        assertEquals(CapabilityAuthorization.Allowed(), initial.decision)
        val attempt = async(Dispatchers.Default) {
            runCatching { kernel.execute(request, binding, operation, initial.revision) { binding } }
        }
        try {
            withTimeout(10_000) { modeRead.await() }
            setMode(CapabilityAuthorizationMode.MANUAL)
        } finally {
            switchCommitted.countDown()
        }
        val failure = attempt.await().exceptionOrNull() as? ScreenEffectNotStartedException
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", failure?.code)
        assertEquals(0, effects)
        assertEquals(CapabilityAuthorization.AwaitingConfirmation, kernel.evaluate(request, binding, operation).decision)
    }

    @Test fun 手动确认不可跨安装版本签发() {
        setMode(CapabilityAuthorizationMode.MANUAL)
        val kernel = kernel { id, snapshot -> snapshot.capabilityPolicy(id) }
        val pending = kernel.evaluate(request, binding, operation)
        assertEquals(CapabilityAuthorization.AwaitingConfirmation, pending.decision)
        setMode(CapabilityAuthorizationMode.AUTOMATIC)
        setMode(CapabilityAuthorizationMode.MANUAL)
        val failure = assertThrows(ControlRequestException::class.java) {
            kernel.approve(request, binding, operation, pending.revision)
        }
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", failure.code)
        assertEquals(CapabilityAuthorization.AwaitingConfirmation, kernel.evaluate(request, binding, operation).decision)
    }

    @Test fun 切档提交与系统动作同步提交按同一把锁排序(): Unit = runBlocking {
        setMode(CapabilityAuthorizationMode.AUTOMATIC)
        val systemEntered = CompletableDeferred<Unit>()
        val systemMayReturn = CountDownLatch(1)
        val writerEntered = CompletableDeferred<Thread>()
        NativePhoneScreenRegistry.current = screenPort {
            systemEntered.complete(Unit)
            check(systemMayReturn.await(10, TimeUnit.SECONDS))
        }
        val kernel = kernel { id, snapshot -> snapshot.capabilityPolicy(id) }
        val revision = kernel.evaluate(request, binding, operation).revision
        val control = async(Dispatchers.Default) { kernel.execute(request, binding, operation, revision) { binding } }
        try {
            withTimeout(10_000) { systemEntered.await() }
            val writer = async(Dispatchers.Default) {
                writerEntered.complete(Thread.currentThread())
                setMode(CapabilityAuthorizationMode.MANUAL)
            }
            withTimeout(10_000) {
                val thread = writerEntered.await()
                while (thread.state != Thread.State.BLOCKED && !writer.isCompleted) kotlinx.coroutines.yield()
                assertFalse(writer.isCompleted)
            }
            assertEquals(revision, holder.state.value?.revision)
            systemMayReturn.countDown()
            writer.await()
            assertEquals(ControlValue.Boolean(true), control.await().result.values["performed"])
            assertEquals(1, effects)
            assertEquals(CapabilityAuthorization.AwaitingConfirmation, kernel.evaluate(request, binding, operation).decision)
        } finally {
            systemMayReturn.countDown()
        }
    }

    private fun setMode(mode: CapabilityAuthorizationMode) {
        holder.updateCapabilityPolicy(primitive, CapabilityPolicy(mode = mode))
    }

    private fun kernel(policy: (String, PairingGrantState) -> CapabilityPolicy) =
        NativePhoneControlKernel(holder, holder.authorization, { setOf(primitive) }, { setOf(primitive) }, policy, { false })

    private fun screenPort(submit: () -> Unit = {}) = object : NativePhoneScreenPort {
        override fun availability(): String? = null

        override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation, revalidate: () -> Unit,
            effectAuthority: ScreenEffectAuthority, mayRead: () -> Boolean): PhoneControlResult = ScreenControlLeaseManager().withLease(
                "test-dispatch", System.currentTimeMillis() + 60_000, revalidate, context.beforeDispatch,
                effectConfirmation = context.screenEffectConfirmation, effectAuthority = effectAuthority,
            ) { lease ->
                lease.dispatchSystemEffect { submit(); effects++; true }
                lease.confirmSystemEffect()
                PhoneControlResult(ControlValue.Object(mapOf("performed" to ControlValue.Boolean(true))))
            }

        override fun stop() = Unit
    }
}

internal fun executionOnlyPhoneUi() = object : PhoneLocalControlUi {
    override suspend fun confirm(requestId: String, capability: String, localParameters: String?) = error("本用例独立签发操控批准")
    override suspend fun executing(requestId: String) = Unit
    override suspend fun finish(requestId: String) = Unit
    override fun emergencyStop() = Unit
    override val protectedBounds = null
}
