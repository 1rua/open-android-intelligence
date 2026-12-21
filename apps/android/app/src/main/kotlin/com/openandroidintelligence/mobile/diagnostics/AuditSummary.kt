package com.openandroidintelligence.mobile.diagnostics

import java.time.Instant
import java.time.format.DateTimeParseException

enum class AuditSummaryStatus {
    INTACT,
    LEGACY_UNCHAINED,
    BROKEN,
    UNREADABLE,
    /** 当前审计源没有可校验的持久化链。 */
    UNAVAILABLE,
}

enum class AuditSummarySource { PLATFORM, BUILT_IN, PLUGIN, UNKNOWN }

data class AuditEventSummary(
    val timestamp: Instant?,
    val source: AuditSummarySource,
    val action: String,
    val outcome: AuditOutcome,
)

/**
 * 同一份文件生成的安全记录与校验结果。
 * [verifiedRecords] 包括文件里已验证的过期记录和时间无效的记录。
 * [firstBrokenRecord] 从 1 开始，按非空文件行计数，包含保留锚点。
 */
data class AuditSummarySnapshot(
    val records: List<AuditEventSummary>,
    val status: AuditSummaryStatus,
    val verifiedRecords: Int,
    val firstBrokenRecord: Int?,
)

// 对应 APK 官方内置清单的精确 ID。分类仅供展示，不代表对插件身份的重新验签。
private val BUILT_IN_AUDIT_IDS = setOf(
    "org.openandroidintelligence.call-log",
    "org.openandroidintelligence.notifications",
    "org.openandroidintelligence.screen-capture",
    "org.openandroidintelligence.screen-control",
    "org.openandroidintelligence.screen-reader",
    "org.openandroidintelligence.sms",
)
private val PLUGIN_ID_PATTERN = Regex("[a-z][a-z0-9]*(\\.[a-z][a-z0-9-]*)+")

// 仅允许内核写入点和宿主能力仲裁已知的动作，包括可执行的固定设备与宿主原语。
private val SAFE_AUDIT_ACTIONS = setOf(
    "sms.send", "sms.query", "notifications.query", "call_log.query", "ui.tap", "ui.long_press",
    "ui.swipe", "ui.drag", "ui.scroll", "ui.global_action", "ui.input_text", "ui.launch_app",
    "ui.dump_tree", "ui.capture_som",
    "capability.policy.changed",
    "capability.policy.recovered",
    "capability.request.confirmed",
    "emergency.stop",
    "invoke",
    "kernel.call-log.read",
    "kernel.network.request",
    "kernel.notifications.read",
    "kernel.scheduler.cancel",
    "kernel.scheduler.read",
    "kernel.scheduler.set",
    "kernel.screen.capture",
    "kernel.screen.control",
    "kernel.screen.read",
    "kernel.sms.read",
    "kernel.sms.send",
    "kernel.store.delete",
    "kernel.store.keys",
    "kernel.store.read",
    "kernel.store.write",
)

internal fun AuditEvent.toSummary(): AuditEventSummary = AuditEventSummary(
    timestamp = try {
        Instant.parse(timestampUtc)
    } catch (_: DateTimeParseException) {
        null
    },
    source = when {
        pluginId == "phone" -> AuditSummarySource.BUILT_IN
        pluginId == "platform" -> AuditSummarySource.PLATFORM
        pluginId in BUILT_IN_AUDIT_IDS -> AuditSummarySource.BUILT_IN
        pluginId.length <= 128 && PLUGIN_ID_PATTERN.matches(pluginId) -> AuditSummarySource.PLUGIN
        else -> AuditSummarySource.UNKNOWN
    },
    action = action.takeIf(SAFE_AUDIT_ACTIONS::contains) ?: "unknown",
    outcome = outcome,
)

internal fun summarizeAuditFile(lines: List<String>, cutoff: Instant): AuditSummarySnapshot {
    val verification = AuditLineCodec.verify(lines)
    val records = lines.mapNotNull { line ->
        val event = when (val decoded = AuditLineCodec.decode(line)) {
            is AuditLineCodec.Decoded.Chained -> decoded.event
            is AuditLineCodec.Decoded.Legacy -> decoded.event
            else -> null
        }
        // 沿用持久化保留规则，过期或时间无法解析的记录仅参与链校验。
        event?.toSummary()?.takeIf { summary ->
            val timestamp = summary.timestamp
            timestamp != null && !timestamp.isBefore(cutoff)
        }
    }
    return AuditSummarySnapshot(
        records = records,
        status = when (verification.status) {
            AuditChainStatus.INTACT -> AuditSummaryStatus.INTACT
            AuditChainStatus.LEGACY_UNCHAINED -> AuditSummaryStatus.LEGACY_UNCHAINED
            AuditChainStatus.BROKEN -> AuditSummaryStatus.BROKEN
        },
        verifiedRecords = verification.verifiedRecords,
        firstBrokenRecord = verification.firstBrokenRecord,
    )
}
