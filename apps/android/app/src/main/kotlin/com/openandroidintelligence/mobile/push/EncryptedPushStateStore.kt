package com.openandroidintelligence.mobile.push

import android.content.Context
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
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
                PushStateCodec.decode(bytes).also { check(it.installationId == installationId) }
            } finally { bytes.fill(0) }
        } catch (_: Exception) { throw PushStateUnavailable() }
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

/** 只读取当前版本的加密状态，保留队列、回执、撤销和扫描游标。 */
internal object PushStateCodec {
    private const val VERSION = 7

    fun encode(state: PushStoredState): ByteArray = encodeBytes {
        writeInt(VERSION)
        text(state.installationId)
        writeLong(state.revision)
        writeLong(state.observedAtEpochMs)
        config(state.configuration, RemotePushTarget::encodeStored)
        writeLong(state.expiredEvents)
        writeLong(state.revokedDeliveries)
        writeLong(state.capacityRejections)
        writeInt(state.events.size)
        state.events.forEach { writeEvent(it) }
        writeBoolean(state.smsCursor != null)
        state.smsCursor?.let { writeLong(it.providerId); writeLong(it.receivedAtEpochMs) }
        writeInt(state.seen.size)
        state.seen.forEach { (id, expiry) -> text(id); writeLong(expiry) }
        writeRevocations(state.revocations)
        writeInt(state.remoteReceipts.size)
        state.remoteReceipts.values.forEach { writeReceipt(it) }
        writeRecipients(state.remoteRecipients)
        writeLong(state.authorizationGeneration)
    }

    /** 授权只绑定配置与路由身份。展示名称变更不会改变授权摘要。 */
    fun encodeAuthorization(state: PushStoredState): ByteArray = encodeBytes {
        writeInt(VERSION)
        text(state.installationId)
        config(state.configuration, RemotePushTarget::encode)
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
        check(readInt() == VERSION)
        val installation = text(2_048)
        val revision = nonnegative()
        val observed = nonnegative()
        val configuration = config()
        val expired = nonnegative()
        val revoked = nonnegative()
        val capacity = nonnegative()
        val events = List(count(4_096)) { readEvent() }
        check(events.map { it.event.eventId }.distinct().size == events.size)
        val cursor = if (readBoolean()) PushSmsCursor(readLong(), nonnegative()) else null
        val seen = linkedMapOf<String, Long>()
        repeat(count(MAX_PUSH_SEEN_EVENTS)) {
            check(seen.put(text(128), nonnegative()) == null)
        }
        val revocations = readRevocations()
        val receipts = readReceipts()
        val recipients = readRecipients()
        val authorizationGeneration = nonnegative()
        check(available() == 0 && events.all { it.event.eventId in seen })
        return PushStoredState(installation, revision, observed, configuration, events, seen, expired, revoked,
            capacity, cursor, revocations, receipts, recipients, authorizationGeneration)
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
        queued.targets.forEach { (target, deliveryId) -> endpoint(target); optional(deliveryId) }
    }

    private fun DataInputStream.readEvent(): QueuedPushEvent {
        val id = text(128)
        val kind = PushKind.entries[readInt()]
        val captured = nonnegative()
        val expires = nonnegative()
        val payload = text(MAX_PUSH_EVENT_BYTES)
        val deadline = nonnegative()
        val proof = strings()
        check(expires >= captured && deadline <= expires)
        check(kind == PushKind.SMS || proof.isEmpty())
        check(proof.all { it.isNotBlank() && it.length <= MAX_SMS_PUSH_FILTER_ENTRY_LENGTH })
        val targets = linkedMapOf<PushEndpoint, String?>()
        repeat(count(MAX_PUSH_ENDPOINTS)) {
            val target = endpoint()
            check(target !in targets)
            targets[target] = optional()
        }
        check(targets.isNotEmpty())
        return QueuedPushEvent(PushEvent(id, kind, captured, expires, payload), targets, deadline, proof)
    }

    private fun DataOutputStream.writeRevocations(revocations: Map<PushEndpoint, Set<String>>) {
        writeInt(revocations.size)
        revocations.forEach { (target, ids) -> endpoint(target); strings(ids) }
    }

    private fun DataInputStream.readRevocations(): Map<PushEndpoint, Set<String>> = buildMap {
        var totalIds = 0
        repeat(count(MAX_PUSH_REVOCATION_ROUTES)) {
            val target = endpoint()
            val ids = List(count(MAX_PUSH_REVOCATION_IDS)) { text(128) }
            totalIds += ids.size
            val distinctIds = ids.toSet()
            check(ids.isNotEmpty() && ids.size == distinctIds.size && totalIds <= MAX_PUSH_REVOCATION_IDS)
            check(ids.all { it.isNotBlank() } && put(target, distinctIds) == null)
        }
    }

    private fun DataOutputStream.writeReceipt(receipt: RemotePushReceiptRecord) {
        text(receipt.deliveryId)
        endpoint(receipt.endpoint)
        text(receipt.eventId)
        text(receipt.payloadDigest)
        writeLong(receipt.expiresAt)
        writeBoolean(receipt.consumed)
        optional(receipt.readerKey)
        text(receipt.dispatchState.storedValue)
        writeInt(receipt.kind.ordinal)
    }

