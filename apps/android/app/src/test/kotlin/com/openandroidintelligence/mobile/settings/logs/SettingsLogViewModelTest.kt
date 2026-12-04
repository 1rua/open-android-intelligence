package com.openandroidintelligence.mobile.settings.logs

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.openandroidintelligence.kernel.AuditEventSummary
import com.openandroidintelligence.kernel.AuditOutcome
import com.openandroidintelligence.kernel.AuditSummarySnapshot
import com.openandroidintelligence.kernel.AuditSummarySource
import com.openandroidintelligence.kernel.AuditSummaryStatus
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsLogViewModelTest {
    private val now = Instant.parse("2026-12-04T10:00:00Z")
    private val appInfo = SettingsLogAppInfo.from(null, "OEM", "Device", "14", 34)
    private val uri = Uri.parse("content://example/log.txt")

    @Test
    fun retainedNavigationModelWritesClickTimeSnapshotAfterCallbackIsRecreated() = withModelStore { modelStore ->
        val first = model(modelStore)
        val records = mutableListOf(AuditEventSummary(now, AuditSummarySource.PLATFORM, "invoke", AuditOutcome.DENIED))
        val snapshot = AuditSummarySnapshot(records, AuditSummaryStatus.INTACT, 1, null)
        assertEquals("oai-audit-log-20261204-100000.txt", first.beginExport(SettingsLogPayload.Audit(snapshot), now, appInfo))
        assertTrue(first.operations.value.exporting)
        records.clear()
        val recreated = model(modelStore)
        assertSame(first, recreated)
        assertNull(recreated.beginExport(emptyAudit(), now.plusSeconds(1), appInfo))
        val output = ByteArrayOutputStream()
        recreated.finishExport(uri) { target ->
            assertEquals(uri, target)
            output
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(output.toString(Charsets.UTF_8.name()).contains("PLATFORM invoke DENIED"))
        assertEquals(SettingsLogNotice.EXPORTED, recreated.operations.value.notice)
        assertFalse(recreated.operations.value.exporting)
    }

    @Test
    fun cancelDoesNotOpenAStreamAndLateResultCannotConsumeCancelledSnapshot() = withModelStore { modelStore ->
        val model = model(modelStore)
        model.beginExport(emptyAudit(), now, appInfo)
        var opens = 0
        model.finishExport(null) { opens++; ByteArrayOutputStream() }
        model.finishExport(uri) { opens++; ByteArrayOutputStream() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, opens)
        assertNull(model.operations.value.notice)
        assertFalse(model.operations.value.exporting)
    }

    @Test
    fun restoredPickerWithUriReportsFailureAndAllowsAFreshExport() = withModelStore { store ->
        val state = stateAfterOpeningPicker()
        val model = model(store, state)
        assertTrue(model.operations.value.exporting)
        assertEquals(RuntimeLogFilter(), model.filter.value)
        assertNull(model.beginExport(emptyAudit(), now, appInfo))

        var opened: Uri? = null
        val output = ByteArrayOutputStream()
        val open: (Uri) -> ByteArrayOutputStream = { target -> opened = target; output }
        model.finishExport(uri, open)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(opened)
        assertEquals(0, output.size())
        assertEquals(SettingsLogNotice.EXPORT_FAILED, model.operations.value.notice)
        assertFalse(model.operations.value.exporting)
        assertTrue(state.keys().isEmpty())

        val newFile = Uri.parse("content://example/retry.txt")
        assertEquals("oai-audit-log-20261204-100001.txt", model.beginExport(emptyAudit(), now.plusSeconds(1), appInfo))
        model.finishExport(newFile, open)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(newFile, opened)
        assertTrue(output.toString(Charsets.UTF_8.name()).contains("record_count=0\n"))
        assertEquals(SettingsLogNotice.EXPORTED, model.operations.value.notice)
    }

    @Test
    fun restoredPickerCancellationClearsPendingStateWithoutNotice() = withModelStore { store ->
        val state = stateAfterOpeningPicker()
        val model = model(store, state)
        assertTrue(model.operations.value.exporting)
        model.finishExport(null) { error("取消文件选择时不应打开输出流") }
        assertTrue(state.keys().isEmpty())
        assertFalse(model.operations.value.exporting)
        assertNull(model.operations.value.notice)
    }

    @Test
    fun writingDoesNotPersistPickerPendingOrRestoreABusyPage() = withModelStore { store ->
        val state = SavedStateHandle()
        val model = model(store, state)
        model.beginExport(emptyAudit(), now, appInfo)
        model.finishExport(uri) {
            assertTrue(model.operations.value.exporting)
            assertTrue(state.keys().isEmpty())
            withModelStore { recreatedStore ->
                val recreated = model(recreatedStore, SavedStateHandle(savedValues(state)))
                assertFalse(recreated.operations.value.exporting)
            }
            ByteArrayOutputStream()
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SettingsLogNotice.EXPORTED, model.operations.value.notice)
    }

    @Test
    fun nullStreamAndCloseFailureAllowRetryAndNeverReportSuccess() = withModelStore { modelStore ->
        val model = model(modelStore)
        model.beginExport(emptyAudit(), now, appInfo)
        model.finishExport(uri) { null }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SettingsLogNotice.EXPORT_FAILED, model.operations.value.notice)
        assertFalse(model.operations.value.exporting)

        assertEquals("oai-audit-log-20261204-100000.txt", model.beginExport(emptyAudit(), now, appInfo))
        model.finishExport(uri) {
            object : ByteArrayOutputStream() {
                override fun close() { throw IOException("private provider error") }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SettingsLogNotice.EXPORT_FAILED, model.operations.value.notice)
        assertFalse(model.operations.value.exporting)
    }

    private fun emptyAudit() = SettingsLogPayload.Audit(AuditSummarySnapshot(emptyList(), AuditSummaryStatus.INTACT, 0, null))

    private fun model(store: ViewModelStore, state: SavedStateHandle = SavedStateHandle()): SettingsLogViewModel = ViewModelProvider.create(
        store, viewModelFactory { initializer { SettingsLogViewModel(null, state, Dispatchers.Unconfined) } },
    )[SettingsLogViewModel::class]

    private fun stateAfterOpeningPicker(): SavedStateHandle {
        val state = SavedStateHandle()
        withModelStore { store ->
            val model = model(store, state)
            model.updateFilter(RuntimeLogFilter(keyword = "fixture-private-keyword"))
            model.beginExport(emptyAudit(), now, appInfo)
        }
        val saved = savedValues(state)
        assertEquals(listOf(true), saved.values.toList())
        return SavedStateHandle(saved)
    }

    private fun savedValues(state: SavedStateHandle): Map<String, Any?> =
        state.keys().associateWith { state.get<Any?>(it) }

    private fun withModelStore(run: (ViewModelStore) -> Unit) {
        val store = ViewModelStore()
        try {
            run(store)
        } finally {
            store.clear()
        }
    }
}
