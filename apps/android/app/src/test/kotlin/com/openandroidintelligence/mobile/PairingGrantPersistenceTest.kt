package com.openandroidintelligence.mobile

import android.app.Application
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.plugin.pkg.PluginIdentity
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
    private fun preferences() = context().getSharedPreferences("open_android_intelligence_pairing_grants", Application.MODE_PRIVATE)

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

    @Test fun migrationIsAtomicIdempotentAndNeverImportsOldAutomaticOrBackgroundGrants() {
        val old = "pairing_grant_v1.${binding.storageKey}"
        val other = "pairing_grant_v1.${binding.copy(accountId = "b").storageKey}"
        val author = PluginIdentity("org.example.reader", "a".repeat(64), "1.0.0")
        preferences().edit().putInt("android_capability_authorization_model", 2)
            .putLong("$old.revision", 7).putStringSet("$old.granted", setOf("kernel.sms.read", "kernel.background.run"))
            .putStringSet("$other.disabled", setOf(identityGrantKey(author, "kernel.sms.read")))
            .putStringSet("android_capability_legacy_scopes", setOf(binding.storageKey))
            .putBoolean("android_capability_unknown_legacy_scopes", true)
            .putString("unrelated_login_reference", "preserve-me").commit()
        val store = SharedPreferencesPairingGrantStore.from(context())
        val first = store.load(binding)
        assertEquals(8L, first.revision)
        assertFalse(first.migrationRequired)
        assertTrue(first.granted.isEmpty())
        assertTrue(first.capabilityPolicies.isEmpty())
        assertFalse(first.permits("kernel.background.run"))
        assertFalse(first.permits(identityGrantKey(author.copy(version = "2.0.0"), "kernel.sms.read")))
        assertFalse(preferences().all.keys.any { it.startsWith("pairing_grant_v1.") })
        assertFalse(preferences().contains("android_capability_legacy_scopes"))
        assertFalse(preferences().contains("android_capability_unknown_legacy_scopes"))
        assertEquals("preserve-me", preferences().getString("unrelated_login_reference", null))
        val second = SharedPreferencesPairingGrantStore.from(context()).load(binding)
        assertEquals(first, second)
    }

    @Test fun migrationCommitFailureLeavesOldStateAndCanBeRetriedWithoutPartialPolicy() {
        val actual = preferences()
        val old = "pairing_grant_v1.${binding.storageKey}"
        actual.edit().putLong("$old.revision", 4).commit()
        val failing = object : SharedPreferences by actual {
            override fun edit(): SharedPreferences.Editor {
                val editor = actual.edit()
                return java.lang.reflect.Proxy.newProxyInstance(
                    SharedPreferences.Editor::class.java.classLoader,
                    arrayOf(SharedPreferences.Editor::class.java),
                ) { proxy, method, args ->
                    if (method.name == "commit") false
                    else method.invoke(editor, *(args ?: emptyArray())).let { if (it === editor) proxy else it }
                } as SharedPreferences.Editor
            }
        }
        try { SharedPreferencesPairingGrantStore(failing); fail("failed commit must stop migration") }
        catch (expected: IllegalStateException) { assertEquals("INSTALLATION_CAPABILITY_MIGRATION_FAILED", expected.message) }
        assertFalse(actual.contains("installation_capability_policy_v3.revision"))
        assertTrue(actual.contains("$old.revision"))
        assertEquals(5L, SharedPreferencesPairingGrantStore(actual).load(binding).revision)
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

    @Test fun unknownGlobalModelOrIncompleteCurrentStateFailsClosed() {
        preferences().edit().putInt("android_capability_authorization_model", 99).commit()
        try { SharedPreferencesPairingGrantStore.from(context()); fail("future models must be rejected") }
        catch (expected: IllegalStateException) { assertEquals("LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED", expected.message) }
        preferences().edit().putInt("android_capability_authorization_model", 3).commit()
        try { SharedPreferencesPairingGrantStore.from(context()).load(binding); fail("incomplete policy must be rejected") }
        catch (expected: IllegalStateException) { assertEquals("LOCAL_AUTHORIZATION_STATE_INCOMPLETE", expected.message) }
    }

    @Test fun staleOldBinaryWritesCannotChangeCurrentPolicyOrDemandAnotherMigration() {
        val store = SharedPreferencesPairingGrantStore.from(context())
        val holder = PairingGrantStateHolder(store, AndroidAuditStore()).apply { bind(binding) }
        holder.updateCapabilityPolicy("sms", CapabilityPolicy(enabled = false))
        val current = store.load(binding)
        val old = "pairing_grant_v1.${binding.storageKey}"
        preferences().edit().putLong("$old.revision", 999).putStringSet("$old.granted", setOf("kernel.sms.read")).commit()
        assertEquals(current, SharedPreferencesPairingGrantStore.from(context()).load(binding))
        assertFalse(preferences().all.keys.any { it.startsWith("pairing_grant_v1.") })
    }
    @Test fun versionThreeMigrationPreservesEveryPolicyAndWritesADowngradeBarrier() {
        val scope = "sms"
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(scope.toByteArray())
        preferences().edit().putInt("android_capability_authorization_model", 3)
            .putLong("installation_capability_policy_v3.revision", 19)
            .putStringSet("installation_capability_policy_v3.disabled", setOf("off"))
            .putStringSet("installation_capability_policy_v3.local_primitives", setOf("kernel.store.read"))
            .putBoolean("installation_capability_policy_v3.screen_selection", false)
            .putString("installation_capability_policy_v3.capability.$encoded",
                """{"enabled":true,"mode":"READ_ONLY","allowedSources":["BANK-ID","+86 13800000000"],"includeContent":false}""")
            .commit()
        val first = SharedPreferencesPairingGrantStore.from(context()).load(binding)
        assertEquals(4, preferences().getInt("android_capability_authorization_model", 0))
        assertEquals(19L, first.revision)
        assertEquals(setOf("off"), first.explicitDisabled)
        assertEquals(setOf("kernel.store.read"), first.granted)
        val sms = first.capabilityPolicies.getValue(scope)
        assertEquals(SmsScopeMode.PHONE_NUMBERS, sms.smsScopeMode)
        assertEquals(setOf("BANK-ID", "+86 13800000000"), sms.allowedSources)
        assertFalse(sms.includeContent)
        assertEquals(first, SharedPreferencesPairingGrantStore.from(context()).load(binding))
        // The released v3 store checks model in 0..3 before loading any policy.
        val oldBinaryModel = preferences().getInt("android_capability_authorization_model", 0)
        assertFalse(oldBinaryModel in 0..3)
    }

    @Test fun keywordAndEmptyRestrictedScopesRoundTripWithoutChangingPassiveOrPushDefaults() {
        val holder = PairingGrantStateHolder(SharedPreferencesPairingGrantStore.from(context()), AndroidAuditStore())
        val keywordPolicy = CapabilityPolicy(smsScopeMode = SmsScopeMode.KEYWORDS, smsKeywords = setOf("code", "%", "_", "'"),
            includeContent = false, mode = CapabilityAuthorizationMode.READ_ONLY)
        holder.updateCapabilityPolicy("keyword-sms", keywordPolicy)
        val emptyNumbers = CapabilityPolicy(smsScopeMode = SmsScopeMode.PHONE_NUMBERS)
        holder.updateCapabilityPolicy("empty-numbers", emptyNumbers)
        val saved = SharedPreferencesPairingGrantStore.from(context()).load(binding)
        assertEquals(keywordPolicy, saved.capabilityPolicies.getValue("keyword-sms"))
        assertEquals(emptyNumbers, saved.capabilityPolicies.getValue("empty-numbers"))
        assertFalse(SmsScopeMatcher.hasConditions(emptyNumbers.smsScopeMode, emptyNumbers.allowedSources, emptyNumbers.smsKeywords))
        assertEquals(4, preferences().getInt("android_capability_authorization_model", 0))
        assertFalse(com.openandroidintelligence.mobile.push.PushConfiguration().sms.enabled)
        assertEquals(SmsScopeMode.ALL, com.openandroidintelligence.mobile.push.PushConfiguration().sms.scope.mode)
    }

    @Test fun partialOrUnknownScopeFieldsFailClosedInsteadOfUsingTheAllDefault() {
        val store = SharedPreferencesPairingGrantStore.from(context())
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("sms".toByteArray())
        val key = "installation_capability_policy_v3.capability.$encoded"
        for (extra in listOf("\"smsScopeMode\":\"KEYWORDS\"", "\"smsScopeMode\":\"FUTURE\",\"smsKeywords\":[]")) {
            preferences().edit().putString(key,
                """{"enabled":true,"mode":"MANUAL","allowedSources":[],"includeContent":false,$extra}""").commit()
            assertThrows(Exception::class.java) { store.load(binding) }
        }
    }
}
