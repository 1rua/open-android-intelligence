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

/** 只迁移本机四组实际授权。其他设置、账号和历史记录保持原样。 */
class PhoneSettings(context: Context) {
    private val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    val notificationScope = NotificationScope(context)
    private val mutableState = MutableStateFlow(load())
    val state = mutableState.asStateFlow()
    private val stopped = MutableStateFlow(false)
    val emergencyStopped = stopped.asStateFlow()
    // 只向设置备份声明当前版本能写回的能力，历史授权仍留在本机。
    val policyKeys: Set<String> = if (BuildConfig.ALLOW_PHONE_CONTROL) {
        BuiltInDeviceCapability.entries.mapTo(linkedSetOf()) { it.policyKey }
    } else emptySet()

    fun stop() {
        revoke()
        PhoneLocalControlUiRegistry.current?.emergencyStop() ?: PhoneLocalControlUiRegistry.notifyEmergencyStop()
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
        changes.forEach { (key, value) ->
            if (value == null) {
                updated.remove(key)
            } else {
                val group = BuiltInDeviceCapability.entries.single { it.policyKey == key }
                updated[key] = group.normalize(value)
            }
        }
        // 首笔新设置连同其余组的有效决定一起提交，防止修改任意一组后重新启用旧版已禁用的操作。
        val edit = preferences.edit().putLong(REVISION, before.revision + 1).putInt(MODEL, CURRENT_MODEL)
        policyKeys.forEach { key ->
            val policy = updated[key]
            if (policy == null) edit.remove(storageKey(key)) else edit.putString(storageKey(key), encode(policy))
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
        val stored = prefs.all
        if (stored.isEmpty()) return PhonePreferences()
        require("$PREFIX.error" !in stored)
        val revision = (stored[REVISION] ?: 0L) as Long
        require(revision >= 0L && revision < Long.MAX_VALUE)
        val previous = when (stored[MODEL]) {
            5 -> PreviousPhonePermissions(stored, PREFIX, revision)
            CURRENT_MODEL -> null
            else -> throw IllegalArgumentException("LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED")
        }
        val selected = BuiltInDeviceCapability.entries.mapNotNull { group ->
            val raw = stored[storageKey(group.policyKey)] ?: return@mapNotNull null
            val value = JSONObject(raw as String)
            require(value.keys().asSequence().toSet() == setOf("enabled", "mode"))
            val mode = CapabilityAuthorizationMode.valueOf(value.getString("mode"))
            val policy = group.normalize(CapabilityPolicy(value.get("enabled") as Boolean, mode))
            group.policyKey to (previous?.restrict(group, policy) ?: policy)
        }
        return PhonePreferences(revision, selected.toMap())
    }

    private fun encode(policy: CapabilityPolicy): String =
        JSONObject().put("enabled", policy.enabled).put("mode", policy.mode.name).toString()

    private fun storageKey(key: String) =
        "$PREFIX.capability." + Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray())

    private companion object {
        const val FILE = "open_android_intelligence_device_capabilities"
        const val MODEL = "android_capability_authorization_model"
        const val CURRENT_MODEL = 6
        const val PREFIX = "device_capability_policy"
        const val REVISION = "$PREFIX.revision"
    }
}
