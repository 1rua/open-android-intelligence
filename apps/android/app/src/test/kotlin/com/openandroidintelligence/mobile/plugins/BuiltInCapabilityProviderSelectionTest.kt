package com.openandroidintelligence.mobile.plugins

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.mobile.BuildConfig
import java.io.IOException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 用竞争包走真实验签、注册与就绪目录。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BuiltInCapabilityProviderSelectionTest {
    @Test
    fun `内建短信总开关可在同版本竞争中选回读取提供者`() = withCompetingSms { fixture ->
        val host = fixture.host
        val off = CapabilityPolicy(enabled = false, mode = READ_ONLY)
        host.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, off)
        assertTrue(host.isEnabled(SMS_COMPETITOR))
        assertThrows(ProviderRejected::class.java) { fixture.selected(SMS_QUERY) }

        host.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, off.copy(enabled = true))

        assertEquals(setOf("$SMS_PLUGIN_ID.query"), host.readyDeviceOperations(BuiltInDeviceCapability.SMS, READ_ONLY))
        assertEquals(SMS_PLUGIN_ID, fixture.selected(SMS_QUERY).identity.pluginId)
        assertEquals(SMS_PLUGIN_ID, host.authorizedBindings().single()["pluginId"])
        assertThrows(ProviderRejected::class.java) { fixture.selected(SMS_SEND) }
    }

    @Test
    fun `内建短信仅替换显式开启档位包含的同键提供者`() = withCompetingSms { fixture ->
        val host = fixture.host
        val group = BuiltInDeviceCapability.SMS
        val off = CapabilityPolicy(enabled = false, mode = READ_ONLY)
        host.setCapabilityPolicy(SMS_COMPETITOR, SMS_QUERY, CapabilityPolicy(mode = READ_ONLY))
        host.setCapabilityPolicy(SMS_COMPETITOR, SMS_SEND, CapabilityPolicy(mode = MANUAL))
        host.setDeviceCapabilityPolicy(BuiltInDeviceCapability.CALL, CapabilityPolicy(enabled = false))
        val before = fixture.grants.state.value!!
        val thirdPartyRead = fixture.selected(SMS_QUERY)
        val thirdPartyWrite = fixture.selected(SMS_SEND)

        host.setDeviceCapabilityPolicy(group, off)
        assertEquals(thirdPartyRead, fixture.selected(SMS_QUERY))
        host.setDeviceCapabilityPolicy(group, off.copy(enabled = true))
        val builtInRead = fixture.selected(SMS_QUERY)
        assertEquals(SMS_PLUGIN_ID, builtInRead.identity.pluginId)
        assertTrue(builtInRead.grantRevision > thirdPartyRead.grantRevision)
        assertEquals(builtInRead.copy(pairingId = "另一个连接"), host.selector.select(SMS_QUERY, "另一个连接"))
        assertEquals(thirdPartyWrite, fixture.selected(SMS_SEND))

        host.reload()
        assertEquals(builtInRead, fixture.selected(SMS_QUERY))
        val manual = CapabilityPolicy(mode = MANUAL)
        host.setDeviceCapabilityPolicy(group, manual)
        assertEquals(thirdPartyWrite, fixture.selected(SMS_SEND))
        host.setDeviceCapabilityPolicy(group, manual.copy(enabled = false))
        host.setDeviceCapabilityPolicy(group, manual)
        assertEquals(SMS_PLUGIN_ID, fixture.selected(SMS_SEND).identity.pluginId)
        assertEquals(setOf("$SMS_PLUGIN_ID.query"), host.readyDeviceOperations(group, MANUAL))
        assertEquals(builtInRead, fixture.selected(SMS_QUERY))
        val after = fixture.grants.state.value!!
        assertEquals(before.capabilityPolicies, after.capabilityPolicies - group.policyKey)
        assertEquals(before.explicitDisabled, after.explicitDisabled)
        assertEquals(before.granted, after.granted)
        assertTrue(host.isEnabled(SMS_COMPETITOR))
    }

    @Test
    fun `读取系统权限未就绪时保持已选内建提供者`() {
        var readBlock: String? = "READ_SMS_REQUIRED"
        withCompetingSms(readUnavailable = { readBlock }) { fixture ->
            val host = fixture.host
            val group = BuiltInDeviceCapability.SMS
            val off = CapabilityPolicy(enabled = false, mode = READ_ONLY)
            host.setDeviceCapabilityPolicy(group, off)
            host.setDeviceCapabilityPolicy(group, off.copy(enabled = true))

            assertEquals(SMS_PLUGIN_ID, fixture.selected(SMS_QUERY).identity.pluginId)
            assertTrue(host.readyDeviceOperations(group, READ_ONLY).isEmpty())
            val query = host.capabilitySnapshot().inventory.single {
                it["pluginId"] == SMS_PLUGIN_ID && it["capabilityId"] == "$SMS_PLUGIN_ID.query"
            }
            assertEquals("READ_SMS_REQUIRED", query["reason"])
            readBlock = null
            assertEquals(setOf("$SMS_PLUGIN_ID.query"), host.readyDeviceOperations(group, READ_ONLY))
        }
    }

    @Test
    fun `授权存储失败与过期操作保留已有第三方选择`() = withCompetingSms { fixture ->
        val host = fixture.host
        val group = BuiltInDeviceCapability.SMS
        val off = CapabilityPolicy(enabled = false, mode = READ_ONLY)
        val on = off.copy(enabled = true)
        host.setCapabilityPolicy(SMS_COMPETITOR, SMS_QUERY, on)
        host.setDeviceCapabilityPolicy(group, off)
        val thirdPartyRead = fixture.selected(SMS_QUERY)

        assertThrows(IllegalStateException::class.java) {
            host.setDeviceCapabilityPolicy(group, on.copy(mode = MANUAL), expectedPolicy = on)
        }
        fixture.store.rejectWrites = true
        assertThrows(IOException::class.java) { host.setDeviceCapabilityPolicy(group, on, expectedPolicy = off) }
        assertEquals(off, host.deviceCapabilityPolicy(group))
        assertEquals(thirdPartyRead, fixture.selected(SMS_QUERY))

        fixture.store.rejectWrites = false
        host.setDeviceCapabilityPolicy(group, on, expectedPolicy = off)
        assertEquals(on, host.deviceCapabilityPolicy(group))
        assertEquals(SMS_PLUGIN_ID, fixture.selected(SMS_QUERY).identity.pluginId)
    }

    private fun withCompetingSms(readUnavailable: () -> String? = { null }, test: (CompetingSmsFixture) -> Unit) {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        val provider = object : KernelPrimitiveProvider {
            override val primitiveId = "kernel.sms.read"
            override fun availability(): String? = readUnavailable()
            override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray = error("仅验证目录")
        }
        val previous = KernelPrimitiveRegistry.provider(provider.primitiveId)
        KernelPrimitiveRegistry.register(provider)
        try {
            test(competingSmsHost(context))
        } finally {
            KernelPrimitiveRegistry.unregister(provider)
            previous?.let(KernelPrimitiveRegistry::register)
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    private fun competingSmsHost(context: Application): CompetingSmsFixture {
        val audit = AndroidAuditStore()
        val store = SmsChoiceStore()
        val grants = PairingGrantStateHolder(store, audit)
        val trust = DeveloperTrustMode()
        val bundled = TestAlpPackages.compiledBundledPackage(BundledPlugin.SMS)
        val host = ProductionPluginHost(context, grants, trust, NativePluginLoader(trust), "sms-provider-choice-test",
            BuiltInPackageReader { if (it == BundledPlugin.SMS) bundled else throw BundledPluginUnavailable(it) })
        host.installStore.install(TestAlpPackages.compiledSmsPackage(pluginId = SMS_COMPETITOR))
        host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities), host.runtimes,
            audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
            mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation))
        host.enable(SMS_COMPETITOR, true)
        return CompetingSmsFixture(host, grants, store)
    }

    private class CompetingSmsFixture(val host: ProductionPluginHost, val grants: PairingGrantStateHolder, val store: SmsChoiceStore) {
        fun selected(key: String): ProviderSelection = host.selector.select(key, grants.state.value!!.pairingId)
    }

    private class SmsChoiceStore(private val persisted: PairingGrantStore = InMemoryPairingGrantStore()) : PairingGrantStore by persisted {
        var rejectWrites = false
        override fun save(binding: PairingGrantBinding, state: PairingGrantState) {
            if (rejectWrites) throw IOException("测试存储写入失败")
            persisted.save(binding, state)
        }
    }

    private companion object {
        const val SMS_COMPETITOR = "org.example.sms.selection"
        const val SMS_QUERY = "$SMS_PLUGIN_ID.query@1.0.0"
        const val SMS_SEND = "$SMS_PLUGIN_ID.send@1.0.0"
    }
}
