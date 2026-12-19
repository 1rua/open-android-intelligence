package com.openandroidintelligence.mobile.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.logging.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AuditOutcome { ALLOWED, DENIED, FAILED }

/** 内核使用的原始审计记录。面向用户的展示和导出使用 [AuditEventSummary]。 */
data class AuditEvent(
    val pluginId: String,
    val accountId: String,
    val pairingId: String,
    val action: String,
    val outcome: AuditOutcome,
    val correlationId: String,
    val timestampUtc: String,
)

interface AuditSink {
    fun write(event: AuditEvent)
}

interface ObservableAuditSink : AuditSink {
    val eventsFlow: StateFlow<List<AuditEvent>>

    fun events(): List<AuditEvent>
}

class InMemoryAuditSink : ObservableAuditSink {
    private val lock = Any()
    private val _events = MutableStateFlow<List<AuditEvent>>(emptyList())
    override val eventsFlow: StateFlow<List<AuditEvent>> = _events.asStateFlow()

    override fun write(event: AuditEvent) {
        synchronized(lock) {
            _events.value = _events.value + event
        }
    }

    override fun events(): List<AuditEvent> = eventsFlow.value
}

/**
 * Private, metadata-only, tamper-evident audit storage for the Android host.
 *
 * The sink stores encoded fields rather than rendered text so a future UI can
 * still render through [AndroidAuditStore]. Invalid lines are ignored during
 * recovery (a damaged audit file must not make the host fail to start), but they
 * are not forgiven by [verifyChain]: the file is append-only and every chained
 * record carries its predecessor's digest ([AuditLineCodec]), so editing or
 * removing a record is detectable instead of silently overwritten away — the
 * old implementation rewrote the whole file on every write, which made exactly
 * the tampering the settings page claims to resist undetectable.
 *
 * Records written by older builds (`v1`, no chain fields) stay readable, and
 * [verifyChain] reports them as unverifiable rather than pretending they are
 * protected.
 */
