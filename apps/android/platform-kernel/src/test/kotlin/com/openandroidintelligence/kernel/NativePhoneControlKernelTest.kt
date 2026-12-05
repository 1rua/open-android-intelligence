package com.openandroidintelligence.kernel

import com.openandroidintelligence.control.ScreenAction
import com.openandroidintelligence.control.ScreenEffectAuthority
import com.openandroidintelligence.control.ScreenReadQuery
import com.openandroidintelligence.control.remote.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NativePhoneControlKernelTest {
    private fun access(device: String = "controller") = ControlAccessBinding(RemoteControlPrincipal(ControlOrigin.fromCanonical("https://remote.example"),
        "account", device, "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)), 1, "connection", 1)
    private fun request(access: ControlAccessBinding) = PhoneExecutionContext(ControlRequestScope(
        ControlTaskScope(access.principal, "task", 1, "process"), "request-native-00001"), access, "sha256:" + "c".repeat(64), {}, {})
    @Test fun 三档本机策略分别裁决屏幕读图和操控() {
        val holder = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
        val binding = RemoteCapabilityBinding(access()) { true }
        holder.attachRemoteConnection(binding)
        val control = "kernel.screen.control"
        val primitives = setOf("kernel.screen.read", "kernel.screen.capture", control)
        var writePolicy = CapabilityPolicy(enabled = false, mode = CapabilityAuthorizationMode.READ_ONLY)
        val kernel = NativePhoneControlKernel(holder, holder.authorization, { primitives }, { primitives },
            { primitive, _ -> if (primitive == control) writePolicy else CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY) }, { false })
        val action = ControlOperation.Screen("snapshot", ScreenAction.Global("back"))
        val context = request(binding.access)
        assertEquals(CapabilityAuthorization.Allowed(), kernel.evaluate(context, binding, ControlOperation.DumpTree(ScreenReadQuery())).decision)
        assertEquals(CapabilityAuthorization.Allowed(), kernel.evaluate(context, binding, ControlOperation.CaptureSom).decision)
        assertEquals(CapabilityAuthorization.Denied("LOCAL_CAPABILITY_DISABLED"), kernel.evaluate(context, binding, action).decision)
        writePolicy = CapabilityPolicy(mode = CapabilityAuthorizationMode.MANUAL)
        assertEquals(CapabilityAuthorization.AwaitingConfirmation, kernel.evaluate(context, binding, action).decision)
        writePolicy = CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC)
        assertEquals(CapabilityAuthorization.Allowed(), kernel.evaluate(context, binding, action).decision)
    }

    @Test fun 读取自动允许不授予独立的截图权限() {
        val holder = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
        val binding = RemoteCapabilityBinding(access()) { true }; holder.attachRemoteConnection(binding)
        val primitives = setOf("kernel.screen.read", "kernel.screen.capture")
        var capturePolicy = CapabilityPolicy()
        val kernel = NativePhoneControlKernel(holder, holder.authorization, { primitives }, { primitives },
            { primitive, _ -> if (primitive == "kernel.screen.read") CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC) else capturePolicy },
            { false })
        val context = request(binding.access)
        assertEquals(CapabilityAuthorization.Allowed(), kernel.evaluate(context, binding, ControlOperation.DumpTree(ScreenReadQuery())).decision)
        assertEquals(CapabilityAuthorization.AwaitingConfirmation, kernel.evaluate(context, binding, ControlOperation.CaptureSom).decision)
        capturePolicy = CapabilityPolicy(enabled = false, mode = CapabilityAuthorizationMode.AUTOMATIC)
        assertEquals(CapabilityAuthorization.Denied("LOCAL_CAPABILITY_DISABLED"), kernel.evaluate(context, binding, ControlOperation.CaptureSom).decision)
    }

    @Test fun 免确认读树无需窗口即可执行并交付正文(): Unit = runBlocking {
        val holder = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
        val binding = RemoteCapabilityBinding(access()) { true }
        val primitives = setOf("kernel.screen.read")
        var mode = CapabilityAuthorizationMode.READ_ONLY
        val kernel = NativePhoneControlKernel(holder, holder.authorization, { primitives }, { primitives },
            { _, _ -> CapabilityPolicy(mode = mode) }, { false })
        val oldScreen = NativePhoneScreenRegistry.current
        val oldUi = PhoneLocalControlUiRegistry.current
        val tree = ControlValue.Object(mapOf("snapshotId" to ControlValue.Text("native-tree")))
        NativePhoneScreenRegistry.current = object : NativePhoneScreenPort {
            override fun availability(): String? = null
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation,
                revalidate: () -> Unit, effectAuthority: ScreenEffectAuthority, mayRead: () -> Boolean): PhoneControlResult {
                assertTrue(operation is ControlOperation.DumpTree)
                revalidate()
                return PhoneControlResult(tree)
            }
            override fun stop() = Unit
        }
        PhoneLocalControlUiRegistry.current = null
        try {
            holder.attachRemoteConnection(binding).use {
                for (readMode in listOf(CapabilityAuthorizationMode.READ_ONLY, CapabilityAuthorizationMode.AUTOMATIC)) {
                    mode = readMode
                    val context = request(binding.access)
                    val operation = ControlOperation.DumpTree(ScreenReadQuery())
                    val revision = kernel.evaluate(context, binding, operation).revision
                    val result = kernel.execute(context, binding, operation, revision) { binding }
                    assertEquals(tree, result.result)
                    requireNotNull(result.requireContentAccess).invoke(binding.access)
                }
            }
        } finally {
            NativePhoneScreenRegistry.current = oldScreen
            PhoneLocalControlUiRegistry.current = oldUi
        }
    }

    @Test fun 屏幕正文回读复核当前连接锁屏和读取许可(): Unit = runBlocking {
        val holder = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
        val access = access()
        var connected = true
        val original = RemoteCapabilityBinding(access) { connected }
        holder.attachRemoteConnection(original)
        val reconnect = RemoteCapabilityBinding(access.copy(connectionId = "second", connectionGeneration = 2)) { true }
        val primitives = setOf("kernel.screen.read", "kernel.screen.capture", "kernel.screen.control")
        var captureEnabled = true
        var readMode = CapabilityAuthorizationMode.AUTOMATIC
        val kernel = NativePhoneControlKernel(holder, holder.authorization, { primitives }, { primitives }, { primitive, _ ->
            when (primitive) {
                "kernel.screen.capture" -> CapabilityPolicy(enabled = captureEnabled, mode = CapabilityAuthorizationMode.AUTOMATIC)
                "kernel.screen.read" -> CapabilityPolicy(mode = readMode)
                else -> CapabilityPolicy()
            }
        }, { false })
        var locked = false
        val oldScreen = NativePhoneScreenRegistry.current
        val oldUi = PhoneLocalControlUiRegistry.current
        NativePhoneScreenRegistry.current = observationPort { locked }
        PhoneLocalControlUiRegistry.current = executionOnlyPhoneUi()
        try {
            val capture = request(access)
            val captureRevision = kernel.evaluate(capture, original, ControlOperation.CaptureSom).revision
            val screenshot = kernel.execute(capture, original, ControlOperation.CaptureSom, captureRevision) { reconnect }
            val control = ControlOperation.Screen("snapshot", ScreenAction.Global("back"))
            val action = request(access)
            val revision = kernel.evaluate(action, original, control).revision
            kernel.approve(action, original, control, revision)
            val observation = kernel.execute(action, original, control, revision) { reconnect }
            assertNotNull(observation.ui)
            kernel.finish(action, original)
            connected = false
            holder.attachRemoteConnection(reconnect)
            val checkScreenshot = requireNotNull(screenshot.requireContentAccess)
            val checkObservation = requireNotNull(observation.requireContentAccess)
            checkScreenshot(reconnect.access)
            checkObservation(reconnect.access)
            locked = true
            assertEquals("SCREEN_DEVICE_LOCKED", assertThrows(ControlRequestException::class.java) { checkScreenshot(reconnect.access) }.code)
            locked = false
            captureEnabled = false
            assertThrows(ControlRequestException::class.java) { checkScreenshot(reconnect.access) }
            readMode = CapabilityAuthorizationMode.MANUAL
            assertThrows(ControlRequestException::class.java) { checkObservation(reconnect.access) }
        } finally {
            NativePhoneScreenRegistry.current = oldScreen
            PhoneLocalControlUiRegistry.current = oldUi
        }
    }

    private fun observationPort(isLocked: () -> Boolean) = object : NativePhoneScreenPort {
        override fun availability() = "SCREEN_DEVICE_LOCKED".takeIf { isLocked() }
        override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation, revalidate: () -> Unit,
            effectAuthority: ScreenEffectAuthority, mayRead: () -> Boolean): PhoneControlResult {
            revalidate()
            val ui = if (operation is ControlOperation.Screen && mayRead())
                ControlValue.Object(mapOf("snapshotId" to ControlValue.Text("observed"))) else null
            return PhoneControlResult(ControlValue.Object(emptyMap()), ui = ui)
        }
        override fun stop() = Unit
    }

    @Test fun 原生端口确认动作后撤销读屏许可仅拦截观察(): Unit = runBlocking {
        val holder = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
        val binding = RemoteCapabilityBinding(access()) { true }
        holder.attachRemoteConnection(binding)
        val read = "kernel.screen.read"
        val primitives = setOf(read, "kernel.screen.control")
        val automaticRead = CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC)
        holder.updateCapabilityPolicy(read, automaticRead)
        val kernel = NativePhoneControlKernel(holder, holder.authorization, { primitives }, { primitives },
            { primitive, snapshot -> snapshot.capabilityPolicy(primitive) }, { false })
        val oldScreen = NativePhoneScreenRegistry.current
        val oldUi = PhoneLocalControlUiRegistry.current
        var effects = 0
        NativePhoneScreenRegistry.current = object : NativePhoneScreenPort {
            override fun availability(): String? = null
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation, revalidate: () -> Unit,
                effectAuthority: ScreenEffectAuthority, mayRead: () -> Boolean): PhoneControlResult {
                revalidate()
                context.beforeDispatch()
                effects++
                assertTrue(mayRead())
                holder.updateCapabilityPolicy(read, automaticRead.copy(enabled = false))
                return PhoneControlResult(ControlValue.Object(mapOf("performed" to ControlValue.Boolean(true))),
                    ui = ControlValue.Object(mapOf("snapshotId" to ControlValue.Text("observed"))))
            }
            override fun stop() = Unit
        }
        PhoneLocalControlUiRegistry.current = executionOnlyPhoneUi()
        try {
            val operation = ControlOperation.Screen("snapshot", ScreenAction.Global("home"))
            val context = request(binding.access)
            val revision = kernel.evaluate(context, binding, operation).revision
            kernel.approve(context, binding, operation, revision)
            val result = kernel.execute(context, binding, operation, revision) { binding }
            assertEquals(1, effects)
            assertEquals(ControlValue.Boolean(true), result.result.values["performed"])
            val checkObservation = requireNotNull(result.requireContentAccess)
            assertThrows(ControlRequestException::class.java) { checkObservation(binding.access) }
            holder.updateCapabilityPolicy(read, automaticRead)
            assertThrows(ControlRequestException::class.java) { checkObservation(binding.access) }
        } finally {
            NativePhoneScreenRegistry.current = oldScreen
            PhoneLocalControlUiRegistry.current = oldUi
        }
    }

    @Test fun revokedConnectionAndLocalOffDecisionRejectEvenAfterApproval() {
        val holder = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
        var current = true; val access = access(); val binding = RemoteCapabilityBinding(access) { current }; holder.attachRemoteConnection(binding)
        val primitive = setOf("kernel.screen.read")
        val kernel = NativePhoneControlKernel(holder, holder.authorization, { primitive }, { primitive }, { _, _ -> CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY) }, { false })
        val operation = ControlOperation.DumpTree(ScreenReadQuery())
        assertTrue(kernel.evaluate(request(access), binding, operation).decision is CapabilityAuthorization.Allowed)
        holder.updatePrimitive("kernel.screen.read", false)
        assertThrows(ControlRequestException::class.java) { kernel.evaluate(request(access), binding, operation) }
        current = false
        assertThrows(ControlRequestException::class.java) { kernel.evaluate(request(access), binding, operation) }
    }
    @Test fun authoritativeEmergencyStateRejectsPreviouslyApprovedAndNewControlRequests() {
        val holder = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
        val binding = RemoteCapabilityBinding(access()) { true }; holder.attachRemoteConnection(binding)
        var stopped = false
        val primitives = setOf("kernel.screen.control")
        val kernel = NativePhoneControlKernel(holder, holder.authorization, { primitives }, { primitives }, { _, _ -> CapabilityPolicy() }, { stopped })
        val context = request(access()); val operation = ControlOperation.Screen("snapshot", ScreenAction.Global("back"))
        val revision = kernel.evaluate(context, binding, operation).revision
        kernel.approve(context, binding, operation, revision)
        assertTrue(kernel.evaluate(context, binding, operation).decision is CapabilityAuthorization.Allowed)
        stopped = true
        assertThrows(ControlRequestException::class.java) { kernel.evaluate(context, binding, operation) }
        assertThrows(ControlRequestException::class.java) { kernel.approve(context, binding, operation, revision) }
    }
}
