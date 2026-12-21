package com.openandroidintelligence.mobile.settings.logs

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavBackStackEntry
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySnapshot
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogStore
import java.io.OutputStream
import java.time.Instant
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun SettingsLogRoute(
    entry: NavBackStackEntry,
    store: RuntimeLogStore?,
    auditSummary: StateFlow<AuditSummarySnapshot?>,
    presentation: SettingsPresentation,
    onBack: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val factory = remember(store, appContext) {
        viewModelFactory {
            initializer {
                SettingsLogViewModel(store, createSavedStateHandle(), SettingsLogExportStore({ appContext.noBackupFilesDir }))
            }
        }
    }
    val model: SettingsLogViewModel = viewModel(viewModelStoreOwner = entry, factory = factory)
    var tab by rememberSaveable { mutableStateOf(SettingsLogTab.RUNTIME) }
    val page = collectLogPage(model, auditSummary, tab)
    SettingsLogFilePicker(model) { appContext.contentResolver.openOutputStream(it, "wt") }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME, onEvent = model::onPageResumed)
    SettingsLogScreen(
        page = page,
        presentation = presentation,
        onBack = onBack,
        onTabSelected = { tab = it },
        onFilterChanged = model::updateFilter,
        onClear = model::clearRuntime,
        onExport = { payload -> model.beginExport(payload, Instant.now()) { SettingsLogAppInfo.read(appContext) } },
    )
}

@Composable
private fun SettingsLogFilePicker(model: SettingsLogViewModel, open: (Uri) -> OutputStream?) {
    val request by model.picker.collectAsStateWithLifecycle()
    val id = request?.id ?: return
    val registry = LocalActivityResultRegistryOwner.current?.activityResultRegistry
    DisposableEffect(registry, model, id) {
        val launcher = if (registry == null) {
            model.filePickerFailed(id)
            null
        } else {
            registerSettingsLogPicker(registry, model, id, open)
        }
        onDispose { launcher?.unregister() }
    }
}

// 每次请求使用独立的注册键，进程重建后仍绑定原回调，迟到的结果也只能指向原快照。
internal fun registerSettingsLogPicker(
    registry: ActivityResultRegistry,
    model: SettingsLogViewModel,
    id: SettingsLogExportId,
    open: (Uri) -> OutputStream?,
): ActivityResultLauncher<String> {
    val launcher = registry.register("settings.logs.export.${id.value}", ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        model.finishExport(id, uri, open)
    }
    model.launchPicker(id) { launcher.launch(it) }
    return launcher
}

@Composable
private fun collectLogPage(
    model: SettingsLogViewModel,
    auditSummary: StateFlow<AuditSummarySnapshot?>,
    tab: SettingsLogTab,
): SettingsLogPageState {
    val runtime by model.runtime.collectAsStateWithLifecycle()
    val filter by model.filter.collectAsStateWithLifecycle()
    val operations by model.operations.collectAsStateWithLifecycle()
    val labels = runtimeEventLabels()
    val visibleRuntime = remember(runtime, filter, labels) { runtime?.let { filter.project(it, labels) } }
    val audit = if (tab == SettingsLogTab.AUDIT) auditSummary.collectAsStateWithLifecycle().value else null
    return SettingsLogPageState(tab, model.runtimeAvailable, visibleRuntime, audit, filter, operations)
}