class PersistentAuditSink(
    private val file: File,
    private val clock: () -> Instant = { Instant.now() },
    private val retention: Duration = Duration.ofDays(30),
) : ObservableAuditSink {

    private class Recovered(val visibleEvents: List<AuditEvent>, val headHash: String)

    private val lock = Any()
    private var recovered: Recovered = load()
    private val _events = MutableStateFlow(recovered.visibleEvents)
    override val eventsFlow: StateFlow<List<AuditEvent>> = _events.asStateFlow()

    override fun write(event: AuditEvent) {
        synchronized(lock) {
            val cutoff = clock().minus(retention)
            purgeExpiredPrefix(cutoff)
            val line = AuditLineCodec.encodeChained(event, recovered.headHash)
            append(line)
            recovered = Recovered(
                visibleEvents = (recovered.visibleEvents + event).filterNot { isExpired(it, cutoff) },
                headHash = AuditLineCodec.hashOf(line) ?: recovered.headHash,
            )
            _events.value = recovered.visibleEvents
        }
    }

    override fun events(): List<AuditEvent> = eventsFlow.value

    internal fun readSummary(): AuditSummarySnapshot {
        val (lines, cutoff) = synchronized(lock) {
            val lines = readSnapshotLines()
                ?: return AuditSummarySnapshot(emptyList(), AuditSummaryStatus.UNREADABLE, 0, null)
            lines to clock().minus(retention)
        }
        // 文件行已在写锁内固定，后续解析和校验可在锁外共用这一份内容。
        return summarizeAuditFile(lines, cutoff)
    }

    private fun readSnapshotLines(): List<String>? = runCatching {
        Files.newInputStream(file.toPath()).bufferedReader(StandardCharsets.UTF_8).use { it.readLines() }
    }.getOrElse { failure ->
        when (failure) {
            is NoSuchFileException -> emptyList()
            is IOException, is SecurityException -> null
            else -> throw failure
        }
    }

    /**
     * Walks the file as it exists on disk right now — not the in-memory view —
     * so the answer reflects what an attacker with file access would find, not
     * what this process last wrote. A file that cannot be parsed is reported,
     * never silently passed off as intact.
     */
    fun verifyChain(): AuditChainVerification = synchronized(lock) {
        if (!file.isFile) {
            return AuditChainVerification(
                status = AuditChainStatus.INTACT,
                verifiedRecords = 0,
                legacyRecords = 0,
                unreadableRecords = 0,
                firstBrokenRecord = null,
                reason = null,
                headHash = AuditLineCodec.GENESIS,
            )
        }
        runCatching { AuditLineCodec.verify(file.readLines(StandardCharsets.UTF_8)) }.getOrElse {
            AuditChainVerification(
                status = AuditChainStatus.BROKEN,
                verifiedRecords = 0,
                legacyRecords = 0,
                unreadableRecords = 0,
                firstBrokenRecord = 1,
                reason = "file-unreadable",
                headHash = null,
            )
        }
    }

    /**
     * Append-only: the record is added at the end of the existing file and
     * synced. Records are never rewritten or removed in place, so a digest once
     * written cannot be quietly re-anchored.
     */
    private fun append(line: String) {
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { output ->
            output.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
            output.fd.sync()
        }
    }

    private fun load(): Recovered {
        if (!file.isFile) return Recovered(emptyList(), AuditLineCodec.GENESIS)
        val cutoff = clock().minus(retention)
        val lines = retainedLines(cutoff)
        var head = AuditLineCodec.GENESIS
        val events = mutableListOf<AuditEvent>()
        for (line in lines) {
            if (line.isBlank()) continue
            // 无法解析的行不进入内存视图（旧规则：损坏的文件不能让宿主无法
            // 启动），但它在磁盘上原样保留，verifyChain 会如实报告断链。
            when (val decoded = AuditLineCodec.decode(line)) {
                is AuditLineCodec.Decoded.RetentionAnchor -> head = decoded.headHash
                is AuditLineCodec.Decoded.Chained -> {
                    events += decoded.event
                    head = decoded.hash
                }

                is AuditLineCodec.Decoded.Legacy -> events += decoded.event

                AuditLineCodec.Decoded.Unreadable -> Unit
            }
        }
        return Recovered(events.filterNot { isExpired(it, cutoff) }, head)
    }

    private fun retainedLines(cutoff: Instant): List<String> = try {
        purgeExpiredPrefix(cutoff)
    } catch (failure: IOException) {
        Logger.getLogger("PhoneAudit").warning("AUDIT_RETENTION_FAILED:" + failure.javaClass.simpleName)
        try {
            file.readLines(StandardCharsets.UTF_8)
        } catch (readFailure: IOException) {
            Logger.getLogger("PhoneAudit").warning("AUDIT_READ_FAILED:" + readFailure.javaClass.simpleName)
            emptyList()
        }
    }

    /** 保留历史记录的原始摘要，校验失败时不重写。 */
    private fun purgeExpiredPrefix(cutoff: Instant): List<String> {
        val lines = originalLines()
        if (!AuditLineCodec.verify(lines).isIntact) return lines
        var removed = 0
        var head = AuditLineCodec.GENESIS
        for (line in lines) {
            when (val decoded = AuditLineCodec.decode(line)) {
                is AuditLineCodec.Decoded.RetentionAnchor -> { head = decoded.headHash; removed++ }
                is AuditLineCodec.Decoded.Chained -> {
                    if (!isExpired(decoded.event, cutoff)) break
                    head = decoded.hash
                    removed++
                }
                else -> break
            }
        }
        val anchorCount = retainedAnchorCount(lines)
        if (removed <= anchorCount) return lines
        val retained = listOf(AuditLineCodec.retentionAnchor(head)) + lines.drop(removed)
        writeRetained(retained)
        return retained
    }

    private fun originalLines() =
        if (file.isFile) file.readLines(StandardCharsets.UTF_8).filter(String::isNotBlank) else emptyList()

    private fun retainedAnchorCount(lines: List<String>) =
        if (lines.firstOrNull()?.startsWith("v3-anchor|") == true) 1 else 0

    private fun writeRetained(retained: List<String>) {
        val parent = checkNotNull(file.absoluteFile.parentFile)
        val temporary = File.createTempFile("audit-retention-", ".tmp", parent)
        try {
            FileOutputStream(temporary).use { output ->
                output.write((retained.joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8))
                output.fd.sync()
            }
            java.nio.file.Files.move(temporary.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            com.openandroidintelligence.encrypted.store.DirectoryDurability.sync(parent)
        } finally {
            temporary.delete()
        }
    }

    private fun isExpired(event: AuditEvent, cutoff: Instant): Boolean = try {
        Instant.parse(event.timestampUtc).isBefore(cutoff)
    } catch (failure: DateTimeParseException) {
        Logger.getLogger("PhoneAudit").fine("AUDIT_TIMESTAMP_INVALID:" + failure.errorIndex)
        true
    }
}

/** 平台内核的审计入口。记录保存授权链关联字段，展示使用安全摘要。 */
class AndroidAuditStore(
    private val sink: AuditSink = InMemoryAuditSink(),
    private val clock: () -> Instant = { Instant.now() },
) {
    companion object {
        private val ACTION_PATTERN = Regex("^[a-z][a-z0-9_]*(?:\\.[a-z0-9_-]+)*$")
        private const val MAX_ACTION_LENGTH = 64
        private const val REDACTED = "redacted"

        /**
         * Protocol timestamps must keep their milliseconds: `ISO_INSTANT`
         * silently drops the fraction when it is zero, producing a preimage the
         * Gateway cannot reproduce.
         */
        private val TIMESTAMP: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'")
                .withZone(ZoneOffset.UTC)
    }

    fun record(
        pluginId: String,
        accountId: String,
        pairingId: String,
        action: String,
        outcome: AuditOutcome,
        correlationId: String,
    ): AuditEvent {
        val event = AuditEvent(
            pluginId = sanitiseToken(pluginId),
            accountId = sanitiseToken(accountId),
            pairingId = sanitiseToken(pairingId),
            action = sanitiseAction(action),
            outcome = outcome,
            correlationId = sanitiseToken(correlationId),
            timestampUtc = TIMESTAMP.format(clock()),
        )
        sink.write(event)
        return event
    }

    /** 同步读取安全摘要，调用者负责在后台调度磁盘 IO。 */
    fun readSummary(): AuditSummarySnapshot = if (sink is PersistentAuditSink) {
        sink.readSummary()
    } else {
        AuditSummarySnapshot(
            records = (sink as? ObservableAuditSink)?.events()?.map(AuditEvent::toSummary).orEmpty(),
            status = AuditSummaryStatus.UNAVAILABLE,
            verifiedRecords = 0,
            firstBrokenRecord = null,
        )
    }

    fun render(event: AuditEvent): String {
        val summary = event.toSummary()
        return "ts=${summary.timestamp ?: "unknown"} source=${summary.source.name} " +
            "action=${summary.action} outcome=${summary.outcome.name}"
    }

    private fun sanitiseAction(action: String): String =
        if (action.length <= MAX_ACTION_LENGTH && ACTION_PATTERN.matches(action)) action else REDACTED

    private fun sanitiseToken(value: String): String =
        if (value.isEmpty() || value.length > 128 || value.any { it == ' ' || it == '\n' || it == '\r' }) {
            REDACTED
        } else {
            value
        }
}
