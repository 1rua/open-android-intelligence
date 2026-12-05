package com.openandroidintelligence.mobile.plugins

import android.content.SharedPreferences
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/** 原生插件的恢复状态只在宿主私有设置中使用。 */
internal class NativePluginCrashRecovery(private val preferences: SharedPreferences) {
    private val resident = ConcurrentHashMap<String, Any>()
    private val unconfirmedQuarantines = ConcurrentHashMap.newKeySet<String>()

    fun markLoaded(pluginId: String) {
        resident[pluginId] = Any()
    }

    fun unload(pluginId: String, stop: (String) -> Unit) {
        val generation = resident[pluginId]
        stop(pluginId)
        if (generation != null) resident.remove(pluginId, generation)
    }

    fun unloadAll(stop: () -> Unit) {
        // 等插件停止后才移除快照。重载若卡在停止回调，崩溃处理仍能找到该插件。
        val stopping = HashMap(resident)
        stop()
        stopping.forEach { (id, generation) -> resident.remove(id, generation) }
    }

    fun forgetUnloaded(isLoaded: (String) -> Boolean) {
        resident.forEach { (id, generation) ->
            if (!isLoaded(id)) resident.remove(id, generation)
        }
    }

    fun persistPending(inFlight: Set<String>) {
        // 先读在途集合，再读驻留集合，覆盖插件刚加载完成的交接。此处无需宿主锁。
        val affected = buildSet { addAll(inFlight); addAll(resident.keys) }
        if (affected.isEmpty()) return
        val edit = preferences.edit()
        affected.forEach { edit.putBoolean(PENDING + it, true) }
        check(edit.commit()) { WRITE_FAILED }
    }

    fun restoreAtStartup() {
        val affected = preferences.all.mapNotNull { (key, value) ->
            if (value == true) interruptedPlugin(key) else null
        }.toSet()
        if (affected.isEmpty()) return
        val edit = preferences.edit()
        affected.forEach { id ->
            markQuarantined(edit, id)
            edit.remove(LOADING + id).remove(PENDING + id)
        }
        // 同一次提交接管待隔离标记与旧版在途标记，重启重放不会重复计数。
        if (!edit.commit()) {
            unconfirmedQuarantines.addAll(affected)
            Log.w(LOG_TAG, WRITE_FAILED)
        }
    }

    fun isQuarantined(pluginId: String): Boolean = pluginId in unconfirmedQuarantines ||
        preferences.getBoolean(QUARANTINED + pluginId, false) ||
        preferences.getBoolean(PENDING + pluginId, false) || preferences.getBoolean(LOADING + pluginId, false)

    fun crashCount(pluginId: String): Int = preferences.getInt(CRASHES + pluginId, 0)

    fun selectUiProvider(pluginId: String?) {
        check(preferences.edit().putString(UI_PROVIDER, pluginId).commit()) { WRITE_FAILED }
    }

    fun selectedUiProvider(): String? = preferences.getString(UI_PROVIDER, null)

    fun setLoading(pluginId: String, loading: Boolean): Boolean {
        val edit = preferences.edit()
        if (loading) edit.putBoolean(LOADING + pluginId, true) else edit.remove(LOADING + pluginId)
        return edit.commit()
    }

    fun quarantine(pluginId: String) {
        val edit = preferences.edit()
        markQuarantined(edit, pluginId)
        check(edit.commit()) { WRITE_FAILED }
    }

    fun clear(pluginId: String) {
        // 写盘失败时进程内的偏好仍可能已更新，只有明确落盘后才解除隔离。
        if (isQuarantined(pluginId)) unconfirmedQuarantines.add(pluginId)
        check(preferences.edit().remove(QUARANTINED + pluginId).remove(PENDING + pluginId)
            .remove(LOADING + pluginId).commit()) { WRITE_FAILED }
        unconfirmedQuarantines.remove(pluginId)
    }

    private fun markQuarantined(edit: SharedPreferences.Editor, pluginId: String) {
        if (!preferences.getBoolean(QUARANTINED + pluginId, false)) {
            edit.putInt(CRASHES + pluginId, crashCount(pluginId) + 1)
        }
        edit.putBoolean(QUARANTINED + pluginId, true)
    }

    private fun interruptedPlugin(key: String): String? = when {
        key.startsWith(LOADING) -> key.removePrefix(LOADING)
        key.startsWith(PENDING) -> key.removePrefix(PENDING)
        else -> null
    }

    private companion object {
        const val LOG_TAG = "NativePluginRecovery"
        const val WRITE_FAILED = "NATIVE_PLUGIN_RECOVERY_WRITE_FAILED"
        const val LOADING = "loading:"
        const val PENDING = "pending:"
        const val QUARANTINED = "quarantined:"
        const val CRASHES = "crashes:"
        const val UI_PROVIDER = "ui-provider"
    }
}
