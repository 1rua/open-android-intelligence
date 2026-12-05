package com.openandroidintelligence.mobile.plugins

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.KernelCallContext
import com.openandroidintelligence.kernel.KernelPrimitiveProvider
import com.openandroidintelligence.kernel.KernelPrimitiveRegistry
import com.openandroidintelligence.kernel.LocalGrantContext
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PairingGrantBinding
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PluginKernel
import com.openandroidintelligence.kernel.identityGrantKey
import com.openandroidintelligence.mobile.BuildConfig
import org.junit.Assume.assumeTrue

internal enum class ClientCapabilityFixture(val pluginId: String, val primitive: String, val packageBytes: () -> ByteArray) {
    RECORDS(BackgroundCapabilityTestPackage.ID, BackgroundCapabilityTestPackage.READ, { BackgroundCapabilityTestPackage.query() }),
    NOTIFICATIONS(NOTIFICATION_PLUGIN_ID, "kernel.notifications.read", { TestAlpPackages.compiledNotificationsPackage() }),
    SMS(SMS_PLUGIN_ID, "kernel.sms.read", { TestAlpPackages.compiledSmsPackage() }),
}

internal fun withClientCapabilityHost(
    binding: PairingGrantBinding,
    fixture: ClientCapabilityFixture,
    extraKernelPrimitives: Set<String>,
    beforePrimitive: (PluginKernel, KernelCallContext, String, ByteArray) -> Unit,
    action: (ProductionPluginHost, PairingGrantStateHolder, () -> Int, (String?) -> Unit) -> Unit,
) {
    assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
    val context = ApplicationProvider.getApplicationContext<Application>()
    val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
    val previous = KernelPrimitiveRegistry.provider(fixture.primitive)
    var calls = 0
    var unavailable: String? = null
    val provider = object : KernelPrimitiveProvider {
        override val primitiveId = fixture.primitive
        override fun availability(): String? = unavailable
        override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray {
            if (unavailable != null) throw CapabilityDenied(primitiveId)
            calls++
            return """{"records":["local-authority"]}""".encodeToByteArray()
        }
    }
    KernelPrimitiveRegistry.register(provider)
    try {
        val audit = AndroidAuditStore()
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit).apply { bind(binding) }
        val trust = DeveloperTrustMode()
        val host = thirdPartyOnlyHost(context, grants, trust, NativePluginLoader(trust), binding.installationId)
        host.installStore.install(fixture.packageBytes())
        lateinit var kernel: PluginKernel
        kernel = PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities),
            host.runtimes, audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
            mediate = { call, primitive, input ->
                beforePrimitive(kernel, call, primitive, input)
                host.mediate(call, primitive, input)
            }, authorizeInvocation = host::authorizeKernelInvocation)
        host.attach(kernel)
        host.enable(fixture.pluginId, true)
        declareExtraPrimitives(kernel, grants, fixture.pluginId, extraKernelPrimitives)
        action(host, grants, { calls }, { unavailable = it })
    } finally {
        KernelPrimitiveRegistry.unregister(provider)
        if (previous != null) KernelPrimitiveRegistry.register(previous)
        Thread.setDefaultUncaughtExceptionHandler(oldHandler)
    }
}

private fun declareExtraPrimitives(kernel: PluginKernel, grants: PairingGrantStateHolder, pluginId: String, primitives: Set<String>) {
    if (primitives.isEmpty()) return
    // 让查询会话成为唯一限制，预先提供其他原语的内核声明及作者授权。
    val registration = requireNotNull(kernel.registrationFor(pluginId))
    val scoped = primitives.map { identityGrantKey(registration.identity, it) }
    kernel.register(registration.copy(declaredPrimitives = registration.declaredPrimitives + primitives))
    grants.updatePrimitives(primitives + scoped, true)
}
