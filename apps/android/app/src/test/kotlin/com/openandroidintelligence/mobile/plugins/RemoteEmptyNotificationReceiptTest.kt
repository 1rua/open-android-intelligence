package com.openandroidintelligence.mobile.plugins

import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.control.remote.ControlAccessBinding
import com.openandroidintelligence.control.remote.ControlOrigin
import com.openandroidintelligence.control.remote.RemoteControlPrincipal
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.KernelPrimitiveProvider
import com.openandroidintelligence.kernel.KernelPrimitiveRegistry
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PluginKernel
import com.openandroidintelligence.kernel.PluginRuntime
import com.openandroidintelligence.kernel.ResourceBudget
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.TestDocumentKeys
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome
import com.openandroidintelligence.plugin.pkg.PluginIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class RemoteEmptyNotificationReceiptTest {
    private val access = ControlAccessBinding(
        RemoteControlPrincipal(ControlOrigin.fromCanonical("https://notifications.example"), "notification-account",
            "controller", "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)),
        authorizationEpoch = 1, connectionId = "empty-notification-receipt", connectionGeneration = 1,
    )
    private val primitiveId = "kernel.notifications.read"
    private val emptyRecords = Json.of(mapOf("records" to emptyList<Any>()))

    private inner class RemoteSession(val phone: RemotePhoneControlComposition, val task: String, val host: ProductionPluginHost) {
        suspend fun submit(scope: CoroutineScope, id: String, packageId: String? = null, overrideOutput: String? = null): JsonValue.JObject {
            if (overrideOutput == null) return invokeQuery(scope, id, packageId)
            val runtimeType = PluginKernel.RUNTIME_PROTECTED_WASM
            val original = host.runtimes.getValue(runtimeType)
            host.runtimes[runtimeType] = overrideRuntimeOutput(original, overrideOutput)
            return try { invokeQuery(scope, id, packageId) } finally { host.runtimes[runtimeType] = original }
        }

        private suspend fun invokeQuery(scope: CoroutineScope, id: String, packageId: String?): JsonValue.JObject {
            val packages = packageId?.let { mapOf("packageIds" to listOf(it)) }.orEmpty()
            val operation = Json.canonical(Json.of(mapOf(
                "request_id" to id, "op" to "plugin.invoke", "args" to mapOf(
                    "pluginId" to NOTIFICATION_PLUGIN_ID, "capabilityId" to "$NOTIFICATION_PLUGIN_ID.query@1.0.0",
                    "method" to "query", "params" to packages,
                ),
            )))
            phone.router.route(access, "session/prompt", Json.of(mapOf("args" to mapOf(
                "sessionId" to task, "requestId" to "transport-$id", "mode" to "queue",
                "content" to listOf(mapOf("type" to "text", "text" to operation)),
            ))))
            scope.coroutineContext.job.children.toList().joinAll()
            return receipt(id)
        }

        fun receipt(id: String) = requireNotNull(JsonFields.obj(phone.bus.receipt(access, task, id)))

        suspend fun historyReceipt(id: String): JsonValue.JObject {
            val history = JsonFields.obj(phone.router.route(access, "session/history", Json.of(mapOf("args" to mapOf("sessionId" to task)))))
            val message = JsonFields.objects(history, "records").mapNotNull { eventData(it, id) }.single()
            val text = requireNotNull(JsonFields.string(JsonFields.objects(JsonFields.obj(JsonFields.field(message, "message")), "content").single(), "text"))
            return requireNotNull(JsonFields.obj(Json.parse(text)))
        }

        private fun eventData(record: JsonValue.JObject, id: String): JsonValue.JObject? {
            val event = JsonFields.obj(JsonFields.field(record, "event"))
            if (JsonFields.string(event, "type") != "assistant/message") return null
            return JsonFields.obj(JsonFields.field(event, "data"))?.takeIf { JsonFields.string(it, "request_id") == id }
        }
    }

    @Test
    fun 白名单为空和请求无交集均可在监听器未连接时交付空列表() = withPhone { app, remote, provider ->
        setReadPolicy(emptyList())
        val emptyWhitelist = remote.submit(this, "no-allowed-packages")
        assertEmptyReceipt(emptyWhitelist)

        setReadPolicy(listOf("com.example.mail"))
        val disjoint = remote.submit(this, "disjoint-packages", "com.example.chat")
        assertEmptyReceipt(disjoint)
        assertEquals("NOTIFICATION_LISTENER_UNAVAILABLE", provider.availability())
        assertEmptyReceipt(remote.historyReceipt("disjoint-packages"))

        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(true)
        try {
            assertHidden(remote.receipt("disjoint-packages"))
        } finally { keyguard.setKeyguardLocked(false) }
    }

    @Test
    fun 空交集仍先检查系统许可与本机读取授权() = withPhone { app, remote, _ ->
        setReadPolicy(emptyList(), granted = false)
        setSystemPermission(app, false)
        assertFailure("NOTIFICATION_ACCESS_REQUIRED", remote.submit(this, "system-permission-denied", "com.example.chat"))

        setSystemPermission(app, true)
        assertFailure("LOCAL_GRANT_REQUIRED", remote.submit(this, "local-grant-denied", "com.example.chat"))
    }

    @Test
    fun 有读取范围时即使没有记录也需要连接监听器() = withPhone { _, remote, _ ->
        setReadPolicy(listOf("com.example.mail"))
        assertFailure("NOTIFICATION_LISTENER_UNAVAILABLE", remote.submit(this, "matching-package", "com.example.mail"))
        assertFailure("NOTIFICATION_LISTENER_UNAVAILABLE", remote.submit(this, "entire-whitelist"))
    }

    @Test
    fun 历史空回执仍受权限白名单版本和提供者约束() = withPhone { app, remote, provider ->
        setReadPolicy(listOf("com.example.mail"))
        assertEmptyReceipt(remote.submit(this, "before-whitelist-change", "com.example.chat"))
        setReadPolicy(listOf("com.example.chat"))
        assertHidden(remote.receipt("before-whitelist-change"))

        assertEmptyReceipt(remote.submit(this, "before-system-revocation", "com.example.mail"))
        setSystemPermission(app, false)
        assertHidden(remote.receipt("before-system-revocation"))

        setSystemPermission(app, true)
        assertEmptyReceipt(remote.submit(this, "before-provider-removal", "com.example.mail"))
        KernelPrimitiveRegistry.unregister(provider)
        try {
            assertHidden(remote.receipt("before-provider-removal"))
        } finally { KernelPrimitiveRegistry.register(provider) }
    }

    @Test
    fun 同名第三方插件不能沿用内建空回执例外() = withPhone(builtIn = false) { _, remote, _ ->
        setReadPolicy(listOf("com.example.mail"))
        assertFailure("NOTIFICATION_LISTENER_UNAVAILABLE", remote.submit(this, "third-party-notification", "com.example.chat"))
    }

    @Test
    fun 带正文或额外字段的输出不享受空回执例外() = withPhone { _, remote, _ ->
        setReadPolicy(emptyList())
        for ((index, output) in listOf(
            """{"records":[{"text":"测试正文"}]}""",
            """{"records":[],"other":"测试正文"}""",
        ).withIndex()) {
            assertFailure("NOTIFICATION_LISTENER_UNAVAILABLE", remote.submit(this, "nonempty-output-$index", overrideOutput = output))
        }
    }

    private fun overrideRuntimeOutput(original: PluginRuntime, output: String) = object : PluginRuntime {
        override fun invoke(identity: PluginIdentity, budget: ResourceBudget, input: ByteArray): ByteArray {
            original.invoke(identity, budget, input)
            return output.encodeToByteArray()
        }
    }

    private fun withPhone(
        builtIn: Boolean = true,
        verify: suspend CoroutineScope.(Application, RemoteSession, KernelPrimitiveProvider) -> Unit,
    ) = runBlocking {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<Application>()
        requireNotNull(app.contentResolver.acquireContentProviderClient("${app.packageName}.androidx-startup")).close()
        val provider = notificationProvider(app)
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        setSystemPermission(app, true)
        assertTrue(NotificationControlRegistry.bindingPort().isListenerBound())
        assertFalse(NotificationControlRegistry.bindingPort().isListenerConnected())
        try {
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use {
                val (host, grants) = createHost(app, builtIn)
                withTimeout(15_000) {
                    RemotePhoneControlComposition(app, this, host, grants, metadataKeyProvider = TestDocumentKeys).use { phone ->
                        phone.register(access) { true }.use {
                            verify(app, RemoteSession(phone, phone.bus.create(access), host), provider)
                        }
                    }
                }
            }
        } finally {
            setSystemPermission(app, false)
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    private fun notificationProvider(app: Application): KernelPrimitiveProvider {
        // 同一 Robolectric 进程复用已注册的 Android 原语。
        KernelPrimitiveRegistry.provider(primitiveId)?.let { return it }
        requireNotNull(app.contentResolver.acquireContentProviderClient("${app.packageName}.kernel-primitives")).close()
        return requireNotNull(KernelPrimitiveRegistry.provider(primitiveId))
    }

    private fun createHost(app: Application, builtIn: Boolean): Pair<ProductionPluginHost, PairingGrantStateHolder> {
        val audit = AndroidAuditStore()
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        val trust = DeveloperTrustMode()
        val loader = NativePluginLoader(trust)
        val bundle = TestAlpPackages.compiledBundledPackage(BundledPlugin.NOTIFICATIONS)
        val host = if (builtIn) ProductionPluginHost(app, grants, trust, loader, "empty-notification-bus",
            BuiltInPackageReader { if (it == BundledPlugin.NOTIFICATIONS) bundle else throw BundledPluginUnavailable(it) })
        else thirdPartyOnlyHost(app, grants, trust, loader, "empty-notification-bus").apply { installStore.install(bundle) }
        host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities),
            host.runtimes, audit, trust, loader, host.selector, grants::currentKernelGrant,
            mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation))
        if (!builtIn) host.enable(NOTIFICATION_PLUGIN_ID, true)
        val entry = host.entries(NOTIFICATION_PLUGIN_ID).single()
        host.setCapabilityPolicy(NOTIFICATION_PLUGIN_ID, entry.key, CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY))
        return host to grants
    }

    private fun setSystemPermission(app: Application, granted: Boolean) {
        val listener = ComponentName(app.packageName,
            "com.openandroidintelligence.notifications.OpenAndroidIntelligenceNotificationListenerService")
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", listener.flattenToString().takeIf { granted })
    }

    private fun setReadPolicy(packages: List<String>, granted: Boolean = true) {
        val policy = NotificationControlRegistry.policyPort()
        val result = policy.update(NotificationPolicyUpdate(policy.snapshot().revision, granted = granted, packageIds = packages))
        assertTrue(result is NotificationPolicyUpdateOutcome.Accepted)
    }

    private fun assertEmptyReceipt(receipt: JsonValue.JObject) {
        assertEquals(Json.canonical(receipt), "completed", JsonFields.string(receipt, "state"))
        assertEquals("succeeded", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
        assertEquals(true, JsonFields.bool(receipt, "resultAvailable"))
        assertEquals(emptyRecords, JsonFields.field(receipt, "result"))
    }

    private fun assertHidden(receipt: JsonValue.JObject) {
        assertEquals("completed", JsonFields.string(receipt, "state"))
        assertEquals(false, JsonFields.bool(receipt, "resultAvailable"))
        assertNull(JsonFields.field(receipt, "result"))
    }

    private fun assertFailure(code: String, receipt: JsonValue.JObject) {
        assertEquals(false, JsonFields.bool(receipt, "resultAvailable"))
        assertEquals(code, JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "error")), "code"))
        assertNull(JsonFields.field(receipt, "result"))
    }
}
