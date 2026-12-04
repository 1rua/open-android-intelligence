package com.openandroidintelligence.mobile.settings.logs

import com.openandroidintelligence.kernel.AuditEventSummary
import com.openandroidintelligence.kernel.AuditOutcome
import com.openandroidintelligence.kernel.AuditSummarySnapshot
import com.openandroidintelligence.kernel.AuditSummarySource
import com.openandroidintelligence.kernel.AuditSummaryStatus
import com.openandroidintelligence.mobile.diagnostics.RuntimeCrashDetails
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogCode
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogProcess
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogRecord
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogSnapshot
import com.openandroidintelligence.mobile.diagnostics.RuntimeStackFrame
import com.openandroidintelligence.mobile.updates.InstalledAppBuild
import java.io.ByteArrayOutputStream
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLogDocumentTest {
    private val time = Instant.parse("2026-12-04T08:05:06Z")
    private val build = InstalledAppBuild("1.2.3-preview", 123, "1234abcd", "preview", "private.app.id", "full", "private-signature")
    private val appInfo = SettingsLogAppInfo.from(build, "某品牌\r\n手机", "Model\u202eX", "15", 35)

    @Test
    fun runtimeExportUsesCombinedFilterAndUtcHeaderWithoutTheKeyword() {
        val connection = entry(RuntimeLogLevel.WARN, RuntimeLogEvent.CONNECTION_FAILED)
        val warning = entry(RuntimeLogLevel.WARN, RuntimeLogEvent.RTC_DIAGNOSTIC, RuntimeLogCode.RTC_TEXT_DECODE_FAILED)
        val records = listOf(connection, warning, entry(RuntimeLogLevel.INFO, RuntimeLogEvent.CONNECTION_FAILED))
        val projection = RuntimeLogFilter(RuntimeLogLevel.WARN, "  fAiLeD  ").project(RuntimeLogSnapshot(records), emptyMap())
        assertEquals(listOf(connection, warning), projection.records)
        val document = SettingsLogDocument.freeze(projection, time, appInfo)
        val text = document.readText()

        assertEquals("oai-runtime-log-20261204-080506.txt", document.filename)
        assertTrue(text.contains("exported_at_utc=2026-12-04T08:05:06Z\n"))
        assertTrue(text.contains("level=WARN\nkeyword=APPLIED\nrecord_count=2\n"))
        assertTrue(text.contains("app_version=1.2.3-preview\napp_version_code=123\nbuild_channel=preview\ndistribution=full\ngit_commit=1234abcd\n"))
        assertTrue(text.contains("device_manufacturer=某品牌 手机\ndevice_model=Model X\nandroid_version=15\nandroid_api=35\n"))
        assertTrue(text.contains("WARN MAIN RTC_DIAGNOSTIC code=RTC_TEXT_DECODE_FAILED"))
        assertFalse(text.contains("fAiLeD"))
        assertFalse(text.contains("private.app.id"))
        assertFalse(text.contains("private-signature"))
        assertFalse(text.contains('\u202e'))
    }

    @Test
    fun keywordMatchesLocalizedLabelAndSafeStackAndFreezeCopiesFrameList() {
        val frames = mutableListOf(RuntimeStackFrame("com.example.Worker", "dispatch", 42))
        val crash = entry(RuntimeLogLevel.ERROR, RuntimeLogEvent.UNCAUGHT_EXCEPTION)
            .copy(crash = RuntimeCrashDetails("java.lang.IllegalStateException", frames))
        val snapshot = RuntimeLogSnapshot(listOf(crash, entry(RuntimeLogLevel.DEBUG, RuntimeLogEvent.SESSION_SWITCHED)))
        val labels = mapOf(RuntimeLogEvent.UNCAUGHT_EXCEPTION to "未捕获的异常")
        assertEquals(listOf(crash), RuntimeLogFilter(keyword = "未捕获").project(snapshot, labels).records)
        val projection = RuntimeLogFilter(keyword = "wOrKeR.dIsPaTcH:42").project(snapshot, labels)
        val document = SettingsLogDocument.freeze(projection, time, appInfo)
        frames.clear()
        val text = document.readText()
        assertTrue(text.contains("exception=java.lang.IllegalStateException\n    at com.example.Worker.dispatch:42\n"))
        assertFalse(text.contains("wOrKeR.dIsPaTcH:42"))
        assertFalse(text.contains("SESSION_SWITCHED"))
    }

    @Test
    fun auditExportFreezesTheVerificationAndRejectsForgedMetadataFields() {
        val records = mutableListOf(AuditEventSummary(null, AuditSummarySource.PLATFORM, "kernel.screen.read", AuditOutcome.DENIED))
        val snapshot = AuditSummarySnapshot(records, AuditSummaryStatus.BROKEN, 2, 4)
        val invalid = SettingsLogAppInfo.from(
            build.copy(commit = "private-token", channel = "x\nAuthorization: Bearer private-token"),
            "OEM", "Model\nrecord_count=999", "15", 35,
        )
        val document = SettingsLogDocument.freeze(SettingsLogPayload.Audit(snapshot), time, invalid)
        records.clear()
        val text = document.readText()

        assertEquals("oai-audit-log-20261204-080506.txt", document.filename)
        assertTrue(text.contains("build_channel=UNKNOWN\n"))
        assertTrue(text.contains("git_commit=UNKNOWN\n"))
        assertTrue(text.contains("device_model=UNKNOWN\n"))
        assertFalse(text.contains("private-token"))
        assertFalse(text.contains("record_count=999"))
        assertTrue(text.contains("level=ALL\nkeyword=NOT_APPLIED\nrecord_count=1\n"))
        assertTrue(text.contains("audit_chain_status=BROKEN\naudit_verified_records=2\naudit_first_broken_record=4\n"))
        assertTrue(text.contains("UNKNOWN PLATFORM kernel.screen.read DENIED\n"))
    }

    @Test
    fun exportKeepsVersionNamesAcceptedByTheBuildWithinTheLengthLimit() {
        listOf("preview.1", "Preview+rc-1", "v".repeat(64)).forEach { name ->
            assertTrue(exportWithVersion(name).lineSequence().any { it == "app_version=$name" })
        }
    }

    @Test
    fun exportRejectsVersionNamesThatCouldBreakTheHeaderOrExceedItsLimit() {
        listOf("", "preview_1", "preview.1\r\n", "preview.1\nrecord_count=999", "v".repeat(65)).forEach { name ->
            val text = exportWithVersion(name)
            assertTrue(text.contains("app_version=UNKNOWN\n"))
            assertFalse(text.contains("record_count=999"))
        }
    }

    private fun exportWithVersion(name: String): String {
        val info = SettingsLogAppInfo.from(build.copy(versionName = name), "OEM", "Device", "15", 35)
        val payload = SettingsLogPayload.Runtime(emptyList(), null, false, null)
        return SettingsLogDocument.freeze(payload, time, info).readText()
    }

    private fun entry(level: RuntimeLogLevel, event: RuntimeLogEvent, code: RuntimeLogCode? = null) =
        RuntimeLogRecord(time, level, event, RuntimeLogProcess.MAIN, code)

    private fun SettingsLogDocument.readText(): String {
        val bytes = ByteArrayOutputStream()
        assertTrue(saveTo { bytes })
        return bytes.toString(Charsets.UTF_8.name())
    }
}
