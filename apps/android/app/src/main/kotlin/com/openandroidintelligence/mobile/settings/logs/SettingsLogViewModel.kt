package com.openandroidintelligence.mobile.settings.logs

import android.net.Uri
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

internal enum class SettingsLogNotice { CLEARED, CLEAR_FAILED, EXPORTED, EXPORT_FAILED }

internal data class SettingsLogOperations(
    val exporting: Boolean = false,
    val clearing: Boolean = false,
    val notice: SettingsLogNotice? = null,
)

internal class SettingsLogViewModel(
    private val store: RuntimeLogStore?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _runtime = MutableStateFlow<RuntimeLogSnapshot?>(null)
    val runtime = _runtime.asStateFlow()
    val runtimeAvailable get() = store != null
    private val _filter = MutableStateFlow(RuntimeLogFilter())
    val filter = _filter.asStateFlow()
    private val _operations = MutableStateFlow(SettingsLogOperations())
    val operations = _operations.asStateFlow()
    private val requestedRefresh = MutableStateFlow(0L)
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
        _operations.update { it.copy(exporting = true, notice = null) }
        return document.filename
    }

    fun filePickerFailed() {
        if (pendingExport == null) return
        pendingExport = null
        _operations.update { it.copy(exporting = false, notice = SettingsLogNotice.EXPORT_FAILED) }
    }

    fun finishExport(uri: Uri?, open: (Uri) -> OutputStream?) {
        val document = pendingExport ?: return
        pendingExport = null
        if (uri == null) {
            _operations.update { it.copy(exporting = false) }
            return
        }
        viewModelScope.launch {
            val saved = withContext(io) { document.saveTo { open(uri) } }
            _operations.update {
                it.copy(exporting = false, notice = if (saved) SettingsLogNotice.EXPORTED else SettingsLogNotice.EXPORT_FAILED)
            }
        }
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
