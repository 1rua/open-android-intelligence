package com.openandroidintelligence.mobile.settings.logs

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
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
import com.openandroidintelligence.kernel.AuditSummarySnapshot
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogStore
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
    val factory = remember(store) { viewModelFactory { initializer { SettingsLogViewModel(store, createSavedStateHandle()) } } }
    val model: SettingsLogViewModel = viewModel(viewModelStoreOwner = entry, factory = factory)
    var tab by rememberSaveable { mutableStateOf(SettingsLogTab.RUNTIME) }
    val page = collectLogPage(model, auditSummary, tab)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME, onEvent = model::refreshRuntime)
    val createDocument = remember { ActivityResultContracts.CreateDocument("text/plain") }
    val picker = rememberLauncherForActivityResult(createDocument) { uri ->
        model.finishExport(uri) { target -> appContext.contentResolver.openOutputStream(target, "wt") }
    }
    SettingsLogScreen(
        page = page,
        presentation = presentation,
        onBack = onBack,
        onTabSelected = { tab = it },
        onFilterChanged = model::updateFilter,
        onClear = model::clearRuntime,
        onExport = { payload ->
            val fileName = model.beginExport(payload, Instant.now(), SettingsLogAppInfo.read(appContext))
            if (fileName != null) launchLogPicker(fileName, { picker.launch(it) }, model::filePickerFailed)
        },
    )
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

// 文件选择器无法打开时解除等待并展示固定提示。
private fun launchLogPicker(fileName: String, launch: (String) -> Unit, onFailure: () -> Unit) {
    runCatching { launch(fileName) }.getOrElse { failure ->
        when (failure) {
            is ActivityNotFoundException, is SecurityException -> onFailure()
            else -> throw failure
        }
    }
}
