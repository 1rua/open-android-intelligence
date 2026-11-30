package com.openandroidintelligence.mobile.plugins

import android.app.Application
import android.app.KeyguardManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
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

    @Test fun 短信派发落盘后锁屏时不发送且回执保持未开始() = verify(SendCase.LOCK_AFTER_FENCE)

    @Test fun 已发送的短信不能凭提供者抛出的未发送异常改写回执() = verify(SendCase.UNTRUSTED_PROOF_AFTER_SEND)

    private enum class SendCase { SENT, SYSTEM_UNKNOWN, LOCK_AFTER_FENCE, UNTRUSTED_PROOF_AFTER_SEND }

    private fun verify(scenario: SendCase) = runBlocking {
        // 返回值与重放断言依赖真实 WASM 运行时；受限渠道由上面的真实装配拒绝用例覆盖。
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<Application>()
        requireNotNull(app.contentResolver.acquireContentProviderClient("${app.packageName}.androidx-startup")).close()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        val oldProvider = KernelPrimitiveRegistry.provider("kernel.sms.send")
        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        var systemSends = 0
        var confirmations = 0
        val provider = object : KernelPrimitiveProvider {
            override val primitiveId = "kernel.sms.send"
            override fun confirmationBinding(input: ByteArray) = "sim:2:card-outcome-test"
            override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray {
                requireNotNull(context.beforeSystemEffect).invoke(input)
                systemSends++
                if (scenario == SendCase.UNTRUSTED_PROOF_AFTER_SEND) throw SmsSendBackgroundPermissionDeniedBeforeSystemEffect()
                val unknown = scenario == SendCase.SYSTEM_UNKNOWN
                return Json.canonical(Json.of(mapOf("status" to if (unknown) "outcome_unknown" else "sent", "segmentCount" to 2,
                    "sentSegments" to if (unknown) 1 else 2, "failedSegments" to 0,
                    "failureCode" to "OUTCOME_UNKNOWN".takeIf { unknown }))).encodeToByteArray()
            }
        }
        KernelPrimitiveRegistry.register(provider)
        try {
            val audit = AndroidAuditStore()
            val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
            val trust = DeveloperTrustMode()
            val host = thirdPartyOnlyHost(app, grants, trust, NativePluginLoader(trust), "sms-outcome-test")
            host.installStore.install(TestAlpPackages.compiledSmsPackage())
            host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities),
                host.runtimes, audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
                mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation))
            host.enable(SMS_PLUGIN_ID, true)
            val entry = host.entries(SMS_PLUGIN_ID).single { it.id.endsWith(".send") }
            val access = ControlAccessBinding(RemoteControlPrincipal(ControlOrigin.fromCanonical("https://sms-outcome.example"),
                "sms-account", "controller", "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)), 1, "connection", 1)
            val phone = RemotePhoneControlComposition(app, this@runBlocking, host, grants, metadataKeyProvider = TestDocumentKeys,
                confirmLocally = { _, _, _ -> confirmations++; true })
            try {
                phone.register(access) { true }
                val params = Json.parse("""{"subscriptionId":2,"recipient":"+15550001","text":"短信私密正文"}""")
                val persistence = FileEncryptedOutboxPersistence(File(app.noBackupFilesDir, "sms-outcome-test.enc"))
                fun ledger() = ControlMetadataStore(AesGcmEncryptedBlobStore(persistence, SecretKeySpec(ByteArray(32) { 23 }, "AES")))
                val firstLedger = ledger()
                var observedFence = false
                val executor = object : PhoneControlExecutor by phone {
                    override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation) =
                        phone.execute(context.copy(consumeSmsSendEffect = {
                            context.consumeSmsSendEffect()
                            val row = firstLedger.read { rows -> rows.values.single { it.requestId == context.scope.requestId } }
                            observedFence = row.state == ControlRequestState.RUNNING && row.executionFence
                            // 恰在一次性派发记录写入之后、进入短信系统调用之前锁屏。
                            if (scenario == SendCase.LOCK_AFTER_FENCE) keyguard.setKeyguardLocked(true)
                        }), operation)
                }
                val bus = PhoneControlBus(this@runBlocking, firstLedger, executor, phone.bus.strings)
                val task = bus.create(access)
                val request = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to "sms-outcome-request-01",
                    "op" to "plugin.invoke", "args" to mapOf("pluginId" to SMS_PLUGIN_ID, "capabilityId" to entry.key,
                        "method" to "send", "params" to params)))))
                bus.submit(access, task, request)
                val running = coroutineContext[Job]!!.children.toList()
                try { withTimeout(5_000) { running.joinAll() } }
                finally { keyguard.setKeyguardLocked(false) }
                val expectedSends = if (scenario == SendCase.LOCK_AFTER_FENCE) 0 else 1
                assertTrue(observedFence)
                assertEquals(expectedSends, systemSends)
                val (state, execution, errorCode) = when (scenario) {
                    SendCase.SENT -> Triple(ControlRequestState.COMPLETED, ControlExecutionStatus.SUCCEEDED, null)
                    SendCase.SYSTEM_UNKNOWN -> Triple(ControlRequestState.OUTCOME_UNKNOWN, ControlExecutionStatus.UNKNOWN, "SMS_SEND_OUTCOME_UNKNOWN")
                    SendCase.LOCK_AFTER_FENCE -> Triple(ControlRequestState.DENIED, ControlExecutionStatus.NOT_STARTED, "BACKGROUND_PERMISSION_REQUIRED")
                    SendCase.UNTRUSTED_PROOF_AFTER_SEND -> Triple(ControlRequestState.OUTCOME_UNKNOWN, ControlExecutionStatus.UNKNOWN, "BACKGROUND_PERMISSION_REQUIRED")
                }
                val row = firstLedger.read { it.values.single { saved -> saved.requestId == request.requestId } }
                assertTrue(row.executionFence)
                assertEquals(state, row.state)
                assertEquals(execution, row.execution)
                assertEquals(errorCode, row.errorCode)
                fun assertStatus(targetBus: PhoneControlBus, requestId: String, resultAvailable: Boolean) {
                    val query = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to requestId,
                        "op" to "request.status", "args" to mapOf("targetRequestId" to request.requestId, "targetTaskSessionId" to task)))))
                    val answer = JsonFields.obj(targetBus.submit(access, "control-bus", query))!!
                    val metadata = JsonFields.obj(JsonFields.field(answer, "result"))!!
                    assertEquals(state.wire, JsonFields.string(metadata, "state"))
                    assertEquals(execution.wire,
                        JsonFields.string(JsonFields.obj(JsonFields.field(metadata, "execution")), "status"))
                    assertEquals(errorCode, JsonFields.string(JsonFields.obj(JsonFields.field(metadata, "error")), "code"))
                    assertEquals(resultAvailable, JsonFields.bool(metadata, "resultAvailable"))
                    assertFalse(Json.canonical(metadata).contains("短信私密正文"))
                }
                val resultAvailable = state == ControlRequestState.COMPLETED
                assertStatus(bus, "sms-status-request-01", resultAvailable)
                val receipt = JsonFields.obj(bus.receipt(access, task, request.requestId))!!
                assertEquals(resultAvailable, JsonFields.bool(receipt, "resultAvailable"))
                if (resultAvailable) assertEquals("sent", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "result")), "status"))
                else assertNull(JsonFields.field(receipt, "result"))
                assertEquals(receipt, bus.submit(access, task, request))
                val replay = coroutineContext[Job]!!.children.toList()
                withTimeout(5_000) { replay.forEach { it.join() } }
                assertEquals(expectedSends, systemSends)
                assertEquals(1, confirmations)
                val restoredLedger = ledger()
                val restarted = PhoneControlBus(this@runBlocking, restoredLedger, executor, phone.bus.strings)
                assertStatus(restarted, "sms-status-restart-01", false)
                assertThrows(ControlRequestException::class.java) { restarted.create(access, task) }
                assertEquals(row, restoredLedger.read { it.getValue(row.key) })
                assertEquals(expectedSends, systemSends)

                // 同样的 JSON 不能更改其他插件或读取能力的控制终态。
                val rawUnknown = Json.parse("""{"status":"outcome_unknown"}""")
                assertEquals(PhoneControlCompletion.SUCCEEDED,
                    phonePluginResult(entry.copy(id = "org.openandroidintelligence.sms.query", primitives = setOf("kernel.sms.read")), rawUnknown).completion)
                assertEquals(PhoneControlCompletion.SUCCEEDED,
                    phonePluginResult(entry.copy(identity = entry.identity.copy(pluginId = "org.example.other")), rawUnknown).completion)
            } finally { phone.close() }
        } finally {
            activity.close()
            KernelPrimitiveRegistry.unregister(provider)
            if (oldProvider != null) KernelPrimitiveRegistry.register(oldProvider)
            Thread.setDefaultUncaughtExceptionHandler(oldHandler)
        }
    }
}
