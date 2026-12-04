package com.openandroidintelligence.mobile.settings.logs

import com.openandroidintelligence.kernel.AuditSummarySnapshot
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogIssue
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogRecord
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val fileTimestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC)

// 文档只接收当前列表使用的安全记录，关键词原文不属于导出数据。
internal sealed interface SettingsLogPayload {
    data class Runtime(
        val records: List<RuntimeLogRecord>,
        val minimumLevel: RuntimeLogLevel?,
        val keywordApplied: Boolean,
        val issue: RuntimeLogIssue?,
    ) : SettingsLogPayload

    data class Audit(val snapshot: AuditSummarySnapshot) : SettingsLogPayload
}

internal class SettingsLogDocument private constructor(
    private val payload: SettingsLogPayload,
    private val exportedAt: Instant,
    private val appInfo: SettingsLogAppInfo,
) {
    private val type = when (payload) {
        is SettingsLogPayload.Runtime -> "runtime"
        is SettingsLogPayload.Audit -> "audit"
    }
    val filename = "oai-$type-log-${fileTimestamp.format(exportedAt)}.txt"

    // 打开、写入或关闭失败都由界面映射为固定提示，避免附带文档路径等异常细节。
    fun saveTo(open: () -> OutputStream?): Boolean = runCatching {
        val output = open() ?: return false
        output.bufferedWriter(Charsets.UTF_8).use(::writeTo)
        true
    }.getOrElse { failure ->
        when (failure) {
            is IOException, is SecurityException, is IllegalArgumentException -> false
            else -> throw failure
        }
    }

    private fun writeTo(writer: Appendable) {
        writer.header("log_type", type)
        writer.header("exported_at_utc", exportedAt)
        appInfo.fields.forEach { (key, value) -> writer.header(key, value) }
        when (payload) {
            is SettingsLogPayload.Runtime -> writer.writeRuntime(payload)
            is SettingsLogPayload.Audit -> writer.writeAudit(payload.snapshot)
        }
    }

    companion object {
        fun freeze(payload: SettingsLogPayload, exportedAt: Instant, appInfo: SettingsLogAppInfo): SettingsLogDocument {
            val frozen = when (payload) {
                is SettingsLogPayload.Runtime -> payload.copy(records = payload.records.map { record ->
                    record.copy(crash = record.crash?.let { it.copy(frames = it.frames.toList()) })
                })
                is SettingsLogPayload.Audit -> payload.copy(snapshot = payload.snapshot.copy(records = payload.snapshot.records.toList()))
            }
            return SettingsLogDocument(frozen, exportedAt, appInfo)
        }
    }
}

private fun Appendable.header(key: String, value: Any) { appendLine("$key=$value") }

private fun Appendable.filters(level: RuntimeLogLevel?, keywordApplied: Boolean) {
    header("level", level?.name ?: "ALL")
    header("keyword", if (keywordApplied) "APPLIED" else "NOT_APPLIED")
}

private fun Appendable.writeRuntime(payload: SettingsLogPayload.Runtime) {
    filters(payload.minimumLevel, payload.keywordApplied)
    header("record_count", payload.records.size)
    payload.issue?.let { header("runtime_storage_issue", it.name) }
    appendLine()
    payload.records.forEach { record ->
        append("${record.timestamp} ${record.level.name} ${record.process.name} ${record.event.name}")
        record.code?.let { append(" code=${it.name}") }
        appendLine()
        record.crash?.let { crash ->
            appendLine("    exception=${crash.exceptionClass}")
            crash.frames.forEach { frame -> appendLine("    at ${formatLogFrame(frame)}") }
        }
    }
}

private fun Appendable.writeAudit(snapshot: AuditSummarySnapshot) {
    filters(level = null, keywordApplied = false)
    header("record_count", snapshot.records.size)
    header("audit_chain_status", snapshot.status.name)
    header("audit_verified_records", snapshot.verifiedRecords)
    snapshot.firstBrokenRecord?.let { header("audit_first_broken_record", it) }
    appendLine()
    snapshot.records.forEach { record ->
        val time = record.timestamp?.toString() ?: "UNKNOWN"
        appendLine("$time ${record.source.name} ${record.action} ${record.outcome.name}")
    }
}
