package com.openandroidintelligence.mobile.settings.logs

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.openandroidintelligence.mobile.diagnostics.AuditEventSummary
import com.openandroidintelligence.mobile.diagnostics.AuditOutcome
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySnapshot
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySource
import com.openandroidintelligence.mobile.diagnostics.AuditSummaryStatus
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogProcess
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogRecord
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogSnapshot
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsLogViewModelTest {
    @get:Rule val files = TemporaryFolder()

    private val now = Instant.parse("2026-12-04T10:00:00Z")
    // 使用非 ASCII 型号校验写回文件时保持 UTF-8 字节。
    private val appInfo = SettingsLogAppInfo.from(null, "OEM", "测试设备", "14", 34)
    private val uri = Uri.parse("content://example/log.txt")
    private val noBackup get() = File(files.root, "no-backup")

    @Test
    fun retainedNavigationModelWritesClickTimeSnapshotAfterCallbackIsRecreated() = withModelStore { modelStore ->
        val first = model(modelStore)
        val records = mutableListOf(AuditEventSummary(now, AuditSummarySource.PLATFORM, "invoke", AuditOutcome.DENIED))
        val snapshot = AuditSummarySnapshot(records, AuditSummaryStatus.INTACT, 1, null)
        val id = prepare(first, SettingsLogPayload.Audit(snapshot))
        val original = TestPickerRegistry()
        val registration = registerSettingsLogPicker(original, first, id, ::unexpectedOutput)
        val launched = original.launches.single()
        assertEquals("oai-audit-log-20261204-100000.txt", launched.intent.getStringExtra(Intent.EXTRA_TITLE))
        val registryState = original.saveState()
        registration.unregister()
        records.clear()

        val retained = model(modelStore)
        assertSame(first, retained)
        val reattached = TestPickerRegistry().also { it.onRestoreInstanceState(registryState) }
        val output = ByteArrayOutputStream()
        val second = registerSettingsLogPicker(reattached, retained, id) { output }
        assertTrue(reattached.launches.isEmpty())
        reattached.reply(launched.requestCode, uri)
        drainUi()
        assertTrue(output.toString(Charsets.UTF_8.name()).contains("PLATFORM invoke DENIED"))
        assertFinished(retained, SettingsLogNotice.EXPORTED)
        second.unregister()
    }

    @Test
    fun rebuiltRegistryAndModelWriteExactlyTheClickTimeSnapshotBytes() {
        val keyword = "fixture-private-keyword"
        val filter = RuntimeLogFilter(RuntimeLogLevel.WARN, keyword)
        val saved = stageForRecreation(runtimePayload(filter)) { it.updateFilter(filter) }
        val expected = expectedRuntimeDocument().toByteArray(Charsets.UTF_8)
        assertArrayEquals(expected, stagedFiles().single().readBytes())
        assertEquals(listOf(saved.id.value), saved.state.values.toList())
        assertFalse(expected.decodeToString().contains(keyword))

        withModelStore { recreatedStore ->
            val handle = SavedStateHandle(saved.state)
            val recreated = model(recreatedStore, handle)
            val registry = saved.restoreRegistry()
            // 系统可能先交付结果，再由重建后的页面注册回调。
            registry.reply(saved.requestCode, uri)
            val destination = File(files.root, "saved.txt")
            val registration = registerSettingsLogPicker(registry, recreated, pending(recreated)) { target ->
                assertEquals(uri, target)
                assertTrue(handle.keys().isEmpty())
                destination.outputStream()
            }
            drainUi()
            assertTrue(registry.launches.isEmpty())
            assertEquals(RuntimeLogFilter(), recreated.filter.value)
            assertArrayEquals(expected, destination.readBytes())
            assertFinished(recreated, SettingsLogNotice.EXPORTED)
            registration.unregister()
        }
    }

    @Test
    fun restoredPickerCancellationClearsThePrivateSnapshotAndTheSavedId() {
        val saved = stageForRecreation()
        assertTrue(stagedFiles().single().length() > 0)
        withModelStore { store ->
            val state = SavedStateHandle(saved.state)
            val model = model(store, state)
            val registry = saved.restoreRegistry()
            val registration = registerSettingsLogPicker(registry, model, pending(model), ::unexpectedOutput)
            registry.reply(saved.requestCode, null)
            drainUi()
            assertTrue(state.keys().isEmpty())
            assertFinished(model, null)
            registration.unregister()
        }
    }

    @Test
    fun expiredRestoredSnapshotIsRemovedAndNeverOpensTheProvider() = unavailableRestoredSnapshot(::expireSnapshot)

    @Test
    fun missingRestoredSnapshotDoesNotOpenTheProviderAndShowsAFailure() = unavailableRestoredSnapshot {
        Files.delete(stagedFiles().single().toPath())
    }

    @Test
    fun lateRegistryResultDoesNotConsumeANewerRequest() = withModelStore { store ->
        val model = model(store)
        val registry = TestPickerRegistry()
        val old = prepare(model)
        val expired = registerSettingsLogPicker(registry, model, old, ::unexpectedOutput)
        val oldCode = registry.launches.single().requestCode
        expireSnapshot()
        model.onPageResumed()
        drainUi()
        assertFinished(model, SettingsLogNotice.EXPORT_FAILED)

        val fresh = prepare(model)
        val freshOutput = ByteArrayOutputStream()
        val current = registerSettingsLogPicker(registry, model, fresh) { freshOutput }
        val freshCode = registry.launches.last().requestCode
        assertNotEquals(oldCode, freshCode)
        registry.reply(oldCode, uri)
        drainUi()
        assertEquals(fresh, pending(model))
        assertEquals(0, freshOutput.size())
        assertEquals(1, stagedFiles().size)

        registry.reply(freshCode, uri)
        drainUi()
        assertTrue(freshOutput.size() > 0)
        assertFinished(model, SettingsLogNotice.EXPORTED)
        expired.unregister()
        current.unregister()
    }

    @Test
    fun pickerLaunchFailureClearsTheSnapshotAndAllowsRetry() = withModelStore { store ->
        val state = SavedStateHandle()
        val model = model(store, state)
        val id = prepare(model)
        val registry = TestPickerRegistry(ActivityNotFoundException("没有文件选择器"))
        val registration = registerSettingsLogPicker(registry, model, id, ::unexpectedOutput)
        drainUi()
        assertTrue(state.keys().isEmpty())
        assertFinished(model, SettingsLogNotice.EXPORT_FAILED)
        registration.unregister()

        val retry = prepare(model)
        assertNotEquals(id, retry)
        model.launchPicker(retry) { assertTrue(it.endsWith(".txt")) }
        model.finishExport(retry, null, ::unexpectedOutput)
        drainUi()
        assertFinished(model, null)
    }

    @Test
    fun providerOpenWriteAndCloseFailuresCleanUpAndNeverReportSuccess() = withModelStore { store ->
        val model = model(store)
        val providers: List<() -> OutputStream?> = listOf(
            { null },
            { throw SecurityException("测试提供方打开失败") },
            { WriteFailingStream() },
            { CloseFailingStream() },
        )
        providers.forEach { open ->
            val id = prepare(model)
            model.launchPicker(id) { assertTrue(it.endsWith(".txt")) }
            model.finishExport(id, uri) { open() }
            drainUi()
            assertFinished(model, SettingsLogNotice.EXPORT_FAILED)
        }
    }

    @Test
    fun legacyBooleanMarkerFailsCleanlyAndAllowsANewRequest() = withModelStore { store ->
        val state = SavedStateHandle(mapOf("settings.logs.pendingPicker" to true))
        val model = model(store, state)
        assertTrue(state.keys().isEmpty())
        assertFinished(model, SettingsLogNotice.EXPORT_FAILED)
        val id = prepare(model)
        model.launchPicker(id) { assertTrue(it.endsWith(".txt")) }
        model.finishExport(id, null, ::unexpectedOutput)
        drainUi()
        assertFinished(model, null)
    }

    private fun unavailableRestoredSnapshot(invalidate: () -> Unit) {
        val saved = stageForRecreation()
        invalidate()
        withModelStore { store ->
            val state = SavedStateHandle(saved.state)
            val model = model(store, state)
            val registry = saved.restoreRegistry()
            val registration = registerSettingsLogPicker(registry, model, pending(model), ::unexpectedOutput)
            registry.reply(saved.requestCode, uri)
            drainUi()
            assertTrue(state.keys().isEmpty())
            assertFinished(model, SettingsLogNotice.EXPORT_FAILED)
            registration.unregister()
        }
    }

    private fun assertFinished(model: SettingsLogViewModel, notice: SettingsLogNotice?) {
        assertNull(model.picker.value)
        assertFalse(model.operations.value.exporting)
        assertEquals(notice, model.operations.value.notice)
        assertTrue(stagedFiles().isEmpty())
    }

    private fun model(store: ViewModelStore, state: SavedStateHandle = SavedStateHandle()): SettingsLogViewModel =
        ViewModelProvider.create(
            store,
            viewModelFactory { initializer { SettingsLogViewModel(null, state, SettingsLogExportStore({ noBackup }), Dispatchers.Unconfined) } },
        )[SettingsLogViewModel::class]

    private fun prepare(model: SettingsLogViewModel, payload: SettingsLogPayload = emptyAudit()): SettingsLogExportId {
        model.beginExport(payload, now) { appInfo }
        drainUi()
        assertTrue(model.operations.value.exporting)
        return pending(model)
    }

    private fun pending(model: SettingsLogViewModel): SettingsLogExportId = checkNotNull(model.picker.value).id

    private fun stageForRecreation(
        payload: SettingsLogPayload = emptyAudit(),
        setFilter: (SettingsLogViewModel) -> Unit = {},
    ): SavedPicker = withModelStore { modelStore ->
        val state = SavedStateHandle()
        val first = model(modelStore, state)
        setFilter(first)
        val id = prepare(first, payload)
        val original = TestPickerRegistry()
        val registration = registerSettingsLogPicker(original, first, id, ::unexpectedOutput)
        val launched = original.launches.single()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launched.intent.action)
        assertEquals("text/plain", launched.intent.type)
        val saved = SavedPicker(id, state.keys().associateWith { state.get<Any>(it) }, original.saveState(), launched.requestCode)
        registration.unregister()
        saved
    }

    private fun runtimePayload(filter: RuntimeLogFilter): SettingsLogPayload.Runtime {
        val records = listOf(
            RuntimeLogRecord(now, RuntimeLogLevel.WARN, RuntimeLogEvent.CONNECTION_FAILED, RuntimeLogProcess.MAIN),
            RuntimeLogRecord(now, RuntimeLogLevel.INFO, RuntimeLogEvent.SESSION_SWITCHED, RuntimeLogProcess.MAIN),
        )
        return filter.project(RuntimeLogSnapshot(records), mapOf(RuntimeLogEvent.CONNECTION_FAILED to filter.keyword))
    }

    private fun expectedRuntimeDocument(): String = """
        log_type=runtime
        exported_at_utc=2026-12-04T10:00:00Z
        app_version=UNKNOWN
        app_version_code=UNKNOWN
        build_channel=UNKNOWN
        distribution=UNKNOWN
        git_commit=UNKNOWN
        device_manufacturer=OEM
        device_model=测试设备
        android_version=14
        android_api=34
        level=WARN
        keyword=APPLIED
        record_count=1

        2026-12-04T10:00:00Z WARN MAIN CONNECTION_FAILED
    """.trimIndent() + "\n"

    private fun emptyAudit() = SettingsLogPayload.Audit(AuditSummarySnapshot(emptyList(), AuditSummaryStatus.INTACT, 0, null))

    private fun expireSnapshot() {
        assertTrue(stagedFiles().single().setLastModified(System.currentTimeMillis() - 60 * 60 * 1000L))
    }

    private fun stagedFiles(): List<File> = noBackup.walkTopDown().filter(File::isFile).toList()

    private fun drainUi() = shadowOf(Looper.getMainLooper()).idle()

    private fun unexpectedOutput(uri: Uri): Nothing = error("不应打开输出文档：$uri")

    private fun <T> withModelStore(run: (ViewModelStore) -> T): T {
        val store = ViewModelStore()
        return try {
            run(store)
        } finally {
            store.clear()
        }
    }

    private data class SavedPicker(
        val id: SettingsLogExportId,
        val state: Map<String, Any?>,
        val registryState: Bundle,
        val requestCode: Int,
    ) {
        fun restoreRegistry() = TestPickerRegistry().also { it.onRestoreInstanceState(registryState) }
    }

    private class WriteFailingStream : OutputStream() {
        override fun write(value: Int) { throw IOException("测试提供方写入失败") }
    }

    private class CloseFailingStream : ByteArrayOutputStream() {
        override fun close() { throw IOException("测试提供方关闭失败") }
    }

    private class TestPickerRegistry(private val failure: ActivityNotFoundException? = null) : ActivityResultRegistry() {
        data class Launch(val requestCode: Int, val intent: Intent)

        val launches = mutableListOf<Launch>()

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            failure?.let { throw it }
            launches += Launch(requestCode, contract.createIntent(RuntimeEnvironment.getApplication(), input))
        }

        fun saveState(): Bundle = Bundle().also(::onSaveInstanceState)

        fun reply(requestCode: Int, uri: Uri?) {
            val code = if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
            assertTrue(dispatchResult(requestCode, code, uri?.let { Intent().setData(it) }))
        }
    }
}