    private fun DataInputStream.readReceipts(): Map<String, RemotePushReceiptRecord> = buildMap {
        repeat(count(MAX_PUSH_REVOCATION_IDS)) {
            val id = text(128)
            val target = endpoint()
            val eventId = text(128)
            val digest = text(128)
            val expiresAt = nonnegative()
            val consumed = readBoolean()
            val reader = optional()
            val storedState = text(32)
            val dispatchState = RemotePushDispatchState.entries.single { it.storedValue == storedState }
            val receipt = RemotePushReceiptRecord(id, target, eventId, digest, expiresAt, consumed,
                reader, dispatchState, kind = PushKind.entries[readInt()])
            check(put(id, receipt) == null)
        }
    }

    private fun DataOutputStream.writeRecipients(recipients: Map<PushEndpoint, RemotePushRecipientBinding>) {
        require(recipients.size <= MAX_PUSH_RECIPIENTS)
        writeInt(recipients.size)
        recipients.forEach { (target, binding) ->
            endpoint(target)
            text(binding.principalKey)
            text(binding.configurationDigest)
            writeBoolean(binding.active)
        }
    }

    private fun DataInputStream.readRecipients(): Map<PushEndpoint, RemotePushRecipientBinding> = buildMap {
        repeat(count(MAX_PUSH_RECIPIENTS)) {
            val target = endpoint()
            val principal = text(128)
            val digest = text(128)
            check(Regex("[0-9a-f]{64}").matches(principal))
            check(Regex("sha256:[0-9a-f]{64}").matches(digest))
            check(put(target, RemotePushRecipientBinding(principal, digest, readBoolean())) == null)
        }
    }

    private fun DataOutputStream.config(value: PushConfiguration, encodeTarget: (RemotePushTarget) -> JsonValue) {
        writeBoolean(value.notifications.enabled)
        strings(value.notifications.scope.packageIds)
        strings(value.notifications.scope.keywords)
        endpoints(value.notifications.endpoints, encodeTarget)
        writeBoolean(value.sms.enabled)
        strings(value.sms.scope.senderAddresses)
        text(value.sms.scope.mode.name)
        strings(value.sms.scope.keywords)
        endpoints(value.sms.endpoints, encodeTarget)
        writeInt(value.retentionHours)
        writeInt(value.maxEvents)
        writeInt(value.maxQueueBytes)
    }

    private fun DataInputStream.config(): PushConfiguration {
        val notifications = NotificationPushSettings(readBoolean(), NotificationPushScope(nonBlankStrings(1_024), nonBlankStrings(MAX_PUSH_STATE_BYTES)), endpoints())
        val smsEnabled = readBoolean()
        val senders = strings()
        val mode = SmsScopeMode.valueOf(text(64))
        val keywords = strings()
        val sms = SmsPushSettings(smsEnabled, SmsPushScope(senders, mode, keywords), endpoints())
        return PushConfiguration(notifications, sms, readInt(), readInt(), readInt())
    }

    private fun DataOutputStream.endpoint(value: PushEndpoint, encodeTarget: (RemotePushTarget) -> JsonValue = RemotePushTarget::encodeStored) {
        val target = value.remoteTarget
        // 沿用 v7 的 Remote 字节布局，已入队事件、回执和批准摘要可原样恢复。
        text(target.origin)
        text(target.accountId)
        text(target.identity)
        writeLong(0)
        writeBoolean(true)
        text(Json.canonical(encodeTarget(target)))
    }

    private fun DataInputStream.endpoint(): PushEndpoint {
        val origin = text(1_024)
        val account = text(1_024)
        val id = text(1_024)
        check(readLong() == 0L && readBoolean()) { "PUSH_REMOTE_TARGET_REQUIRED" }
        val target = RemotePushTarget.decode(Json.parse(text(16_384)))
        check(target.origin == origin && target.accountId == account && target.identity == id) { "PUSH_REMOTE_ENDPOINT_MISMATCH" }
        return target.endpoint()
    }

    private fun DataOutputStream.endpoints(value: Set<PushEndpoint>, encodeTarget: (RemotePushTarget) -> JsonValue) {
        writeInt(value.size)
        value.forEach { endpoint(it, encodeTarget) }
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
    private fun DataOutputStream.optional(value: String?) { writeBoolean(value != null); if (value != null) text(value) }
    private fun DataInputStream.optional() = if (readBoolean()) text(512) else null
    private fun DataOutputStream.text(value: String) { val bytes = value.toByteArray(); writeInt(bytes.size); write(bytes) }
    private fun DataInputStream.text(max: Int): String {
        val size = readInt()
        check(size in 0..max && size <= available())
        return ByteArray(size).also(::readFully).decodeToString(throwOnInvalidSequence = true)
    }
    private fun DataInputStream.count(max: Int) = readInt().also { check(it in 0..max) }
    private fun DataInputStream.nonnegative() = readLong().also { check(it >= 0) }
}

/** 安装级配置和队列的固定位置；Remote 路由变化不能创建新的空库。 */
internal data class PushStateLocation(val file: File, val keyAlias: String)
internal fun pushStateLocation(noBackupFilesDir: File, installationId: String): PushStateLocation {
    require(installationId.isNotBlank() && installationId.length <= 512)
    val digest=MessageDigest.getInstance("SHA-256").digest(installationId.toByteArray())
        .joinToString("") { "%02x".format(it) }
    return PushStateLocation(File(noBackupFilesDir,"device-push-v1/$digest.bin"),"oai_device_push_v1_$digest")
}
