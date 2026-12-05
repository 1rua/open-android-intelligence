package com.openandroidintelligence.mobile.plugins

import android.app.Application
import android.app.KeyguardManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.capability.SmsSendResult
import com.openandroidintelligence.capability.SmsSendStatus
import com.openandroidintelligence.capability.SmsSendSubscriptionBinding
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.facade.ControlRequestParser
import com.openandroidintelligence.gateway.remote.facade.PhoneControlBus
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.TestDocumentKeys
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 真实签名短信插件正常返回结果，经生产结果映射、Bus 与加密账本形成可查询终态。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SmsSendOutcomeHostBusTest {
    @Test fun aRestrictedChannelDeniesRemoteSmsBeforeConfirmationOrSystemSend() = runBlocking {
        assumeTrue(!BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val oldProvider = KernelPrimitiveRegistry.provider("kernel.sms.send")
        var systemSends = 0
        var confirmations = 0
        val provider = object : KernelPrimitiveProvider {
            override val primitiveId = "kernel.sms.send"
            override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray {
                systemSends++
                return """{"status":"sent"}""".encodeToByteArray()
            }
        }
        KernelPrimitiveRegistry.register(provider)
        try {
            val audit = AndroidAuditStore()
            val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
            val trust = DeveloperTrustMode()
            val host = thirdPartyOnlyHost(app, grants, trust, NativePluginLoader(trust), "sms-restricted-bus-test")
            host.installStore.install(TestAlpPackages.compiledSmsPackage())
            host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities),
                host.runtimes, audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
                mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation))
            val keyProvider = object : AesGcmKeyProvider {
                private var key: javax.crypto.SecretKey? = null
                override fun getOrCreate() = key ?: SecretKeySpec(ByteArray(32) { 29 }, "AES").also { key = it }
                override fun delete() { key = null }
            }
            // 使用真实 Remote 装配和 Bus，不能用测试执行器主动拒绝来替代渠道门禁。
            val composition = RemotePhoneControlComposition(app, this@runBlocking, host, grants,
                confirmLocally = { _, _, _ -> confirmations++; true }, metadataKeyProvider = keyProvider)
            try {
                val access = ControlAccessBinding(RemoteControlPrincipal(ControlOrigin.fromCanonical("https://restricted-sms.example"),
                    "sms-account", "controller", "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)), 1, "connection", 1)
                val registration = composition.register(access) { true }
                try {
                    val task = composition.bus.create(access)
                    val request = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to "sms-restricted-request-01",
                        "op" to "plugin.invoke", "args" to mapOf("pluginId" to SMS_PLUGIN_ID,
                            "capabilityId" to "org.openandroidintelligence.sms.send@1.0.0", "method" to "send",
                            "params" to mapOf("subscriptionId" to 2, "recipient" to "+15550001", "text" to "渠道拒绝测试"))))))
                    composition.bus.submit(access, task, request)
                    val running = coroutineContext[Job]!!.children.toList()
                    withTimeout(5_000) { running.forEach { it.join() } }
                    val receipt = JsonFields.obj(composition.bus.receipt(access, task, request.requestId))!!
                    assertEquals("denied", JsonFields.string(receipt, "state"))
                    assertEquals("not_started", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
                    assertEquals("CAPABILITY_UNAVAILABLE", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "error")), "code"))
                    assertEquals(false, JsonFields.bool(receipt, "resultAvailable"))
                    assertEquals(0, confirmations)
                    assertEquals(0, systemSends)
                } finally { registration.close() }
            } finally { composition.close() }
        } finally {
            KernelPrimitiveRegistry.unregister(provider)
            if (oldProvider != null) KernelPrimitiveRegistry.register(oldProvider)
        }
    }

    @Test fun normalUnknownSmsResultKeepsUnknownReceiptAndNeverResendsOnReplayOrRestart() = verify(SendCase.SYSTEM_UNKNOWN)

    @Test fun sentSmsResultKeepsCompletedReceiptAndOneSystemSend() = verify(SendCase.SENT)

    @Test fun 手动短信缺省订阅时显示绑定卡且执行使用未改写的请求() = verify(SendCase.SENT, bundled = true, input = DEFAULT_REQUEST)

    @Test fun 确认窗口打开后关开短信能力时旧确认不能派发() = runBlocking {
        val provider = SmsProbe(DEFAULT_REQUEST)
        withSmsPhone(provider, CapabilityAuthorizationMode.MANUAL, bundled = true, duringConfirmation = { host ->
            host.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, CapabilityPolicy(enabled = false))
            host.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, CapabilityPolicy(enabled = true))
        }) { phone ->
            val task = phone.bus.create(phone.access)
            val request = phone.request(DEFAULT_REQUEST)
            phone.bus.submit(phone.access, task, request)
            awaitCurrentWork()

            val receipt = phone.receipt(task, request)
            assertEquals("denied", JsonFields.string(receipt, "state"))
            assertEquals("not_started", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
            assertEquals("LOCAL_AUTHORIZATION_CHANGED", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "error")), "code"))
            assertEquals(1, phone.confirmations.get())
            assertEquals(0, provider.invocations.get())
            assertEquals(0, provider.systemSends.get())
        }
    }

    @Test fun 短信派发落盘后锁屏时不发送且回执保持未开始() = verify(SendCase.LOCK_AFTER_FENCE)

    @Test fun 短信派发落盘期间关闭本机能力时不发送且保留未开始回执() =
        verify(SendCase.POLICY_REVOKED_DURING_FENCE, bundled = true)

    @Test fun 已发送的短信不能凭提供者抛出的未发送异常改写回执() = verify(SendCase.UNTRUSTED_PROOF_AFTER_SEND)

    @Test fun 短信派发后等待慢回执超过插件预算时保留未知回执() = verify(SendCase.BUDGET_AFTER_DISPATCH)

    @Test fun 短信派发后取消时保留未知回执() = verify(SendCase.CANCEL_AFTER_DISPATCH)

    @Test fun 短信派发后切换只读仍保留已确认的系统回执() = verify(SendCase.READ_ONLY_BEFORE_RECEIPT, bundled = true)

    // 内置短信自动档使用本机订阅快照，缺省字段在远程和原语请求中始终缺省。
    @Test fun bundledAutomaticSendsWithBoundDefaultAndWithoutConfirmation() = runBlocking {
        val provider = SmsProbe(DEFAULT_REQUEST)
        withSmsPhone(provider, CapabilityAuthorizationMode.AUTOMATIC, bundled = true) { phone ->
            val task = phone.bus.create(phone.access)
            val request = phone.request(DEFAULT_REQUEST)
            phone.bus.submit(phone.access, task, request)
            awaitCurrentWork()

            val receipt = phone.receipt(task, request)
            assertEquals("completed", JsonFields.string(receipt, "state"))
            assertEquals("succeeded", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
            assertEquals("sent", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "result")), "status"))
            assertEquals(0, phone.confirmations.get())
            assertTrue(provider.subscriptionProbes.get() > 0)
            assertEquals(1, provider.invocations.get())
            assertEquals(1, provider.systemSends.get())
        }
    }

    @Test fun bundledReadOnlyRejectsBeforeSubscriptionProbeOrSend() = runBlocking {
        val provider = SmsProbe(DEFAULT_REQUEST)
        withSmsPhone(provider, CapabilityAuthorizationMode.READ_ONLY, bundled = true) { phone ->
            val task = phone.bus.create(phone.access)
            val request = phone.request(DEFAULT_REQUEST)
            phone.bus.submit(phone.access, task, request)
            awaitCurrentWork()

            val receipt = phone.receipt(task, request)
            assertEquals("denied", JsonFields.string(receipt, "state"))
            assertEquals("not_started", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
            assertEquals("LOCAL_CAPABILITY_DISABLED", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "error")), "code"))
            assertEquals(false, JsonFields.bool(receipt, "resultAvailable"))
            assertEquals(0, phone.confirmations.get())
            assertEquals(0, provider.subscriptionProbes.get())
            assertEquals(0, provider.invocations.get())
            assertEquals(0, provider.systemSends.get())
        }
    }

    private fun verify(scenario: SendCase, bundled: Boolean = false, input: String = EXPLICIT_REQUEST) = runBlocking {
        val provider = SmsProbe(input, scenario)
        withSmsPhone(provider, CapabilityAuthorizationMode.MANUAL, bundled) { phone ->
            val observed = OutcomeBus(this, phone, scenario)
            val task = observed.bus.create(phone.access)
            val request = phone.request(input)
            runSendCase(phone.access, observed, task, request, provider, scenario)

            val expectedSends = when (scenario) {
                SendCase.LOCK_AFTER_FENCE, SendCase.POLICY_REVOKED_DURING_FENCE -> 0
                else -> 1
            }
            assertTrue(observed.fenceWasPersisted)
            assertEquals(expectedSends, provider.systemSends.get())
            val row = observed.ledger.read { it.values.single { saved -> saved.requestId == request.requestId } }
            assertFinalRow(scenario, row)
            assertReceiptAndReplay(observed.bus, phone.access, request, row)
            assertEquals(expectedSends, provider.systemSends.get())
            assertEquals(1, phone.confirmations.get())
            assertRestoredReceipt(observed, phone.access, row)
            assertEquals(expectedSends, provider.systemSends.get())
            assertUnknownResultIsScopedToSmsSend(phone.entry)
        }
    }

    private suspend fun CoroutineScope.runSendCase(
        access: ControlAccessBinding, observed: OutcomeBus, task: String, request: ParsedControlRequest,
        provider: SmsProbe, scenario: SendCase,
    ) {
        observed.bus.submit(access, task, request)
        try {
            if (scenario == SendCase.READ_ONLY_BEFORE_RECEIPT) {
                withTimeout(4_000) { provider.dispatched.await() }
                observed.useReadOnly()
                provider.allowReceipt.complete(Unit)
            }
            if (scenario == SendCase.CANCEL_AFTER_DISPATCH) {
                withTimeout(4_000) { provider.dispatched.await() }
                observed.bus.submit(access, task, smsCancelRequest(request.requestId))
            }
            awaitCurrentWork(12_000)
        } finally {
            observed.unlock()
        }
    }

    private suspend fun CoroutineScope.assertReceiptAndReplay(
        bus: PhoneControlBus, access: ControlAccessBinding, request: ParsedControlRequest, row: ControlRequestMetadata,
    ) {
        val resultAvailable = row.state == ControlRequestState.COMPLETED
        assertSmsStatus(bus, access, row, "sms-status-request-01", resultAvailable)
        val receipt = JsonFields.obj(bus.receipt(access, row.taskSessionId, request.requestId))!!
        assertEquals(resultAvailable, JsonFields.bool(receipt, "resultAvailable"))
        val result = JsonFields.field(receipt, "result")
        if (resultAvailable) assertEquals("sent", JsonFields.string(JsonFields.obj(result), "status"))
        else assertNull(result)
        assertEquals(receipt, bus.submit(access, row.taskSessionId, request))
        awaitCurrentWork()
    }

    private fun assertRestoredReceipt(observed: OutcomeBus, access: ControlAccessBinding, row: ControlRequestMetadata) {
        val restoredLedger = observed.reopenLedger()
        val restarted = observed.createBus(restoredLedger)
        assertSmsStatus(restarted, access, row, "sms-status-restart-01", false)
        assertThrows(ControlRequestException::class.java) { restarted.create(access, row.taskSessionId) }
        assertEquals(row, restoredLedger.read { it.getValue(row.key) })
    }

    private suspend fun CoroutineScope.awaitCurrentWork(timeoutMillis: Long = 5_000) {
        val running = coroutineContext[Job]!!.children.toList()
        withTimeout(timeoutMillis) { running.joinAll() }
    }

    private suspend fun CoroutineScope.withSmsPhone(
        provider: SmsProbe,
        mode: CapabilityAuthorizationMode,
        bundled: Boolean = false,
        duringConfirmation: (ProductionPluginHost) -> Unit = {},
        verify: suspend (SmsPhone) -> Unit,
    ) {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<Application>()
        requireNotNull(app.contentResolver.acquireContentProviderClient("${app.packageName}.androidx-startup")).close()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val oldProvider = KernelPrimitiveRegistry.provider(provider.primitiveId)
        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        KernelPrimitiveRegistry.register(provider)
        try {
            val (host, grants) = smsHost(app, bundled)
            val entry = host.entries(SMS_PLUGIN_ID).single { it.id == "$SMS_PLUGIN_ID.send" }
            setSmsMode(host, entry, mode, bundled)
            val access = ControlAccessBinding(RemoteControlPrincipal(ControlOrigin.fromCanonical("https://sms-outcome.example"),
                "sms-account", "controller", "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)), 1, "connection", 1)
            val confirmations = AtomicInteger()
            val phone = RemotePhoneControlComposition(app, this, host, grants, metadataKeyProvider = TestDocumentKeys,
                confirmLocally = { _, capability, localParameters ->
                    assertEquals("$SMS_PLUGIN_ID.send", capability)
                    assertEquals(LOCAL_CONFIRMATION, localParameters)
                    confirmations.incrementAndGet()
                    duringConfirmation(host)
                    true
                })
            try {
                phone.register(access) { true }.use {
                    verify(SmsPhone(app, phone, access, entry, confirmations,
                        revokeBundledSms = { host.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, CapabilityPolicy(enabled = false)) },
                        useReadOnly = { setSmsMode(host, entry, CapabilityAuthorizationMode.READ_ONLY, bundled) }))
                }
            } finally { phone.close() }
        } finally {
            activity.close()
            KernelPrimitiveRegistry.unregister(provider)
            if (oldProvider != null) KernelPrimitiveRegistry.register(oldProvider)
            Thread.setDefaultUncaughtExceptionHandler(oldHandler)
        }
    }

    private fun smsHost(app: Application, bundled: Boolean): Pair<ProductionPluginHost, PairingGrantStateHolder> {
        val audit = AndroidAuditStore()
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        val trust = DeveloperTrustMode()
        val loader = NativePluginLoader(trust)
        val host = if (bundled) {
            // 只替换 APK 资产读取，沿用生产宿主的官方能力注册和策略映射。
            ProductionPluginHost(app, grants, trust, loader, "sms-bundled-outcome-test", BuiltInPackageReader { plugin ->
                if (plugin != BundledPlugin.SMS) throw BundledPluginUnavailable(plugin)
                TestAlpPackages.compiledBundledPackage(plugin)
            })
        } else {
            thirdPartyOnlyHost(app, grants, trust, loader, "sms-outcome-test").also {
                it.installStore.install(TestAlpPackages.compiledSmsPackage())
            }
        }
        host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities),
            host.runtimes, audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
            mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation))
        return host to grants
    }

    private fun setSmsMode(host: ProductionPluginHost, entry: VerifiedCapability, mode: CapabilityAuthorizationMode, bundled: Boolean) {
        val policy = CapabilityPolicy(mode = mode)
        if (bundled) {
            assertTrue(host.isBuiltIn(SMS_PLUGIN_ID))
            assertTrue(host.isEnabled(SMS_PLUGIN_ID))
            assertTrue(host.installStore.listInstalled().none { it.pluginId == SMS_PLUGIN_ID })
            host.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, policy)
        } else {
            host.enable(SMS_PLUGIN_ID, true)
            host.setCapabilityPolicy(SMS_PLUGIN_ID, entry.key, policy)
        }
    }

    private class SmsPhone(
        val app: Application,
        val composition: RemotePhoneControlComposition,
        val access: ControlAccessBinding,
        val entry: VerifiedCapability,
        val confirmations: AtomicInteger,
        val revokeBundledSms: () -> Unit,
        val useReadOnly: () -> Unit,
    ) {
        val bus get() = composition.bus

        fun request(parameters: String): ParsedControlRequest = ControlRequestParser.parse(Json.canonical(Json.of(mapOf(
            "request_id" to "sms-outcome-request-01", "op" to "plugin.invoke", "args" to mapOf(
                "pluginId" to SMS_PLUGIN_ID, "capabilityId" to entry.key, "method" to "send", "params" to Json.parse(parameters),
            ),
        ))))

        fun receipt(task: String, request: ParsedControlRequest): JsonValue.JObject =
            requireNotNull(JsonFields.obj(bus.receipt(access, task, request.requestId)))
    }

    private class OutcomeBus(
        private val scope: CoroutineScope, private val phone: SmsPhone, private val scenario: SendCase,
    ) : PhoneControlExecutor by phone.composition {
        private val persistence = FileEncryptedOutboxPersistence(File(phone.app.noBackupFilesDir, "sms-outcome-test.enc"))
        private var beforeFenceWrite: (() -> Unit)? = null
        private val observedPersistence = object : EncryptedOutboxPersistence by persistence {
            override fun write(ciphertext: ByteArray) {
                // 在派发事务内撤销真实设置，账本仍要写入并同步到磁盘。
                beforeFenceWrite?.invoke()
                persistence.write(ciphertext)
            }
        }
        private val keyguard = shadowOf(phone.app.getSystemService(KeyguardManager::class.java))
        val ledger = reopenLedger()
        val bus = createBus(ledger)
        var fenceWasPersisted = false
            private set

        fun unlock() = keyguard.setKeyguardLocked(false)
        fun useReadOnly() = phone.useReadOnly()

        fun reopenLedger() = ControlMetadataStore(AesGcmEncryptedBlobStore(observedPersistence, SecretKeySpec(ByteArray(32) { 23 }, "AES")))

        fun createBus(store: ControlMetadataStore) = PhoneControlBus(scope, store, this, phone.bus.strings)

        override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation) =
            phone.composition.execute(context.copy(consumeSmsSendEffect = { observePersistedFence(context) }), operation)

        private fun observePersistedFence(context: PhoneExecutionContext) {
            if (scenario == SendCase.POLICY_REVOKED_DURING_FENCE) beforeFenceWrite = phone.revokeBundledSms
            try { context.consumeSmsSendEffect() } finally { beforeFenceWrite = null }
            val row = ledger.read { rows -> rows.values.single { it.requestId == context.scope.requestId } }
            fenceWasPersisted = row.state == ControlRequestState.RUNNING && row.executionFence
            // 锁屏发生在派发许可持久化之后、发送端口执行之前。
            if (scenario == SendCase.LOCK_AFTER_FENCE) keyguard.setKeyguardLocked(true)
        }
    }

    private class SmsProbe(expectedRequest: String, private val scenario: SendCase = SendCase.SENT) : KernelPrimitiveProvider {
        override val primitiveId = "kernel.sms.send"
        private val expectedInput = expectedRequest.encodeToByteArray()
        val subscriptionProbes = AtomicInteger()
        val invocations = AtomicInteger()
        val systemSends = AtomicInteger()
        val dispatched = CompletableDeferred<Unit>()
        val allowReceipt = CompletableDeferred<Unit>()

        override fun confirmationBinding(input: ByteArray): String {
            subscriptionProbes.incrementAndGet()
            assertArrayEquals(expectedInput, input)
            return SUBSCRIPTION_BINDING
        }

        override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray {
            invocations.incrementAndGet()
            assertArrayEquals(expectedInput, input)
            assertEquals(SUBSCRIPTION_BINDING, currentCoroutineContext()[SmsSendSubscriptionBinding]?.binding)
            requireNotNull(context.submitSmsEffect).invoke(input, {}) {
                systemSends.incrementAndGet()
                dispatched.complete(Unit)
            }
            return when (scenario) {
                SendCase.BUDGET_AFTER_DISPATCH, SendCase.CANCEL_AFTER_DISPATCH -> awaitCancellation()
                SendCase.UNTRUSTED_PROOF_AFTER_SEND -> throw SmsSendDeniedBeforeSystemEffect("LOCAL_AUTHORIZATION_CHANGED")
                SendCase.SYSTEM_UNKNOWN -> sendResult(unknown = true)
                SendCase.READ_ONLY_BEFORE_RECEIPT -> receiveKnownResult()
                else -> sendResult(unknown = false)
            }
        }

        private suspend fun receiveKnownResult(): ByteArray {
            allowReceipt.await()
            val confirmed = SmsSendResult(SmsSendStatus.SENT, 2, 2, 0)
            requireNotNull(currentCoroutineContext()[SmsSendSubscriptionBinding]).recordResult(confirmed)
            return Json.canonical(Json.of(confirmed.receiptFields())).encodeToByteArray()
        }

        private fun sendResult(unknown: Boolean) = Json.canonical(Json.of(mapOf(
            "status" to if (unknown) "outcome_unknown" else "sent", "segmentCount" to 2,
            "sentSegments" to if (unknown) 1 else 2, "failedSegments" to 0,
            "failureCode" to "OUTCOME_UNKNOWN".takeIf { unknown },
        ))).encodeToByteArray()
    }

    private enum class SendCase {
        SENT, SYSTEM_UNKNOWN, LOCK_AFTER_FENCE, POLICY_REVOKED_DURING_FENCE, UNTRUSTED_PROOF_AFTER_SEND,
        BUDGET_AFTER_DISPATCH, CANCEL_AFTER_DISPATCH, READ_ONLY_BEFORE_RECEIPT,
    }

    private fun smsCancelRequest(targetId: String) = ControlRequestParser.parse(Json.canonical(Json.of(mapOf(
        "request_id" to "sms-cancel-request-01", "op" to "request.cancel", "args" to mapOf("targetRequestId" to targetId),
    ))))

    private fun assertFinalRow(scenario: SendCase, row: ControlRequestMetadata) {
        val (state, execution, errorCode) = when (scenario) {
            SendCase.SENT, SendCase.READ_ONLY_BEFORE_RECEIPT -> Triple(ControlRequestState.COMPLETED, ControlExecutionStatus.SUCCEEDED, null)
            SendCase.LOCK_AFTER_FENCE -> Triple(ControlRequestState.DENIED, ControlExecutionStatus.NOT_STARTED, "BACKGROUND_PERMISSION_REQUIRED")
            SendCase.POLICY_REVOKED_DURING_FENCE -> Triple(ControlRequestState.DENIED, ControlExecutionStatus.NOT_STARTED, "LOCAL_AUTHORIZATION_CHANGED")
            SendCase.SYSTEM_UNKNOWN -> unknownReceipt("SMS_SEND_OUTCOME_UNKNOWN")
            SendCase.UNTRUSTED_PROOF_AFTER_SEND -> unknownReceipt("CAPABILITY_DENIED")
            SendCase.BUDGET_AFTER_DISPATCH -> unknownReceipt("CONTROL_EXECUTION_FAILED")
            SendCase.CANCEL_AFTER_DISPATCH -> unknownReceipt("CONTROL_REQUEST_CANCELLED")
        }
        assertTrue(row.executionFence)
        assertEquals(state, row.state)
        assertEquals(execution, row.execution)
        assertEquals(errorCode, row.errorCode)
    }

    private fun unknownReceipt(code: String) = Triple(ControlRequestState.OUTCOME_UNKNOWN, ControlExecutionStatus.UNKNOWN, code)

    private fun assertSmsStatus(
        bus: PhoneControlBus, access: ControlAccessBinding, row: ControlRequestMetadata, requestId: String, resultAvailable: Boolean,
    ) {
        val query = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to requestId,
            "op" to "request.status", "args" to mapOf("targetRequestId" to row.requestId, "targetTaskSessionId" to row.taskSessionId)))))
        val answer = JsonFields.obj(bus.submit(access, "control-bus", query))!!
        val metadata = JsonFields.obj(JsonFields.field(answer, "result"))!!
        assertEquals(row.state.wire, JsonFields.string(metadata, "state"))
        assertEquals(row.execution.wire, JsonFields.string(JsonFields.obj(JsonFields.field(metadata, "execution")), "status"))
        assertEquals(row.errorCode, JsonFields.string(JsonFields.obj(JsonFields.field(metadata, "error")), "code"))
        assertEquals(resultAvailable, JsonFields.bool(metadata, "resultAvailable"))
        assertFalse(Json.canonical(metadata).contains("短信私密正文"))
        assertFalse(Json.canonical(metadata).contains("+15550001"))
    }

    private fun assertUnknownResultIsScopedToSmsSend(entry: VerifiedCapability) {
        // 插件结果中的同名字段不能改变其他能力的终态。
        val unknown = Json.parse("""{"status":"outcome_unknown"}""")
        val read = entry.copy(id = "org.openandroidintelligence.sms.query", primitives = setOf("kernel.sms.read"))
        val other = entry.copy(identity = entry.identity.copy(pluginId = "org.example.other"))
        assertEquals(PhoneControlCompletion.SUCCEEDED, phonePluginResult(read, unknown).completion)
        assertEquals(PhoneControlCompletion.SUCCEEDED, phonePluginResult(other, unknown).completion)
    }

    private companion object {
        const val SUBSCRIPTION_BINDING = "2:0:7:65"
        // 测试远程参数按规范排序，以字节比较判断宿主有无填入缺省字段。
        const val DEFAULT_REQUEST = """{"recipient":"+15550001","text":"短信私密正文"}"""
        const val EXPLICIT_REQUEST = """{"recipient":"+15550001","subscriptionId":2,"text":"短信私密正文"}"""
        const val LOCAL_CONFIRMATION = """{"boundSubscriptionId":2,"recipient":"+15550001","text":"短信私密正文"}"""
    }
}
