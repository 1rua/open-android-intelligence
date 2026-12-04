package com.openandroidintelligence.mobile.settings.logs

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogSnapshot
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogStore
import java.io.OutputStream
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PENDING_PICKER_KEY = "settings.logs.pendingPicker"

internal enum class SettingsLogNotice { CLEARED, CLEAR_FAILED, EXPORTED, EXPORT_FAILED }

internal data class SettingsLogOperations(
    val exporting: Boolean = false,
    val clearing: Boolean = false,
    val notice: SettingsLogNotice? = null,
)

internal class SettingsLogViewModel(
    private val store: RuntimeLogStore?,
    private val savedState: SavedStateHandle,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _runtime = MutableStateFlow<RuntimeLogSnapshot?>(null)
    val runtime = _runtime.asStateFlow()
    val runtimeAvailable get() = store != null
    private val _filter = MutableStateFlow(RuntimeLogFilter())
    val filter = _filter.asStateFlow()
    private val pickerPending get() = savedState.get<Boolean>(PENDING_PICKER_KEY) == true
    private val _operations = MutableStateFlow(SettingsLogOperations(exporting = pickerPending))
    val operations = _operations.asStateFlow()
    private val requestedRefresh = MutableStateFlow(0L)
    // 仅保存选择器等待标记，导出快照和筛选条件只留在内存中。
    private var pendingExport: SettingsLogDocument? = null

    init {
        if (store != null) viewModelScope.launch { readChanges(store) }
    }

    fun updateFilter(value: RuntimeLogFilter) { _filter.value = value }

    fun refreshRuntime() { requestedRefresh.update { it + 1 } }

    fun clearRuntime() {
        val source = store ?: return
        if (_operations.value.clearing || _operations.value.exporting) return
        _operations.update { it.copy(clearing = true, notice = null) }
        viewModelScope.launch {
            val cleared = withContext(io) { source.clear() }
            if (cleared) _runtime.value = null
            refreshRuntime()
            _operations.update {
                it.copy(clearing = false, notice = if (cleared) SettingsLogNotice.CLEARED else SettingsLogNotice.CLEAR_FAILED)
            }
        }
    }

    fun beginExport(payload: SettingsLogPayload, exportedAt: Instant, appInfo: SettingsLogAppInfo): String? {
        if (_operations.value.exporting || _operations.value.clearing) return null
        val document = SettingsLogDocument.freeze(payload, exportedAt, appInfo)
        pendingExport = document
        savedState[PENDING_PICKER_KEY] = true
        _operations.update { it.copy(exporting = true, notice = null) }
        return document.filename
    }

    fun filePickerFailed() {
        if (!pickerPending) return
        clearPendingPicker()
        completeExport(SettingsLogNotice.EXPORT_FAILED)
    }

    fun finishExport(uri: Uri?, open: (Uri) -> OutputStream?) {
        if (!pickerPending) return
        val document = pendingExport
        clearPendingPicker()
        if (uri == null || document == null) {
            // 进程重建后缺少点击时的快照，要求用户重新发起导出。
            completeExport(if (uri == null) null else SettingsLogNotice.EXPORT_FAILED)
            return
        }
        viewModelScope.launch {
            val saved = withContext(io) { document.saveTo { open(uri) } }
            completeExport(if (saved) SettingsLogNotice.EXPORTED else SettingsLogNotice.EXPORT_FAILED)
        }
    }

    private fun clearPendingPicker() {
        savedState.remove<Boolean>(PENDING_PICKER_KEY)
        pendingExport = null
    }

    private fun completeExport(notice: SettingsLogNotice?) {
        _operations.update { it.copy(exporting = false, notice = notice) }
    }

    private suspend fun readChanges(source: RuntimeLogStore) {
        combine(source.changes, requestedRefresh) { _, refresh -> refresh }.conflate().collect { refresh ->
            val snapshot = withContext(io) {
                source.snapshot().let { it.copy(records = it.records.asReversed().sortedByDescending { row -> row.timestamp }) }
            }
            // 清空并发期间读出的旧记录不能再次出现在列表或导出数据中。
            if (refresh == requestedRefresh.value && !_operations.value.clearing) _runtime.value = snapshot
        }
    }
}
