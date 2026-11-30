package com.openandroidintelligence.mobile.plugins

import android.app.Application
import android.app.KeyguardManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.control.remote.ControlAccessBinding
import com.openandroidintelligence.control.remote.ControlOperation
import com.openandroidintelligence.control.remote.ControlOrigin
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.control.remote.ControlRequestState
import com.openandroidintelligence.control.remote.ParsedControlRequest
import com.openandroidintelligence.control.remote.PhoneControlExecutor
import com.openandroidintelligence.control.remote.PhoneExecutionContext
import com.openandroidintelligence.control.remote.PluginBackgroundPermissionDeniedBeforeStart
import com.openandroidintelligence.control.remote.RemoteControlPrincipal
import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.ControlMetadataStore
import com.openandroidintelligence.encrypted.store.FileEncryptedOutboxPersistence
import com.openandroidintelligence.gateway.remote.facade.ControlRequestParser
import com.openandroidintelligence.gateway.remote.facade.PhoneControlBus
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.TestDocumentKeys
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.notification.control.NotificationPolicyPort
import com.openandroidintelligence.notification.control.NotificationPolicySnapshot
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome
import com.openandroidintelligence.plugin.pkg.PluginIdentity
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteNotificationHostBusTest {
    private val access = ControlAccessBinding(
        RemoteControlPrincipal(ControlOrigin.fromCanonical("https://notifications.example"), "notification-account",
            "controller", "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)),
        authorizationEpoch = 1, connectionId = "notification-connection", connectionGeneration = 1,
    )
    private val systemQueries = CopyOnWriteArrayList<Pair<String, JsonValue>>()
    private var confirmations = 0
    private var rejectConfirmation = false
    private var providerFailure: String? = null
    private var providerUnavailable: String? = null

    @Test
    fun approvedNotificationReturnsItsRecordOnceAndANewRequestStillNeedsConsent() = withDataHost { _, bus ->
        verifyReceipts(bus)
    }

    @Test
    fun automaticNotificationReadCompletesWithoutLocalConfirmation() = withDataHost { host, bus ->
        host.setCapabilityPolicy(NOTIFICATION_PLUGIN_ID, PairingGrantCapabilities.NOTIFICATIONS,
            CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
        val task = bus.create(access)
        val request = notificationQuery("notification-automatic-01")
        bus.submit(access, task, request)
        coroutineContext.job.children.toList().joinAll()

        val receipt = JsonFields.obj(bus.receipt(access, task, request.requestId))
        assertEquals("completed", JsonFields.string(receipt, "state"))
        assertEquals(true, JsonFields.bool(receipt, "resultAvailable"))
        assertEquals(0, confirmations)
        assertEquals(1, systemQueries.size)
    }

    @Test
    fun notificationResultsHideTheirBodyAfterPolicyOrSystemPermissionIsRevoked() = withDataHost { host, bus ->
        val task = bus.create(access)
        val policy = CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY)
        host.setCapabilityPolicy(NOTIFICATION_PLUGIN_ID, PairingGrantCapabilities.NOTIFICATIONS, policy)

        suspend fun read(id: String) {
            bus.submit(access, task, notificationQuery(id))
            coroutineContext.job.children.toList().joinAll()
            assertEquals(true, JsonFields.bool(JsonFields.obj(bus.receipt(access, task, id)), "resultAvailable"))
        }

        fun assertOnlyReceipt(id: String) {
            val receipt = JsonFields.obj(bus.receipt(access, task, id))
            assertEquals("completed", JsonFields.string(receipt, "state"))
            assertEquals(false, JsonFields.bool(receipt, "resultAvailable"))
            assertNull(JsonFields.field(receipt, "result"))
            assertFalse(Json.canonical(bus.history(access, task)).contains("仅由通知提供者返回的标记"))
        }

        val first = "notification-policy-revoked"
        read(first)
        host.setCapabilityPolicy(NOTIFICATION_PLUGIN_ID, PairingGrantCapabilities.NOTIFICATIONS, policy.copy(enabled = false))
        assertOnlyReceipt(first)

        host.setCapabilityPolicy(NOTIFICATION_PLUGIN_ID, PairingGrantCapabilities.NOTIFICATIONS, policy)
        val second = "notification-system-revoked"
        read(second)
        providerUnavailable = "NOTIFICATION_ACCESS_REQUIRED"
        assertOnlyReceipt(second)
        providerUnavailable = null
        assertOnlyReceipt(second)
        assertEquals(0, confirmations)
    }

    @Test
    fun 第三方只读能力在两档免确认模式下均能交付正文() = withPhoneHost(providerId = "org.example.review-notifications") { host, phone, _ ->
        val providerId = "org.example.review-notifications"
        val capability = host.entries(providerId).single().key
        phone.register(access) { true }.use {
            val bus = phone.bus
            val task = bus.create(access)
            listOf(CapabilityAuthorizationMode.READ_ONLY, CapabilityAuthorizationMode.AUTOMATIC).forEachIndexed { index, mode ->
                host.setCapabilityPolicy(providerId, capability, CapabilityPolicy(mode = mode))
                val request = dataRequest("third-party-read-tier-$index", providerId, capabilityId = capability)
                val receipt = submitAndRead(bus, task, request)
                assertEquals(mode.name, "completed", JsonFields.string(receipt, "state"))
                assertTrue(Json.canonical(receipt).contains("仅由通知提供者返回的标记"))
            }
            assertFalse(bus.eventsSince(access, task, -1).any { event ->
                Json.canonical(event).contains("approval/asked")
            })
            assertEquals(0, confirmations)
            assertEquals(2, systemQueries.size)
        }
    }

    @Test
    fun 撤销系统通知权限后第三方通知历史只返回最小回执() = withPhoneHost(providerId = "org.example.review-notifications") { host, phone, _ ->
        val providerId = "org.example.review-notifications"
        val capability = host.entries(providerId).single().key
        host.setCapabilityPolicy(providerId, capability, CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY))
        phone.register(access) { true }.use {
            val bus = phone.bus
            val task = bus.create(access)
            val request = dataRequest("third-party-notification-no-access", providerId, capabilityId = capability)
            assertEquals(true, JsonFields.bool(submitAndRead(bus, task, request), "resultAvailable"))
            providerUnavailable = "NOTIFICATION_ACCESS_REQUIRED"
            val minimal = JsonFields.obj(bus.receipt(access, task, request.requestId))
            assertEquals("completed", JsonFields.string(minimal, "state"))
            assertEquals(false, JsonFields.bool(minimal, "resultAvailable"))
            assertNull(JsonFields.field(minimal, "result"))
            assertFalse(Json.canonical(bus.history(access, task)).contains("仅由通知提供者返回的标记"))
        }
    }

    @Test
    fun 短信原读取撤权后任务状态仍可取回且不附带短信正文() = withPhoneHost(BundledPlugin.SMS, seedSmsJob = true) { host, phone, _ ->
        val statusKey = "$SMS_PLUGIN_ID.job-status@1.0.0"
        val automatic = CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC)
        host.setCapabilityPolicy(SMS_PLUGIN_ID, PairingGrantCapabilities.SMS, automatic)
        host.setCapabilityPolicy(SMS_PLUGIN_ID, statusKey, automatic)
        host.setBackgroundEnabled(SMS_PLUGIN_ID, true)

        phone.register(access) { true }.use {
            val bus = phone.bus
            val task = bus.create(access)
            val before = smsJobStatus("sms-job-before-revocation")
            assertEquals("succeeded", assertSmsJobStatus(submitAndRead(bus, task, before)))
            assertEquals(true, Json.canonical(bus.receipt(access, task, before.requestId)).contains(smsJobMarker))

            host.setCapabilityPolicy(SMS_PLUGIN_ID, "$SMS_PLUGIN_ID.cancel@1.0.0", CapabilityPolicy(enabled = false))
            val separateChange = submitAndRead(bus, task, smsJobStatus("sms-job-after-unrelated-switch"))
            assertEquals(true, Json.canonical(separateChange).contains(smsJobMarker))
            assertEquals(true, Json.canonical(bus.receipt(access, task, before.requestId)).contains(smsJobMarker))

            providerUnavailable = "READ_SMS_REQUIRED"
            val after = smsJobStatus("sms-job-after-revocation")
            assertEquals("succeeded", assertSmsJobStatus(submitAndRead(bus, task, after)))
            assertEquals("succeeded", assertSmsJobStatus(bus.receipt(access, task, before.requestId)))
            assertFalse(Json.canonical(bus.receipt(access, task, after.requestId)).contains(smsJobMarker))
            assertFalse(Json.canonical(bus.history(access, task)).contains(smsJobMarker))

            providerUnavailable = null
            assertFalse(Json.canonical(bus.receipt(access, task, before.requestId)).contains(smsJobMarker))
            host.setCapabilityPolicy(SMS_PLUGIN_ID, PairingGrantCapabilities.SMS, automatic.copy(enabled = false))
            val afterLocalRevoke = smsJobStatus("sms-job-after-local-revocation")
            val metadata = submitAndRead(bus, task, afterLocalRevoke)
            assertEquals("succeeded", assertSmsJobStatus(metadata))
            assertFalse(Json.canonical(metadata).contains(smsJobMarker))

            host.setCapabilityPolicy(SMS_PLUGIN_ID, PairingGrantCapabilities.SMS, automatic)
            val afterReadReenabled = submitAndRead(bus, task, smsJobStatus("sms-job-after-read-reenabled"))
            assertEquals("succeeded", assertSmsJobStatus(afterReadReenabled))
            assertFalse(Json.canonical(afterReadReenabled).contains(smsJobMarker))

            host.setCapabilityPolicy(SMS_PLUGIN_ID, statusKey, automatic.copy(enabled = false))
            assertEquals(false, JsonFields.bool(JsonFields.obj(bus.receipt(access, task, before.requestId)), "resultAvailable"))
            assertEquals(false, JsonFields.bool(JsonFields.obj(bus.receipt(access, task, after.requestId)), "resultAvailable"))
            assertEquals(false, JsonFields.bool(JsonFields.obj(bus.receipt(access, task, afterLocalRevoke.requestId)), "resultAvailable"))
            assertEquals(0, confirmations)
        }
    }

    @Test
    fun 第三方定时通知结果与完成读取所用的通知范围版本绑定() = withPhoneHost(
        providerId = "org.example.scheduled-notifications", allowNotificationSchedule = true,
    ) { host, _, grants ->
        val pluginId = "org.example.scheduled-notifications"
        val entry = host.entries(pluginId).single()
        host.setCapabilityPolicy(pluginId, entry.key, CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY))
        host.setBackgroundEnabled(pluginId, true)
        val previous = NotificationControlRegistry.policyPort()
        val bindingPort = NotificationControlRegistry.bindingPort()
        val policy = MutableStateFlow(NotificationPolicySnapshot.uninstalled().copy(
            installed = true, granted = true, packageIds = listOf("org.example.fixture.mail"), revision = 10u,
        ))
        NotificationControlRegistry.install(object : NotificationPolicyPort {
            override fun snapshot() = policy.value
            override fun observe() = policy
            override fun update(request: NotificationPolicyUpdate) = NotificationPolicyUpdateOutcome.Rejected("TEST_READ_ONLY")
        }, bindingPort)
        try {
            val subject = RemoteBackgroundSubject(access.principal, access.authorizationEpoch, requireNotNull(grants.state.value).revision)
            val background = RemoteBackgroundBinding(subject.principal, subject.accountEpoch, subject.localGrantRevision) { true }
            val args = requireNotNull(JsonFields.obj(Json.of(mapOf(
                "pluginId" to pluginId, "author" to entry.identity.authorKeyFingerprint, "version" to entry.identity.version,
                "accountId" to subject.principal.accountId, "capabilityId" to entry.id, "capabilityVersion" to entry.version,
                "schemaSha256" to Json.sha256(entry.schema), "query" to mapOf("limit" to 1), "expiresAt" to 2000L,
            ))))
            var saved: PluginJobScheduler.CompletedRead? = null
            PluginJobScheduler.executeStoredInvocation(host, args, "notification-job-scope", background, nowMillis = 1000L) { state, result ->
                if (state == "succeeded") saved = result
            }
            val read = requireNotNull(saved)
            assertEquals(10uL, read.scope.notificationRevision)
            assertEquals(true, Json.canonical(read.body).contains("仅由通知提供者返回的标记"))
            val call = KernelCallContext(entry.identity, access.principal.accountId, background.id,
                SessionConstraints(entry.primitives + entry.key, false, "proof-read"), ResourceBudget(5000, 16_777_216, 65_536, 1, 0))
            assertEquals(true, host.permitsStoredJobResult(call, entry, subject, read.scope))
            assertFalse(host.permitsStoredJobResult(call, entry, subject, null))
            policy.value = policy.value.copy(packageIds = emptyList(), revision = 11u)
            assertFalse(host.permitsStoredJobResult(call, entry, subject, read.scope))
        } finally {
            NotificationControlRegistry.install(previous, bindingPort)
        }
    }

    @Test
    fun 切换短信查询提供者后新旧任务回执均不再交付原来源正文() = withPhoneHost(BundledPlugin.SMS, seedSmsJob = true) { host, phone, _ ->
        val original = host.entries(SMS_PLUGIN_ID).single { it.key == PairingGrantCapabilities.SMS }
        val automatic = CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC)
        host.setCapabilityPolicy(SMS_PLUGIN_ID, original.key, automatic)
        host.setCapabilityPolicy(SMS_PLUGIN_ID, "$SMS_PLUGIN_ID.job-status@1.0.0", automatic)
        host.setBackgroundEnabled(SMS_PLUGIN_ID, true)
        phone.register(access) { true }.use {
            val bus = phone.bus
            val task = bus.create(access)
            val before = smsJobStatus("sms-job-original-provider")
            val originalReceipt = submitAndRead(bus, task, before)
            assertEquals("succeeded", assertSmsJobStatus(originalReceipt))
            assertEquals(true, Json.canonical(originalReceipt).contains(smsJobMarker))

            val pairingId = RemoteCapabilityBinding(access) { true }.id
            val alternative = original.identity.copy(pluginId = "org.example.alternative-sms")
            // 单独切换提供者，不推进安装授权版本或改变系统 READ_SMS 状态。
            host.selector.setOverride(original.key, pairingId, alternative)
            val nextReceipt = submitAndRead(bus, task, smsJobStatus("sms-job-changed-provider"))
            assertEquals("succeeded", assertSmsJobStatus(nextReceipt))
            assertFalse(Json.canonical(nextReceipt).contains(smsJobMarker))
            assertEquals("succeeded", assertSmsJobStatus(bus.receipt(access, task, before.requestId)))
            assertFalse(Json.canonical(bus.history(access, task)).contains(smsJobMarker))

            host.selector.setOverride(original.key, pairingId, original.identity)
            assertFalse(Json.canonical(bus.receipt(access, task, before.requestId)).contains(smsJobMarker))
        }
    }

    @Test
    fun samePrincipalAndEpochCanReadNotificationAfterReconnectUntilPermissionIsRevoked() = withPhoneHost { host, phone, _ ->
        host.setCapabilityPolicy(NOTIFICATION_PLUGIN_ID, PairingGrantCapabilities.NOTIFICATIONS,
            CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
        val bus = phone.bus
        val request = notificationQuery("notification-reconnected-01")
        val task = phone.register(access) { true }.use {
            bus.create(access).also { task ->
                assertEquals(true, JsonFields.bool(submitAndRead(bus, task, request), "resultAvailable"))
            }
        }
        val successor = access.copy(connectionId = "notification-successor", connectionGeneration = 2)
        val otherKey = successor.copy(principal = successor.principal.copy(controllerKeyFingerprint = "sha256:" + "c".repeat(64)))
        val otherEpoch = successor.copy(authorizationEpoch = access.authorizationEpoch + 1)
        for (other in listOf(otherKey, otherEpoch)) {
            phone.register(other) { true }.use {
                val failure = runCatching { bus.history(other, task) }.exceptionOrNull() as? ControlRequestException
                assertEquals("CONTROL_TASK_NOT_FOUND", failure?.code)
            }
        }

        phone.register(successor) { true }.use {
            val receipt = JsonFields.obj(bus.receipt(successor, task, request.requestId))
            assertEquals(true, JsonFields.bool(receipt, "resultAvailable"))
            val record = JsonFields.objects(JsonFields.obj(JsonFields.field(receipt, "result")), "records").single()
            assertEquals("仅由通知提供者返回的标记", JsonFields.string(record, "text"))

            providerUnavailable = "NOTIFICATION_ACCESS_REQUIRED"
            assertFalse(Json.canonical(bus.history(successor, task)).contains("仅由通知提供者返回的标记"))
            val minimalReceipt = JsonFields.obj(bus.receipt(successor, task, request.requestId))
            assertEquals("completed", JsonFields.string(minimalReceipt, "state"))
            assertEquals(false, JsonFields.bool(minimalReceipt, "resultAvailable"))
            assertNull(JsonFields.field(minimalReceipt, "result"))
        }
        assertEquals(1, systemQueries.size)
        assertEquals(0, confirmations)
    }

    @Test
    fun callLogReadOnlyAndAutomaticReadWithoutConfirmation() = withDataHost(BundledPlugin.CALL_LOG) { host, bus ->
        val task = bus.create(access)
        for ((index, mode) in listOf(CapabilityAuthorizationMode.READ_ONLY, CapabilityAuthorizationMode.AUTOMATIC).withIndex()) {
            host.setCapabilityPolicy(CALL_LOG_PLUGIN_ID, "$CALL_LOG_PLUGIN_ID.query@1.0.0", CapabilityPolicy(mode = mode))
            val request = dataRequest("call-log-mode-query-$index", CALL_LOG_PLUGIN_ID)
            assertEquals(true, JsonFields.bool(submitAndRead(bus, task, request), "resultAvailable"))
        }
        assertEquals(2, systemQueries.size)
        assertEquals(0, confirmations)
    }

    @Test
    fun 通知自动允许不能借用其他插件的后台许可() = verifyBackgroundDenial(BundledPlugin.NOTIFICATIONS)

    @Test
    fun 通话自动允许不能借用其他插件的后台许可() = verifyBackgroundDenial(BundledPlugin.CALL_LOG)

    @Test
    fun 派发落盘后锁屏且无独立后台许可时通话提供者不执行() =
        withPhoneHost(BundledPlugin.CALL_LOG, enableSmsBackground = true) { host, phone, _ ->
            host.setCapabilityPolicy(CALL_LOG_PLUGIN_ID, "$CALL_LOG_PLUGIN_ID.query@1.0.0",
                CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
            val request = dataRequest("call-log-locked-during-dispatch", CALL_LOG_PLUGIN_ID)
            val keyguard = testKeyguard()
            val receipt = try {
                readAfterDispatchTransition(phone, request) { keyguard.setKeyguardLocked(true) }
            } finally { keyguard.setKeyguardLocked(false) }
            assertBackgroundNotStarted(receipt)
            assertEquals(0, confirmations)
        }

    @Test
    fun 派发落盘后退到后台时临时批准不能替代后台许可() =
        withPhoneHost(BundledPlugin.CALL_LOG, enableSmsBackground = true) { host, phone, _ ->
            host.setCapabilityPolicy(CALL_LOG_PLUGIN_ID, "$CALL_LOG_PLUGIN_ID.query@1.0.0",
                CapabilityPolicy(mode = CapabilityAuthorizationMode.MANUAL))
            val request = dataRequest("call-log-background-during-dispatch", CALL_LOG_PLUGIN_ID)
            val lifecycle = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
            val foreground = lifecycle.currentState
            assertTrue(foreground.isAtLeast(Lifecycle.State.STARTED))
            val receipt = try {
                readAfterDispatchTransition(phone, request) {
                    assertEquals(1, confirmations)
                    // 模拟进程已收到退到后台事件，将切换固定在账本写入之后。
                    lifecycle.currentState = Lifecycle.State.CREATED
                }
            } finally { lifecycle.currentState = foreground }
            assertBackgroundNotStarted(receipt)
            assertEquals(1, confirmations)
        }

    @Test
    fun 派发落盘后锁屏且具备独立后台许可时仍可读取() = withPhoneHost(BundledPlugin.SMS) { host, phone, _ ->
        host.setCapabilityPolicy(SMS_PLUGIN_ID, PairingGrantCapabilities.SMS,
            CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
        host.setBackgroundEnabled(SMS_PLUGIN_ID, true)
        val request = dataRequest("sms-locked-during-dispatch", SMS_PLUGIN_ID)
        val keyguard = testKeyguard()
        val receipt = try {
            readAfterDispatchTransition(phone, request) { keyguard.setKeyguardLocked(true) }
        } finally { keyguard.setKeyguardLocked(false) }
        assertEquals("completed", JsonFields.string(receipt, "state"))
        assertEquals("succeeded", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
        assertEquals(true, JsonFields.bool(receipt, "resultAvailable"))
        assertEquals(1, systemQueries.size)
        assertEquals(0, confirmations)
    }

    @Test
    fun 插件已启动才锁屏时禁止提供者读取并保留未知回执() {
        val keyguard = testKeyguard()
        withPhoneHost(BundledPlugin.CALL_LOG, enableSmsBackground = true, beforePrimitive = { primitive ->
            if (primitive == "kernel.call-log.read") keyguard.setKeyguardLocked(true)
        }) { host, phone, _ ->
            host.setCapabilityPolicy(CALL_LOG_PLUGIN_ID, "$CALL_LOG_PLUGIN_ID.query@1.0.0",
                CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
            phone.register(access) { true }.use {
                val receipt = try {
                    submitAndRead(phone.bus, phone.bus.create(access), dataRequest("call-log-locked-after-start", CALL_LOG_PLUGIN_ID))
                } finally { keyguard.setKeyguardLocked(false) }
                assertTrue(systemQueries.isEmpty())
                assertEquals("outcome_unknown", JsonFields.string(receipt, "state"))
                assertEquals("unknown", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
                assertEquals("BACKGROUND_PERMISSION_REQUIRED", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "error")), "code"))
            }
        }
    }

    @Test
    fun 已执行的插件即使抛出未开始异常也保留未知回执() = withDataHost(BundledPlugin.CALL_LOG) { host, bus ->
        host.setCapabilityPolicy(CALL_LOG_PLUGIN_ID, "$CALL_LOG_PLUGIN_ID.query@1.0.0",
            CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
        val runtimeType = PluginKernel.RUNTIME_PROTECTED_WASM
        val runtime = host.runtimes.getValue(runtimeType)
        host.runtimes[runtimeType] = object : PluginRuntime {
            override fun invoke(identity: PluginIdentity, budget: ResourceBudget, input: ByteArray): ByteArray {
                runtime.invoke(identity, budget, input)
                throw PluginBackgroundPermissionDeniedBeforeStart()
            }
        }
        val request = dataRequest("call-log-forged-not-started", CALL_LOG_PLUGIN_ID)
        val receipt = submitAndRead(bus, bus.create(access), request)
        assertEquals(1, systemQueries.size)
        assertEquals("outcome_unknown", JsonFields.string(receipt, "state"))
        assertEquals("unknown", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
    }

    private fun testKeyguard() = shadowOf(ApplicationProvider.getApplicationContext<Application>().getSystemService(KeyguardManager::class.java))

    private fun assertBackgroundNotStarted(receipt: JsonValue.JObject) {
        assertTrue(systemQueries.isEmpty())
        assertEquals("denied", JsonFields.string(receipt, "state"))
        assertEquals("not_started", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
        assertEquals("BACKGROUND_PERMISSION_REQUIRED", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "error")), "code"))
        assertEquals(false, JsonFields.bool(receipt, "resultAvailable"))
    }

    private suspend fun CoroutineScope.readAfterDispatchTransition(phone: RemotePhoneControlComposition,
        request: ParsedControlRequest, onDispatched: () -> Unit): JsonValue.JObject {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val blob = AesGcmEncryptedBlobStore(
            FileEncryptedOutboxPersistence(File(app.noBackupFilesDir, "${request.requestId}-dispatch-test.enc")),
            TestDocumentKeys.getOrCreate(),
        )
        val ledger = ControlMetadataStore(blob)
        val rowKey = "${access.principal.storageKey}:${request.requestId}"
        val dispatched = CompletableDeferred<Unit>()
        val resumeExecution = CountDownLatch(1)
        val executor = object : PhoneControlExecutor by phone {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation) =
                phone.execute(context.copy(beforeDispatch = {
                    context.beforeDispatch()
                    dispatched.complete(Unit)
                    check(resumeExecution.await(10, TimeUnit.SECONDS))
                }), operation)
        }
        val bus = PhoneControlBus(this, ledger, executor, phone.bus.strings)
        return phone.register(access) { true }.use {
            val task = bus.create(access)
            bus.submit(access, task, request)
            try {
                dispatched.await()
                val running = ledger.read { it.getValue(rowKey) }
                assertTrue(running.executionFence)
                assertEquals(ControlRequestState.RUNNING, running.state)
                onDispatched()
            } finally { resumeExecution.countDown() }
            coroutineContext.job.children.toList().joinAll()
            val receipt = requireNotNull(JsonFields.obj(bus.receipt(access, task, request.requestId)))
            val committed = ledger.read { it.getValue(rowKey) }
            assertTrue(committed.executionFence)
            assertTrue(committed.state.terminal)
            assertEquals(committed, ControlMetadataStore(blob).read { it.getValue(rowKey) })
            assertEquals(receipt, bus.submit(access, task, request))
            receipt
        }
    }

    private fun verifyBackgroundDenial(plugin: BundledPlugin) = withPhoneHost(plugin, enableSmsBackground = true) { host, phone, grants ->
        val entry = host.entries(plugin.pluginId).single { it.id == "${plugin.pluginId}.query" }
        host.setCapabilityPolicy(plugin.pluginId, entry.key, CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
        assertTrue(host.isBackgroundEnabled(SMS_PLUGIN_ID))
        assertTrue(grants.state.value?.asKernelGrant()?.backgroundSync == true)
        assertFalse(host.isBackgroundEnabled(plugin.pluginId))
        phone.register(access) { true }.use {
            val task = phone.bus.create(access)
            val app = ApplicationProvider.getApplicationContext<Application>()
            val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
            keyguard.setKeyguardLocked(true)
            try {
                val denied = submitAndRead(phone.bus, task, dataRequest("read-with-foreign-background-grant", plugin.pluginId))
                assertEquals("denied", JsonFields.string(denied, "state"))
                assertEquals("not_started", JsonFields.string(JsonFields.obj(JsonFields.field(denied, "execution")), "status"))
                assertEquals("BACKGROUND_PERMISSION_REQUIRED", JsonFields.string(JsonFields.obj(JsonFields.field(denied, "error")), "code"))
                assertTrue(systemQueries.isEmpty())
                assertEquals(0, confirmations)
            } finally { keyguard.setKeyguardLocked(false) }
            val allowed = submitAndRead(phone.bus, task, dataRequest("read-on-return-to-foreground", plugin.pluginId))
            assertEquals("completed", JsonFields.string(allowed, "state"))
            assertEquals(1, systemQueries.size)
            assertEquals(0, confirmations)
        }
    }

    @Test
    fun 前台通知的完成回执在锁屏后仍可复查但不交付正文() = withPhoneHost(enableSmsBackground = true) { host, phone, _ ->
        val entry = host.entries(NOTIFICATION_PLUGIN_ID).single { it.id == "$NOTIFICATION_PLUGIN_ID.query" }
        host.setCapabilityPolicy(NOTIFICATION_PLUGIN_ID, entry.key, CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
        val app = ApplicationProvider.getApplicationContext<Application>()
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        phone.register(access) { true }.use {
            val task = phone.bus.create(access)
            val request = notificationQuery("locked-after-completed-read")
            val beforeLock = submitAndRead(phone.bus, task, request)
            assertEquals(true, JsonFields.bool(beforeLock, "resultAvailable"))
            keyguard.setKeyguardLocked(true)
            try {
                val receipt = JsonFields.obj(phone.bus.receipt(access, task, request.requestId))
                assertEquals("completed", JsonFields.string(receipt, "state"))
                assertEquals("succeeded", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
                assertEquals(false, JsonFields.bool(receipt, "resultAvailable"))
                assertEquals(1, systemQueries.size)
                assertEquals(0, confirmations)
            } finally { keyguard.setKeyguardLocked(false) }
        }
    }

    @Test
    fun 插件并发名额已满时另一项读取的账本保持未派发() {
        val providerEntered = CompletableDeferred<Unit>()
        val releaseProvider = CompletableDeferred<Unit>()
        withPhoneHost(beforeProviderRead = {
            providerEntered.complete(Unit)
            releaseProvider.await()
        }) { host, phone, _ ->
            val entry = host.entries(NOTIFICATION_PLUGIN_ID).single()
            host.setCapabilityPolicy(NOTIFICATION_PLUGIN_ID, entry.key, CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
            phone.register(access) { true }.use {
                val first = phone.bus.create(access)
                val second = phone.bus.create(access)
                val running = notificationQuery("notification-slot-holder")
                val busy = notificationQuery("notification-slot-busy")
                phone.bus.submit(access, first, running)
                try {
                    withTimeout(3_000) { providerEntered.await() }
                    val entered = JsonFields.obj(phone.bus.receipt(access, first, running.requestId))
                    assertEquals("running", JsonFields.string(entered, "state"))
                    phone.bus.submit(access, second, busy)
                    val receipt = withTimeout(3_000) {
                        phone.bus.changes.map { JsonFields.obj(phone.bus.receipt(access, second, busy.requestId)) }
                            .first { JsonFields.string(it, "state") in setOf("denied", "outcome_unknown", "completed") }
                    }
                    assertEquals("PLUGIN_BUDGET_EXCEEDED", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "error")), "code"))
                    assertEquals("not_started", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
                    assertEquals("denied", JsonFields.string(receipt, "state"))
                } finally { releaseProvider.complete(Unit) }
                coroutineContext.job.children.toList().joinAll()
                assertEquals("completed", JsonFields.string(JsonFields.obj(phone.bus.receipt(access, first, running.requestId)), "state"))
                assertEquals(1, systemQueries.size)
            }
        }
    }

    @Test
    fun automaticSmsReadKeepsScopeBackgroundAndWriteConfirmation() = withDataHost(BundledPlugin.SMS) { host, bus ->
        host.setBackgroundEnabled(SMS_PLUGIN_ID, false)
        assertFalse(host.isBackgroundEnabled(SMS_PLUGIN_ID))
        val policy = CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC,
            allowedSources = setOf("+15550001"), includeContent = false)
        host.setCapabilityPolicy(SMS_PLUGIN_ID, PairingGrantCapabilities.SMS, policy)
        val task = bus.create(access)
        val read = submitAndRead(bus, task, dataRequest("sms-automatic-query-01", SMS_PLUGIN_ID))
        assertEquals(true, JsonFields.bool(read, "resultAvailable"))
        val parameters = JsonFields.obj(systemQueries.single().second)
        assertEquals(listOf("+15550001"), JsonFields.strings(parameters, "senders"))
        assertEquals(false, JsonFields.bool(parameters, "includeContent"))

        val blocked = submitAndRead(bus, task, dataRequest("sms-outside-scope-01", SMS_PLUGIN_ID,
            params = """{"senders":["+15550002"]}"""))
        assertEquals(false, JsonFields.bool(blocked, "resultAvailable"))

        val app = ApplicationProvider.getApplicationContext<Application>()
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(true)
        try {
            val locked = submitAndRead(bus, task, dataRequest("sms-background-denied-01", SMS_PLUGIN_ID))
            assertEquals("BACKGROUND_PERMISSION_REQUIRED", JsonFields.string(JsonFields.obj(JsonFields.field(locked, "error")), "code"))
        } finally { keyguard.setKeyguardLocked(false) }
        assertEquals(1, systemQueries.size)
        assertEquals(0, confirmations)

        host.setCapabilityPolicy(SMS_PLUGIN_ID, "$SMS_PLUGIN_ID.cancel@1.0.0", policy)
        rejectConfirmation = true
        val write = submitAndRead(bus, task, dataRequest("sms-write-cancel-01", SMS_PLUGIN_ID, "cancel",
            """{"operation":"cancel","jobId":"fixture-job"}"""))
        assertEquals("LOCAL_USER_REJECTED", JsonFields.string(JsonFields.obj(JsonFields.field(write, "error")), "code"))
        assertEquals("not_started", JsonFields.string(JsonFields.obj(JsonFields.field(write, "execution")), "status"))
        assertEquals(1, confirmations)
    }

    private fun withDataHost(plugin: BundledPlugin = BundledPlugin.NOTIFICATIONS,
        verify: suspend CoroutineScope.(ProductionPluginHost, PhoneControlBus) -> Unit) = withPhoneHost(plugin) { host, phone, _ ->
        phone.register(access) { true }.use { verify(host, phone.bus) }
    }

    private fun withPhoneHost(plugin: BundledPlugin = BundledPlugin.NOTIFICATIONS, providerId: String = plugin.pluginId,
        seedSmsJob: Boolean = false,
        allowNotificationSchedule: Boolean = false,
        enableSmsBackground: Boolean = false,
        beforePrimitive: (String) -> Unit = {},
        beforeProviderRead: suspend () -> Unit = {},
        verify: suspend CoroutineScope.(ProductionPluginHost, RemotePhoneControlComposition, PairingGrantStateHolder) -> Unit) = runBlocking {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<Application>()
        // 初始化进程生命周期并启动前台界面，为各插件建立相同的前台读取条件。
        requireNotNull(app.contentResolver.acquireContentProviderClient("${app.packageName}.androidx-startup")).close()
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use {
            val provider = object : KernelPrimitiveProvider {
                override val primitiveId = when (plugin) {
                    BundledPlugin.NOTIFICATIONS -> "kernel.notifications.read"
                    BundledPlugin.CALL_LOG -> "kernel.call-log.read"
                    BundledPlugin.SMS -> "kernel.sms.read"
                    else -> error("测试仅覆盖数据插件")
                }
                override fun availability(): String? = providerUnavailable
                override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray {
                    providerFailure?.let { throw com.openandroidintelligence.kernel.CapabilityDenied(it) }
                    beforeProviderRead()
                    systemQueries.add(context.accountId to Json.parse(input.decodeToString()))
                    return """{"records":[{"id":"notification-42","text":"仅由通知提供者返回的标记"}]}""".encodeToByteArray()
                }
            }
            val previousProvider = KernelPrimitiveRegistry.provider(provider.primitiveId)
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            KernelPrimitiveRegistry.register(provider)
            try {
                val audit = AndroidAuditStore()
                val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
                val trust = DeveloperTrustMode()
                val host = thirdPartyOnlyHost(app, grants, trust, NativePluginLoader(trust), "notification-bus-test")
                host.installStore.install(if (providerId == plugin.pluginId) TestAlpPackages.compiledBundledPackage(plugin)
                    else TestAlpPackages.compiledNotificationsPackage(providerId, background = allowNotificationSchedule))
                if (enableSmsBackground) host.installStore.install(TestAlpPackages.compiledBundledPackage(BundledPlugin.SMS))
                val jobDocs = if (seedSmsJob) EncryptedDocuments(app, "remote-job-status-test", TestDocumentKeys) else null
                host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities),
                    host.runtimes, audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
                    mediate = { call, primitive, input ->
                        beforePrimitive(primitive)
                        if (primitive == "kernel.scheduler.read" && jobDocs != null) {
                            val args = requireNotNull(JsonFields.obj(Json.parse(input.decodeToString())))
                            if (jobDocs.read(smsJobId) == null) seedCompletedSmsJob(host, call, jobDocs)
                            Json.canonical(Json.of(PluginJobScheduler.readStoredJob(host, jobDocs, call, args))).encodeToByteArray()
                        } else host.mediate(call, primitive, input)
                    }, authorizeInvocation = host::authorizeKernelInvocation))
                host.enable(providerId, true)
                host.grant(providerId, true)
                if (enableSmsBackground) {
                    host.enable(SMS_PLUGIN_ID, true)
                    host.grant(SMS_PLUGIN_ID, true)
                    host.setBackgroundEnabled(SMS_PLUGIN_ID, true)
                }

                withTimeout(15_000) {
                    RemotePhoneControlComposition(app, this, host, grants, metadataKeyProvider = TestDocumentKeys,
                        confirmLocally = { _, _, _ ->
                            confirmations++
                            !rejectConfirmation && confirmations != 2
                        }).use { phone ->
                        verify(host, phone, grants)
                    }
                }
            } finally {
                KernelPrimitiveRegistry.unregister(provider)
                previousProvider?.let(KernelPrimitiveRegistry::register)
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
        }
    }

    private fun notificationQuery(id: String) = dataRequest(id, NOTIFICATION_PLUGIN_ID)

    private fun dataRequest(id: String, pluginId: String, operation: String = "query", params: String = """{"limit":1}""",
        capabilityId: String = "$pluginId.$operation@1.0.0") =
        ControlRequestParser.parse("""{
            "request_id":"$id","op":"plugin.invoke","args":{
                "pluginId":"$pluginId","capabilityId":"$capabilityId",
                "method":"$operation","params":$params}
        }""")

    private val smsJobId = "job_review_approval_0001"
    private val smsJobMarker = "仅存在于加密任务中的短信正文"

    private fun smsJobStatus(id: String) = dataRequest(id, SMS_PLUGIN_ID, "job-status",
        """{"operation":"job-status","jobId":"$smsJobId"}""")

    private fun assertSmsJobStatus(receipt: JsonValue): String? {
        val record = JsonFields.obj(receipt)
        assertEquals("completed", JsonFields.string(record, "state"))
        assertEquals(true, JsonFields.bool(record, "resultAvailable"))
        val result = JsonFields.obj(JsonFields.field(record, "result"))
        assertEquals(smsJobId, JsonFields.string(result, "jobId"))
        return JsonFields.string(result, "state")
    }

    private fun seedCompletedSmsJob(host: ProductionPluginHost, call: KernelCallContext, docs: EncryptedDocuments) {
        val query = host.entries(SMS_PLUGIN_ID).single { "kernel.sms.read" in it.primitives }
        val subject = host.remoteBackgroundSubject(call)
        val doc = Json.of(mapOf("jobId" to smsJobId, "state" to "succeeded", "pluginId" to query.identity.pluginId,
            "author" to query.identity.authorKeyFingerprint, "version" to query.identity.version,
            "accountId" to subject.principal.accountId, "grantRevision" to subject.localGrantRevision, "remoteSubject" to subject.encode(),
            "capabilityId" to query.id, "capabilityVersion" to query.version, "schemaSha256" to Json.sha256(query.schema),
            "expiresAt" to System.currentTimeMillis() + 60_000L, "result" to mapOf("records" to listOf(mapOf("text" to smsJobMarker))),
            "resultScope" to requireNotNull(host.storedJobReadScope(query)).encode()))
        docs.write(smsJobId, Json.canonical(doc).encodeToByteArray())
    }

    private suspend fun CoroutineScope.submitAndRead(bus: PhoneControlBus, task: String, request: ParsedControlRequest): JsonValue.JObject {
        bus.submit(access, task, request)
        coroutineContext.job.children.toList().joinAll()
        return requireNotNull(JsonFields.obj(bus.receipt(access, task, request.requestId)))
    }

    private suspend fun CoroutineScope.verifyReceipts(bus: PhoneControlBus) {
        val task = bus.create(access)
        suspend fun receiptAfterWorkersFinish(id: String): JsonValue.JObject {
            coroutineContext.job.children.toList().joinAll()
            return requireNotNull(JsonFields.obj(bus.receipt(access, task, id)))
        }

        val approved = notificationQuery("notification-approved-01")
        bus.submit(access, task, approved)
        val completed = receiptAfterWorkersFinish(approved.requestId)
        assertEquals(Json.canonical(completed), "completed", JsonFields.string(completed, "state"))
        assertEquals("succeeded", JsonFields.string(JsonFields.obj(JsonFields.field(completed, "execution")), "status"))
        assertEquals(true, JsonFields.bool(completed, "resultAvailable"))
        val result = JsonFields.obj(JsonFields.field(completed, "result"))
        val record = JsonFields.objects(result, "records").single()
        assertEquals("仅由通知提供者返回的标记", JsonFields.string(record, "text"))
        assertEquals(1, confirmations)
        assertEquals(listOf(access.principal.accountId to Json.parse("""{"limit":1}""")), systemQueries)

        assertEquals(completed, bus.submit(access, task, approved))
        assertEquals(completed, receiptAfterWorkersFinish(approved.requestId))
        assertEquals(1, confirmations)
        assertEquals(1, systemQueries.size)

        val rejected = notificationQuery("notification-rejected-02")
        bus.submit(access, task, rejected)
        val denied = receiptAfterWorkersFinish(rejected.requestId)
        assertEquals(Json.canonical(denied), "denied", JsonFields.string(denied, "state"))
        assertEquals("not_started", JsonFields.string(JsonFields.obj(JsonFields.field(denied, "execution")), "status"))
        assertEquals("LOCAL_USER_REJECTED", JsonFields.string(JsonFields.obj(JsonFields.field(denied, "error")), "code"))
        assertEquals(false, JsonFields.bool(denied, "resultAvailable"))
        assertNull(JsonFields.field(denied, "result"))
        assertEquals(2, confirmations)
        assertEquals(1, systemQueries.size)

        // 系统权限在授权后变化时，让桌面收到可诊断的固定错误，且不泄露未知异常的正文。
        for ((reason, code) in listOf("NOTIFICATION_LISTENER_UNAVAILABLE" to "NOTIFICATION_LISTENER_UNAVAILABLE",
            "私有通知标记" to "CAPABILITY_DENIED")) {
            providerFailure = reason
            val operation = notificationQuery("notification-failure-${confirmations}")
            bus.submit(access, task, operation)
            val failed = receiptAfterWorkersFinish(operation.requestId)
            assertEquals(code, JsonFields.string(JsonFields.obj(JsonFields.field(failed, "error")), "code"))
            assertFalse(Json.canonical(failed).contains("私有通知标记"))
        }
    }
}
