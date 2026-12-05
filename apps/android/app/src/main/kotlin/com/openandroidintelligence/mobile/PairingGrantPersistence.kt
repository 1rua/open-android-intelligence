package com.openandroidintelligence.mobile

import android.content.Context
import android.content.SharedPreferences
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.kernel.PairingGrantBinding
import com.openandroidintelligence.kernel.PairingGrantState
import com.openandroidintelligence.kernel.PairingGrantStore
import java.util.Base64

/** 设备能力策略保存于安装实例，连接绑定只用于运行期投影。 */
class SharedPreferencesPairingGrantStore(
    private val preferences: SharedPreferences,
) : PairingGrantStore {
    override fun load(binding: PairingGrantBinding): PairingGrantState = synchronized(SharedPreferencesPairingGrantStore::class.java) {
        val stored = preferences.all
        if (stored.isEmpty()) return@synchronized PairingGrantState(binding.pairingId)
        check(preferences.getInt(MODEL, 0) == PairingGrantState.CURRENT_AUTHORIZATION_MODEL) {
            "LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED"
        }
        check(listOf("revision", "disabled", "local_primitives").all { preferences.contains("$GLOBAL.$it") }) {
            "LOCAL_AUTHORIZATION_STATE_INCOMPLETE"
        }
        val policies = stored.filterKeys { it.startsWith("$POLICY.") }.map { (key, value) ->
            val decoded = String(Base64.getUrlDecoder().decode(key.removePrefix("$POLICY.")), Charsets.UTF_8)
            val json = org.json.JSONObject(value as? String ?: error("LOCAL_POLICY_CORRUPTED"))
            check(json.keys().asSequence().toSet() == setOf("enabled", "mode")) { "LOCAL_POLICY_CORRUPTED" }
            decoded to CapabilityPolicy(json.getBoolean("enabled"), CapabilityAuthorizationMode.valueOf(json.getString("mode")))
        }.toMap()
        val decisions = preferences.getString("$GLOBAL.decision_revisions", null)?.let { text ->
            val values = org.json.JSONObject(text)
            values.keys().asSequence().associateWith(values::getLong)
        }.orEmpty()
        PairingGrantState(
            pairingId = binding.pairingId,
            revision = preferences.getLong("$GLOBAL.revision", 0),
            explicitDisabled = preferences.getStringSet("$GLOBAL.disabled", emptySet()).orEmpty().toSet(),
            capabilityPolicies = policies,
            granted = preferences.getStringSet("$GLOBAL.local_primitives", emptySet()).orEmpty().toSet(),
            localError = preferences.getString("$GLOBAL.error", null),
            decisionRevisions = decisions,
        ).withStablePluginCapabilityDenials()
    }

    override fun save(binding: PairingGrantBinding, state: PairingGrantState) = synchronized(SharedPreferencesPairingGrantStore::class.java) {
        require(state.pairingId == binding.pairingId) { "pairing transport projection mismatch" }
        check(!state.migrationRequired) { "LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED" }
        val saved = state.withStablePluginCapabilityDenials()
        val edit = preferences.edit()
            .putInt(MODEL, PairingGrantState.CURRENT_AUTHORIZATION_MODEL)
            .putLong("$GLOBAL.revision", saved.revision)
            .putString("$GLOBAL.decision_revisions", org.json.JSONObject(saved.decisionRevisions).toString())
            .putStringSet("$GLOBAL.disabled", saved.explicitDisabled.toSet())
            .putStringSet("$GLOBAL.local_primitives", saved.granted.toSet())
            .apply {
                if (saved.localError == null) remove("$GLOBAL.error") else putString("$GLOBAL.error", saved.localError)
            }
        preferences.all.keys.filter { it.startsWith("$POLICY.") }.forEach(edit::remove)
        saved.capabilityPolicies.forEach { (key, policy) ->
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray(Charsets.UTF_8))
            val json = org.json.JSONObject().put("enabled", policy.enabled).put("mode", policy.mode.name)
            edit.putString("$POLICY.$encoded", json.toString())
        }
        check(edit.commit()) { "INSTALLATION_CAPABILITY_PERSISTENCE_FAILED" }
    }

    companion object {
        private const val PREFERENCES_NAME = "open_android_intelligence_device_capabilities"
        private const val MODEL = "android_capability_authorization_model"
        private const val GLOBAL = "device_capability_policy"
        private const val POLICY = "$GLOBAL.capability"

        fun from(context: Context): SharedPreferencesPairingGrantStore = SharedPreferencesPairingGrantStore(
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        )
    }
}
