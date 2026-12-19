package com.openandroidintelligence.mobile.phone

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.openandroidintelligence.control.ScreenHostRegistry
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.mobile.BuildConfig
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject

enum class CapabilityAuthorizationMode { MANUAL, READ_ONLY, AUTOMATIC }

data class CapabilityPolicy(
    val enabled: Boolean = false,
    val mode: CapabilityAuthorizationMode = CapabilityAuthorizationMode.MANUAL,
)

/** 四项本机设置直接决定能否读写。没有用户选择时不开放私人数据。 */
enum class BuiltInDeviceCapability(val routeKey: String, private val writable: Boolean) {
    SCREEN("screen", true), SMS("sms", true), NOTIFICATION("notification", false), CALL("call", false);

    val policyKey get() = "built-in-device:$routeKey"

    val modes get() = listOf(CapabilityAuthorizationMode.READ_ONLY) + if (writable) {
        listOf(CapabilityAuthorizationMode.MANUAL, CapabilityAuthorizationMode.AUTOMATIC)
    } else emptyList()

    fun normalize(policy: CapabilityPolicy): CapabilityPolicy =
        if (writable) policy else policy.copy(mode = CapabilityAuthorizationMode.READ_ONLY)

    fun permissions(mode: CapabilityAuthorizationMode): Set<String> = when (this) {
        SCREEN -> setOf("screen.read", "screen.capture", "screen.control")
        SMS -> if (mode == CapabilityAuthorizationMode.READ_ONLY) setOf("sms.read") else setOf("sms.read", "sms.send")
        NOTIFICATION -> setOf("notifications.read")
        CALL -> setOf("call-log.read")
    }
}

data class PhonePreferences(
    val revision: Long = 0,
    val capabilityPolicies: Map<String, CapabilityPolicy> = emptyMap(),
    val localError: String? = null,
) {
    fun capabilityPolicy(key: String): CapabilityPolicy =
        if (localError != null) CapabilityPolicy() else capabilityPolicies[key] ?: CapabilityPolicy()
}

/** 只读取旧设置中用户选定的四个开关及模式。其他设置、账号和历史记录保持原样。 */
class PhoneSettings(context: Context) {
    private val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    val notificationScope = NotificationScope(context)
    private val mutableState = MutableStateFlow(load())
    val state = mutableState.asStateFlow()
    private val stopped = MutableStateFlow(false)
    val emergencyStopped = stopped.asStateFlow()
    val policyKeys = BuiltInDeviceCapability.entries.mapTo(linkedSetOf()) { it.policyKey }

    fun stop() {
        revoke()
        PhoneLocalControlUiRegistry.current?.emergencyStop()
    }

    @Synchronized
    fun revoke() {
        if (stopped.value) return
        stopped.value = true
        ScreenHostRegistry.controlLeases.revokeAll()
    }

    fun policy(group: BuiltInDeviceCapability): CapabilityPolicy =
        group.normalize(state.value.capabilityPolicy(group.policyKey))

    @Synchronized
    fun setDeviceCapabilityPolicy(
        group: BuiltInDeviceCapability, next: CapabilityPolicy, expectedPolicy: CapabilityPolicy,
    ) {
        check(BuildConfig.ALLOW_PHONE_CONTROL && policy(group) == expectedPolicy) { "LOCAL_CAPABILITY_POLICY_CHANGED" }
        checkNotNull(compareAndSetCapabilityPolicies(state.value.revision, mapOf(group.policyKey to group.normalize(next))))
    }

    @Synchronized
    fun compareAndSetCapabilityPolicies(expected: Long, changes: Map<String, CapabilityPolicy?>): PhonePreferences? {
        val before = state.value
        if (expected != before.revision || before.localError != null || !BuildConfig.ALLOW_PHONE_CONTROL) return null
        require(changes.keys.all(policyKeys::contains))
        val updated = before.capabilityPolicies.toMutableMap()
        val edit = preferences.edit().putLong(REVISION, before.revision + 1).putInt(MODEL, 5)
        changes.forEach { (key, value) ->
            if (value == null) {
                updated.remove(key)
                edit.remove(storageKey(key))
            } else {
                val group = BuiltInDeviceCapability.entries.single { it.policyKey == key }
                val normalized = group.normalize(value)
                updated[key] = normalized
                edit.putString(storageKey(key), encode(normalized))
            }
        }
        if (!edit.commit()) {
            mutableState.value = before.copy(localError = "LOCAL_AUTHORIZATION_UPDATE_INCOMPLETE")
            error("PHONE_SETTINGS_WRITE_FAILED")
        }
        return PhonePreferences(before.revision + 1, updated.toMap()).also { mutableState.value = it }
    }

    private fun load(): PhonePreferences = try {
        readSettings(preferences)
    } catch (failure: JSONException) {
        corrupted(failure)
    } catch (failure: IllegalArgumentException) {
        corrupted(failure)
    } catch (failure: ClassCastException) {
        corrupted(failure)
    }

    private fun corrupted(failure: Exception): PhonePreferences {
        Log.w("PhoneSettings", "LOCAL_POLICY_CORRUPTED:" + failure.javaClass.simpleName)
        return PhonePreferences(localError = "LOCAL_POLICY_CORRUPTED")
    }

    private fun readSettings(prefs: SharedPreferences): PhonePreferences {
        if (prefs.all.isEmpty()) return PhonePreferences()
        require(prefs.getInt(MODEL, 0) == 5 && !prefs.contains("$PREFIX.error"))
        val selected = BuiltInDeviceCapability.entries.mapNotNull { group ->
            val raw = prefs.getString(storageKey(group.policyKey), null) ?: return@mapNotNull null
            val value = JSONObject(raw)
            val mode = CapabilityAuthorizationMode.valueOf(value.getString("mode"))
            group.policyKey to group.normalize(CapabilityPolicy(value.getBoolean("enabled"), mode))
        }
        return PhonePreferences(prefs.getLong(REVISION, 0), selected.toMap())
    }

    private fun encode(policy: CapabilityPolicy): String =
        JSONObject().put("enabled", policy.enabled).put("mode", policy.mode.name).toString()

    private fun storageKey(key: String) =
        "$PREFIX.capability." + Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray())

    private companion object {
        const val FILE = "open_android_intelligence_device_capabilities"
        const val MODEL = "android_capability_authorization_model"
        const val PREFIX = "device_capability_policy"
        const val REVISION = "$PREFIX.revision"
    }
}
