package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PairingGrantPersistenceTest {
    private val binding = PairingGrantBinding("https://gateway.example", "account-a", "install-a")
    private fun context() = ApplicationProvider.getApplicationContext<Application>()
    private fun preferences() = context().getSharedPreferences("open_android_intelligence_device_capabilities", Application.MODE_PRIVATE)

    @Test fun 已保存的授权版本仅随对应决定变化() {
        fun restore() = PairingGrantStateHolder(SharedPreferencesPairingGrantStore.from(context()), AndroidAuditStore()).apply { bind(binding) }
        val grants = restore()
        val reading = CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY)
        val original = grants.updateCapabilityPolicy("job-query", reading).decisionRevision(listOf("job-query"))
        assertTrue(original > 0L)

        grants.updateCapabilityPolicy("job-cancel", CapabilityPolicy(enabled = false))
        val reopened = restore()
        assertEquals(original, requireNotNull(reopened.state.value).decisionRevision(listOf("job-query")))

        reopened.updateCapabilityPolicy("job-query", reading.copy(enabled = false))
        reopened.updateCapabilityPolicy("job-query", reading)
        assertTrue(requireNotNull(restore().state.value).decisionRevision(listOf("job-query")) > original)
    }

    @Test fun globalPolicySurvivesCoreAccountAndProcessChanges() {
        val store = SharedPreferencesPairingGrantStore.from(context())
        val holder = PairingGrantStateHolder(store, AndroidAuditStore()).apply { bind(binding) }
        assertEquals(CapabilityAuthorizationMode.MANUAL, holder.capabilityPolicy("sms").mode)
        holder.updateCapabilityPolicy("sms", CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY))
        val other = binding.copy(gatewayId = "https://other.example", accountId = "account-b")
        holder.bind(other)
        assertEquals(CapabilityAuthorizationMode.READ_ONLY, holder.capabilityPolicy("sms").mode)
        val restarted = SharedPreferencesPairingGrantStore.from(context()).load(other)
        assertEquals(CapabilityAuthorizationMode.READ_ONLY, restarted.capabilityPolicies["sms"]!!.mode)
        assertFalse(restarted.migrationRequired)
        assertFalse(restarted.permits("kernel.background.run"))
    }

    @Test fun removingConnectionsAndOfflineChangesPreserveTheInstallationPolicy() {
        val store = SharedPreferencesPairingGrantStore.from(context())
        val holder = PairingGrantStateHolder(store, AndroidAuditStore()).apply { bind(binding) }
        holder.updateCapabilityPolicy("calls", CapabilityPolicy(enabled = false))
        holder.clearCurrent()
        assertNull(holder.currentBinding())
        assertNotNull(holder.state.value)
        holder.updateCapabilityPolicy("sms", CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC))
        holder.bind(binding.copy(accountId = "another"))
        assertFalse(holder.capabilityPolicy("calls").enabled)
        assertEquals(CapabilityAuthorizationMode.AUTOMATIC, holder.capabilityPolicy("sms").mode)
    }

    @Test fun `当前存储缺少完整策略时拒绝授权`() {
        val preferences = preferences()
        preferences.edit().putInt("android_capability_authorization_model", PairingGrantState.CURRENT_AUTHORIZATION_MODEL).commit()
        val holder = PairingGrantStateHolder(SharedPreferencesPairingGrantStore.from(context()), AndroidAuditStore())
        assertEquals("LOCAL_AUTHORIZATION_STATE_INCOMPLETE", holder.state.value?.localError)
        assertFalse(holder.capabilityPolicy("built-in-device:sms").enabled)
    }
}
