package com.openandroidintelligence.mobile.settings.logs

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogSnapshot
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogStore
import java.io.OutputStream
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

internal data class SettingsLogPickerRequest(val id: SettingsLogExportId, val fileName: String? = null)

internal class SettingsLogViewModel(
    private val store: RuntimeLogStore?,
    private val savedState: SavedStateHandle,
    private val exports: SettingsLogExportStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _runtime = MutableStateFlow<RuntimeLogSnapshot?>(null)
    val runtime = _runtime.asStateFlow()
    val runtimeAvailable get() = store != null
    private val _filter = MutableStateFlow(RuntimeLogFilter())
    val filter = _filter.asStateFlow()
    private val _picker = MutableStateFlow(
        SettingsLogExportId.restore(savedState.get<Any>(PENDING_PICKER_KEY))?.let { SettingsLogPickerRequest(it) },
    )
    val picker = _picker.asStateFlow()
    private val _operations = MutableStateFlow(initialOperations())
    val operations = _operations.asStateFlow()
    private val requestedRefresh = MutableStateFlow(0L)

    init {
        if (store != null) viewModelScope.launch { readChanges(store) }
    }

    fun updateFilter(value: RuntimeLogFilter) { _filter.value = value }

    fun onPageResumed() {
        refreshRuntime()
        val awaiting = _picker.value?.takeIf { it.fileName == null }?.id
        viewModelScope.launch {
            val available = withContext(io) { exports.pruneAndCheck(awaiting) }
            if (awaiting != null && !available) filePickerFailed(awaiting)
        }
    }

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

    fun beginExport(payload: SettingsLogPayload, exportedAt: Instant, readAppInfo: () -> SettingsLogAppInfo) {
        if (_operations.value.exporting || _operations.value.clearing) return
        val document = SettingsLogDocument.freeze(payload, exportedAt)
        val id = SettingsLogExportId.create()
        _operations.update { it.copy(exporting = true, notice = null) }
        viewModelScope.launch {
            try {
                val staged = withContext(io) { exports.stage(id, document, readAppInfo) }
                if (staged) _picker.value = SettingsLogPickerRequest(id, document.filename)
                else completeExport(SettingsLogNotice.EXPORT_FAILED)
            } catch (cancelled: CancellationException) {
                discardExport(id)
                throw cancelled
            }
        }
    }

    fun launchPicker(id: SettingsLogExportId, launch: (String) -> Unit) {
        val request = _picker.value?.takeIf { it.id == id } ?: return
        val fileName = request.fileName ?: return
        // 保存的状态只有请求编号，文件选择器重建时沿用原编号且无需重新打开。
        savedState[PENDING_PICKER_KEY] = id.value
        _picker.value = request.copy(fileName = null)
        runCatching { launch(fileName) }.getOrElse { failure ->
            when (failure) {
                is CancellationException -> throw failure
                is ActivityNotFoundException, is SecurityException, is IllegalStateException -> filePickerFailed(id)
                else -> throw failure
            }
        }
    }

    fun filePickerFailed(id: SettingsLogExportId) = resolvePicker(id) {
        discardExport(id)
        SettingsLogNotice.EXPORT_FAILED
    }

    fun finishExport(id: SettingsLogExportId, uri: Uri?, open: (Uri) -> OutputStream?) {
        if (_picker.value?.fileName != null) return
        resolvePicker(id) {
            if (uri == null) {
                if (discardExport(id)) null else SettingsLogNotice.EXPORT_FAILED
            } else {
                saveExport(id) { open(uri) }
            }
        }
    }

    private fun resolvePicker(id: SettingsLogExportId, finish: suspend () -> SettingsLogNotice?) {
        if (_picker.value?.id != id) return
        savedState.remove<Any>(PENDING_PICKER_KEY)
        _picker.value = null
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { completeExport(finish()) }
    }

    private suspend fun saveExport(id: SettingsLogExportId, open: () -> OutputStream?): SettingsLogNotice {
        val saved = withContext(io) { exports.save(id, open) }
        return if (saved) SettingsLogNotice.EXPORTED else SettingsLogNotice.EXPORT_FAILED
    }

    private suspend fun discardExport(id: SettingsLogExportId): Boolean =
        withContext(NonCancellable + io) { exports.discard(id) }

    private fun initialOperations(): SettingsLogOperations {
        if (_picker.value != null) return SettingsLogOperations(exporting = true)
        // 旧版本只保存布尔标记，升级后沿用失败提示，并允许重新发起导出。
        val obsolete = savedState.remove<Any>(PENDING_PICKER_KEY)
        return SettingsLogOperations(notice = SettingsLogNotice.EXPORT_FAILED.takeIf { obsolete != null })
    }

    private fun completeExport(notice: SettingsLogNotice?) {
        _operations.update { it.copy(exporting = false, notice = notice) }
    }

    private fun refreshRuntime() { requestedRefresh.update { it + 1 } }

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
