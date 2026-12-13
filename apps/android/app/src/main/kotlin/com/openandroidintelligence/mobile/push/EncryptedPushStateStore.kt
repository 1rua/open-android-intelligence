package com.openandroidintelligence.mobile.push

import android.content.Context
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.kernel.SmsScopeMode
import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.AndroidKeystoreOutboxKeyProvider
import com.openandroidintelligence.encrypted.store.EncryptedBlobCorrupted
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.FileEncryptedOutboxPersistence
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.SecretKey
import kotlinx.coroutines.CancellationException

class PushStateUnavailable(cause: Throwable? = null) : IllegalStateException("PUSH_STATE_UNAVAILABLE", cause)
class PushStateWriterConflict : IllegalStateException("PUSH_STATE_WRITER_CONFLICT")

/** Reuses the existing AES-256-GCM envelope and fsync/rename ciphertext persistence. */
class EncryptedPushStateStore(
    private val installationId: String,
    persistence: EncryptedOutboxPersistence,
    key: SecretKey,
) {
    private val blob = AesGcmEncryptedBlobStore(persistence, key)
    private val lock = locks.computeIfAbsent(installationId) { Any() }

    init { require(installationId.isNotBlank() && installationId.length <= 512) }

    internal fun load(): PushStoredState = synchronized(lock) {
        try {
            val bytes = blob.readPlaintext() ?: return@synchronized PushStoredState(installationId)
            try {
                val state = PushStateCodec.decode(bytes)
                check(state.installationId == installationId)
                if (PushStateCodec.isLegacy(bytes)) migrate(bytes, state) else state
            } finally { bytes.fill(0) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            throw PushStateUnavailable(failure)
        } catch (failure: IllegalStateException) {
            throw PushStateUnavailable(failure)
        } catch (failure: IllegalArgumentException) {
            throw PushStateUnavailable(failure)
        } catch (failure: NoSuchElementException) {
            throw PushStateUnavailable(failure)
        } catch (failure: SecurityException) {
            throw PushStateUnavailable(failure)
        }
    }

    /** 完整校验安装归属和旧格式后才原子替换。写入结果无法验证时保持关闭。 */
    private fun migrate(previous: ByteArray, state: PushStoredState): PushStoredState {
        check(persistedMatches(previous) == true)
        val committed = write(state.revision, state, previous).getOrThrow()
        val expected = PushStateCodec.encode(committed)
        try {
            check(persistedMatches(expected) == true)
            return committed
        } finally {
            expected.fill(0)
        }
    }

    internal fun save(expectedRevision: Long, next: PushStoredState): PushStoredState = synchronized(lock) {
        if (load().revision != expectedRevision) throw PushStateWriterConflict()
        write(expectedRevision, next).getOrThrow()
    }

    /** 仅当设置写入明确未提交时返回失败结果。无法验证的结果与写入冲突直接抛出。 */
    internal fun saveConfiguration(previous: PushStoredState, next: PushStoredState): Result<PushStoredState> = synchronized(lock) {
        val expected = PushStateCodec.encode(previous)
        try {
            val matches = persistedMatches(expected)
            if (matches == false || (matches == null && previous != PushStoredState(installationId))) {
                throw PushStateWriterConflict()
            }
            write(previous.revision, next, expected.takeIf { matches == true })
        } finally { expected.fill(0) }
    }

    private fun persistedMatches(expected: ByteArray): Boolean? {
        val bytes = readAuthenticatedBytes() ?: return null
        // 比较完整的持久状态，包括依赖写盘顺序的派发进度和展示名称。
        return try { bytes.contentEquals(expected) } finally { bytes.fill(0) }
    }

    private fun readAuthenticatedBytes(): ByteArray? = try {
        blob.readPlaintext()
    } catch (failure: IOException) {
        throw PushStateUnavailable(failure)
    } catch (failure: EncryptedBlobCorrupted) {
        throw PushStateUnavailable(failure)
    } catch (failure: SecurityException) {
        throw PushStateUnavailable(failure)
    }

    private fun persist(bytes: ByteArray, verifiedPrevious: ByteArray?): Result<Unit> = try {
        Result.success(blob.writePlaintext(bytes))
    } catch (failure: IOException) {
        failWrite(verifiedPrevious, failure)
    } catch (failure: IllegalStateException) {
        // 文件适配器用 IllegalStateException 报告原子替换失败，取消和加密错误仍封闭。
        if (failure is CancellationException || failure is EncryptedBlobCorrupted) throw failure
        failWrite(verifiedPrevious, failure)
    }

    private fun failWrite(verifiedPrevious: ByteArray?, failure: Exception): Result<Unit> {
        if (verifiedPrevious == null) throw failure
        val unchanged = try {
            persistedMatches(verifiedPrevious) == true
        } catch (unavailable: PushStateUnavailable) {
            failure.addSuppressed(unavailable)
            throw failure
        }
        if (!unchanged) throw failure
        return Result.failure(failure)
    }

    private fun write(expectedRevision: Long, next: PushStoredState, verifiedPrevious: ByteArray? = null): Result<PushStoredState> {
        check(next.installationId == installationId && expectedRevision < Long.MAX_VALUE)
        val committed = next.copy(revision = expectedRevision + 1)
        val bytes = PushStateCodec.encode(committed)
        try {
            check(bytes.size <= MAX_PUSH_STATE_BYTES) { "PUSH_STATE_CAPACITY_EXCEEDED" }
            return persist(bytes, verifiedPrevious).map { committed }
        } finally { bytes.fill(0) }
    }

    companion object {
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

        /** One runtime per installation; existing unreadable data never triggers a replacement key. */
        fun fromContext(context: Context, installationId: String): EncryptedPushStateStore {
            require(installationId.isNotBlank() && installationId.length <= 512)
            val location = pushStateLocation(context.noBackupFilesDir, installationId)
            // 加密路径与密钥均属于本机安装，目标目录变化不影响它们。
            val file = location.file
            val alias = location.keyAlias
            if (file.isFile) {
                val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (!keys.containsAlias(alias)) throw PushStateUnavailable()
            }
            return EncryptedPushStateStore(
                installationId,
                FileEncryptedOutboxPersistence(file),
                AndroidKeystoreOutboxKeyProvider(alias).getOrCreate(),
            )
        }
    }
}

/** 格式 8 只保存直发队列。格式 7 必须完整验证后才能迁移。 */
internal object PushStateCodec {
    private const val VERSION = 8
    private const val LEGACY = 7

    fun isLegacy(bytes: ByteArray) = java.nio.ByteBuffer.wrap(bytes).int == LEGACY

    fun encode(state: PushStoredState): ByteArray = encodeBytes {
        writeInt(VERSION)
        text(state.installationId)
        writeLong(state.revision)
        writeLong(state.observedAtEpochMs)
        config(state.configuration)
        writeLong(state.expiredEvents)
        writeLong(state.revokedDeliveries)
        writeLong(state.capacityRejections)
        writeInt(state.events.size)
        state.events.forEach { writeEvent(it) }
        writeBoolean(state.smsCursor != null)
        state.smsCursor?.let { writeLong(it.providerId); writeLong(it.receivedAtEpochMs) }
        writeInt(state.seen.size)
        state.seen.forEach { (id, expiry) -> text(id); writeLong(expiry) }
        writeInt(state.lastFailureByTarget.size)
        state.lastFailureByTarget.forEach { (identity, failure) ->
            text(identity)
            text(failure.eventId)
            text(failure.reason.name)
        }
        writeLong(state.authorizationGeneration)
    }

    private fun encodeBytes(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use(write)
        bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): PushStoredState {
        require(bytes.size <= MAX_PUSH_STATE_BYTES)
        return DataInputStream(ByteArrayInputStream(bytes)).use { input -> input.readState() }
    }

    private fun DataInputStream.readState(): PushStoredState {
        val version = readInt()
        check(version == VERSION || version == LEGACY)
        val installation = text(2_048)
        val revision = nonnegative()
        val observed = nonnegative()
        val configuration = config()
        val expired = nonnegative()
        val revoked = nonnegative()
        val capacity = nonnegative()
        val events = List(count(4_096)) { readEvent(version) }
        check(events.map { it.event.eventId }.distinct().size == events.size)
        val cursor = if (flag()) PushSmsCursor(readLong(), nonnegative()) else null
        val seen = linkedMapOf<String, Long>()
        repeat(count(MAX_PUSH_SEEN_EVENTS)) {
            check(seen.put(text(128), nonnegative()) == null)
        }
        val failures = if (version == LEGACY) {
            readLegacyTail()
            emptyMap()
        } else readFailures()
        val authorizationGeneration = nonnegative()
        check(available() == 0 && events.all { it.event.eventId in seen })
        // 保留原去重期限和游标。旧积压没有直发授权，整批退役。
        val pending = if (version == LEGACY) emptyList() else events
        return PushStoredState(installation, revision, observed, configuration, pending, seen, expired, revoked,
            capacity, cursor, failures, authorizationGeneration)
    }

    private fun DataInputStream.readFailures(): Map<String, PushFailure> = buildMap {
        repeat(count(MAX_PUSH_ENDPOINTS * 2)) {
            val identity = text(128)
            val failure = PushFailure(text(128), PushOutcome.valueOf(text(32)))
            check(failure.reason in setOf(PushOutcome.TOO_LARGE, PushOutcome.REJECTED))
            check(put(identity, failure) == null)
        }
    }

    private fun DataOutputStream.writeEvent(queued: QueuedPushEvent) {
        val event = queued.event
        text(event.eventId)
        writeInt(event.kind.ordinal)
        writeLong(event.capturedAtEpochMs)
        writeLong(event.expiresAtEpochMs)
        text(event.payloadJson)
        writeLong(queued.retentionDeadlineEpochMs)
        strings(queued.smsMatchedKeywords)
        writeInt(queued.targets.size)
        queued.targets.forEach { (target, dispatch) ->
            endpoint(target)
            text(dispatch.requestId)
            writeBoolean(dispatch.outcomeUnknown)
        }
    }

    private fun DataInputStream.readEvent(version: Int): QueuedPushEvent {
        val id = text(128)
        val kind = checkNotNull(PushKind.entries.getOrNull(readInt()))
        val captured = nonnegative()
        val expires = nonnegative()
        val payload = text(if (version == LEGACY) 65_536 else MAX_PUSH_EVENT_BYTES)
        val deadline = nonnegative()
        val proof = strings()
        check(expires >= captured && deadline <= expires)
        check(kind == PushKind.SMS || proof.isEmpty())
        check(proof.all { it.isNotBlank() && it.length <= MAX_SMS_PUSH_FILTER_ENTRY_LENGTH })
        val targets = linkedMapOf<PushEndpoint, PushDispatch>()
        repeat(count(MAX_PUSH_ENDPOINTS)) {
            val target = endpoint()
            check(target !in targets)
            targets[target] = if (version == LEGACY) {
                PushDispatch(optional().orEmpty(), true)
            } else {
                PushDispatch(text(128).also { check(it.isNotBlank()) }, flag())
            }
        }
        check(targets.isNotEmpty())
        return QueuedPushEvent(PushEvent(id, kind, captured, expires, payload), targets, deadline, proof)
    }

    /** 只读完整的旧尾部，遇到重复、非法身份、无效状态或截断必须拒绝迁移。 */
    private fun DataInputStream.readLegacyTail() {
        val routes = mutableSetOf<PushEndpoint>()
        var remaining = 131_072
        repeat(count(4_096)) {
            check(routes.add(endpoint()))
            val size = count(remaining)
            val ids = List(size) { text(128).also { check(it.isNotBlank()) } }
            check(size > 0 && ids.toSet().size == size)
            remaining -= size
        }
        val requests = mutableSetOf<String>()
        repeat(count(131_072)) {
            check(requests.add(text(128)))
            endpoint()
            text(128)
            text(128)
            nonnegative()
            flag()
            optional()
            check(text(32) in setOf("prepared", "dispatched", "accepted", "outcome_unknown", "not_sent"))
            check(readInt() in PushKind.entries.indices)
        }
        val targets = mutableSetOf<PushEndpoint>()
        repeat(count(MAX_PUSH_ENDPOINTS * 2)) {
            check(targets.add(endpoint()))
            check(Regex("[0-9a-f]{64}").matches(text(128)))
            check(Regex("sha256:[0-9a-f]{64}").matches(text(128)))
            flag()
        }
    }

    private fun DataOutputStream.config(value: PushConfiguration) {
        writeBoolean(value.notifications.enabled)
        strings(value.notifications.scope.packageIds)
        strings(value.notifications.scope.keywords)
        endpoints(value.notifications.endpoints)
        writeBoolean(value.sms.enabled)
        strings(value.sms.scope.senderAddresses)
        text(value.sms.scope.mode.name)
        strings(value.sms.scope.keywords)
        endpoints(value.sms.endpoints)
        writeInt(value.retentionHours)
        writeInt(value.maxEvents)
        writeInt(value.maxQueueBytes)
    }

    private fun DataInputStream.config(): PushConfiguration {
        val notifications = NotificationPushSettings(flag(), NotificationPushScope(nonBlankStrings(1_024), nonBlankStrings(MAX_PUSH_STATE_BYTES)), endpoints())
        val smsEnabled = flag()
        val senders = strings()
        val mode = SmsScopeMode.valueOf(text(64))
        val keywords = strings()
        val sms = SmsPushSettings(smsEnabled, SmsPushScope(senders, mode, keywords), endpoints())
        return PushConfiguration(notifications, sms, readInt(), readInt(), readInt())
    }

    private fun DataOutputStream.endpoint(value: PushEndpoint) {
        val target = value.remoteTarget
        // 沿用格式 7 的目标身份和名称布局。
        text(target.origin)
        text(target.accountId)
        text(target.identity)
        writeLong(0)
        writeBoolean(true)
        text(Json.canonical(target.encodeStored()))
    }

    private fun DataInputStream.endpoint(): PushEndpoint {
        val origin = text(1_024)
        val account = text(1_024)
        val id = text(1_024)
        check(readLong() == 0L && flag()) { "PUSH_REMOTE_TARGET_REQUIRED" }
        val target = RemotePushTarget.decode(Json.parse(text(16_384)))
        check(target.origin == origin && target.accountId == account && target.identity == id) { "PUSH_REMOTE_ENDPOINT_MISMATCH" }
        return target.endpoint()
    }

    private fun DataOutputStream.endpoints(value: Set<PushEndpoint>) {
        writeInt(value.size)
        value.forEach { endpoint(it) }
    }

    private fun DataInputStream.endpoints(): Set<PushEndpoint> = buildSet {
        repeat(count(MAX_PUSH_ENDPOINTS)) { check(add(endpoint())) }
    }

    private fun DataOutputStream.strings(value: Set<String>) { writeInt(value.size); value.forEach { text(it) } }
    private fun DataInputStream.strings() = List(count(MAX_SMS_PUSH_FILTER_ENTRIES)) { text(1_024) }.toSet()
    private fun DataInputStream.nonBlankStrings(maxEntryBytes: Int): Set<String> {
        val size = readInt()
        // 每条条件至少含长度前缀和一个字节，使用实际输入长度约束计数。
        check(size in 0..(available() / (Int.SIZE_BYTES + 1)))
        return buildSet {
            repeat(size) {
                val entry = text(maxEntryBytes)
                check(entry.isNotBlank() && add(entry))
            }
        }
    }
    private fun DataInputStream.flag() = readUnsignedByte().also { check(it in 0..1) } == 1
    private fun DataInputStream.optional() = if (flag()) text(512) else null
    private fun DataOutputStream.text(value: String) { val bytes = value.toByteArray(); writeInt(bytes.size); write(bytes) }
    private fun DataInputStream.text(max: Int): String {
        val size = readInt()
        check(size in 0..max && size <= available())
        return ByteArray(size).also(::readFully).decodeToString(throwOnInvalidSequence = true)
    }
    private fun DataInputStream.count(max: Int) = readInt().also { check(it in 0..max) }
    private fun DataInputStream.nonnegative() = readLong().also { check(it >= 0) }
}

/** 新版安装级推送账本的固定位置，独立于已退出使用的旧格式路径。 */
internal data class PushStateLocation(val file: File, val keyAlias: String)
internal fun pushStateLocation(noBackupFilesDir: File, installationId: String): PushStateLocation {
    require(installationId.isNotBlank() && installationId.length <= 512)
    val digest=MessageDigest.getInstance("SHA-256").digest(installationId.toByteArray())
        .joinToString("") { "%02x".format(it) }
    return PushStateLocation(File(noBackupFilesDir,"device-push-v2/$digest.bin"),"oai_device_push_v2_$digest")
}
