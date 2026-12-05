package com.openandroidintelligence.policy

import com.openandroidintelligence.core.model.AuthorizationDecision
import com.openandroidintelligence.core.model.NotificationAuthorization
import com.openandroidintelligence.core.model.NotificationCollectionPolicyV1
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.core.model.NotificationRuleMode
import com.openandroidintelligence.core.model.PolicyRevisionRace
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger

/** Persistence supplied by app-private no-backup storage. */
interface NotificationPolicyPersistence {
    fun read(): ByteArray?
    fun write(value: ByteArray)
}

class InMemoryNotificationPolicyPersistence : NotificationPolicyPersistence {
    private var value: ByteArray? = null

    override fun read(): ByteArray? = value?.copyOf()

    override fun write(value: ByteArray) {
        this.value = value.copyOf()
    }
}

/** File adapter intended only for a child of Context.noBackupFilesDir. */
class FileNotificationPolicyPersistence(private val file: File) : NotificationPolicyPersistence {
    override fun read(): ByteArray? = if (file.isFile) file.readBytes() else null

    override fun write(value: ByteArray) {
        file.parentFile?.mkdirs()
        val parent = file.parentFile ?: file.absoluteFile.parentFile ?: error("policy file has no parent")
        val temporary = File(parent, "${file.name}.tmp")
        temporary.writeBytes(value)
        if (!temporary.renameTo(file)) throw IOException("unable to atomically persist notification policy")
    }
}

class PolicyStateCorrupted(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

data class NotificationAuthoritySnapshot(
    val policy: NotificationCollectionPolicyV1,
    val authorizationRevision: ULong,
    val granted: Boolean,
    val corrupted: Boolean = false,
)

/**
 * Durable, device-local notification authority. Remote control/Agent message
 * contracts receive only this class's read-only NotificationAuthorization
 * view; only the separately wired local controller can change consent.
 */
class PersistentNotificationPolicyAuthority(
    private val persistence: NotificationPolicyPersistence,
    private val fieldAccess: NotificationFieldAccess = NotificationFieldAccess.CONTENT,
) : NotificationAuthorization {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(NotificationAuthoritySnapshot) -> Unit>()
    private val initial = NotificationAuthoritySnapshot(
        policy = NotificationCollectionPolicyV1.default().copy(fieldAccess = fieldAccess),
        authorizationRevision = 0u,
        granted = false,
    )
    private var current: NotificationAuthoritySnapshot = restore()

    fun snapshot(): NotificationAuthoritySnapshot = synchronized(lock) {
        current.copy(policy = current.policy.copy(packageIds = current.policy.packageIds.toList()))
    }

    fun localController(): LocalNotificationPolicyController = LocalNotificationPolicyController(this)

    fun addListener(listener: (NotificationAuthoritySnapshot) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    override fun decide(
        packageName: String,
        fieldAccess: NotificationFieldAccess,
        policyRevision: ULong,
    ): AuthorizationDecision {
        val state = snapshot()
        if (state.corrupted) return AuthorizationDecision.deny("LOCAL_POLICY_CORRUPTED")
        if (!state.granted) return AuthorizationDecision.deny("LOCAL_GRANT_REQUIRED")
        if (policyRevision != state.policy.policyRevision) {
            return AuthorizationDecision.deny("AUTHORIZATION_REVISION_STALE")
        }
        if (fieldAccess != state.policy.fieldAccess) {
            return AuthorizationDecision.deny("FIELD_ACCESS_NOT_GRANTED")
        }
        if (!matches(state.policy, packageName)) return AuthorizationDecision.deny("PACKAGE_NOT_ALLOWED")
        return AuthorizationDecision.allow()
    }

    internal fun applyLocal(
        policy: NotificationCollectionPolicyV1,
        authorizationRevision: ULong,
        granted: Boolean,
        expectedRevision: ULong? = null,
    ): NotificationAuthoritySnapshot {
        val next = synchronized(lock) {
            val previous = current
            if (expectedRevision != null && expectedRevision != previous.authorizationRevision) {
                throw PolicyRevisionRace("notification authorization revision changed before commit")
            }
            if (previous.corrupted) throw PolicyStateCorrupted("notification policy evidence is corrupted")
            require(policy.fieldAccess == fieldAccess) { "notification field access is fixed for this authority" }
            validateRevision(previous, policy, authorizationRevision, granted)
            NotificationAuthoritySnapshot(
                policy = policy.copy(packageIds = policy.packageIds.toList()),
                authorizationRevision = authorizationRevision,
                granted = granted,
            ).also { candidate ->
                // 持久化成功后再公开新的读取授权。
                persistence.write(encode(candidate))
                current = candidate
            }
        }
        listeners.forEach { it(next) }
        return next
    }

    private fun validateRevision(
        previous: NotificationAuthoritySnapshot, policy: NotificationCollectionPolicyV1,
        authorizationRevision: ULong, granted: Boolean,
    ) {
        if (policy.policyRevision < previous.policy.policyRevision) throw PolicyRevisionRace("policy revision rollback")
        if (authorizationRevision < previous.authorizationRevision) throw PolicyRevisionRace("authorization revision rollback")
        if (policy.policyRevision == previous.policy.policyRevision && policy != previous.policy) {
            throw PolicyRevisionRace("policy contents changed without a revision")
        }
        if (authorizationRevision == previous.authorizationRevision && (granted != previous.granted || policy != previous.policy)) {
            throw PolicyRevisionRace("notification grant or policy changed without an authorization revision")
        }
    }

    private fun restore(): NotificationAuthoritySnapshot {
        val bytes = persistence.read() ?: return initial
        return try {
            decode(bytes)
        } catch (failure: IOException) {
            unreadablePolicy(failure)
        } catch (failure: IllegalArgumentException) {
            unreadablePolicy(failure)
        } catch (failure: IllegalStateException) {
            unreadablePolicy(failure)
        }
    }

    private fun unreadablePolicy(failure: Exception): NotificationAuthoritySnapshot {
        val reason = when (failure) {
            is IOException -> "NOTIFICATION_POLICY_READ_FAILED"
            is IllegalArgumentException, is IllegalStateException -> "NOTIFICATION_POLICY_FORMAT_INVALID"
            else -> throw failure
        }
        // 原样保留损坏文件，仅记录固定状态码并拒绝读取通知。
        logger.warning(reason)
        return initial.copy(corrupted = true)
    }

    private fun matches(policy: NotificationCollectionPolicyV1, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        return when (policy.mode) {
            NotificationRuleMode.ALLOWLIST -> packageName in policy.packageIds
            NotificationRuleMode.DENYLIST -> packageName !in policy.packageIds
        }
    }

    private fun encode(value: NotificationAuthoritySnapshot): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            writeString(output, MAGIC)
            output.writeLong(value.authorizationRevision.toLong())
            output.writeBoolean(value.granted)
            output.writeByte(value.policy.mode.ordinal)
            output.writeLong(value.policy.policyRevision.toLong())
            output.writeInt(value.policy.packageIds.size)
            value.policy.packageIds.forEach { writeString(output, it) }
        }
        bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): NotificationAuthoritySnapshot = DataInputStream(
        ByteArrayInputStream(bytes),
    ).use { input ->
        check(readString(input) == MAGIC) { "policy format mismatch" }
        val authorizationRevision = input.readLong().toULong()
        val granted = readBoolean(input)
        val mode = NotificationRuleMode.entries.getOrNull(input.readUnsignedByte()) ?: error("invalid policy mode")
        val policyRevision = input.readLong().toULong()
        val count = input.readInt()
        require(count in 0..MAX_PACKAGES) { "invalid package count" }
        val packages = List(count) { readString(input) }
        check(input.available() == 0) { "policy trailing bytes" }
        NotificationAuthoritySnapshot(
            policy = NotificationCollectionPolicyV1(mode, packages, fieldAccess, policyRevision),
            authorizationRevision = authorizationRevision,
            granted = granted,
        )
    }

    private fun writeString(output: DataOutputStream, value: String) {
        val bytes = value.toByteArray(UTF8)
        require(bytes.size <= MAX_STRING_BYTES) { "policy string is too large" }
        output.writeInt(bytes.size)
        output.write(bytes)
    }

    private fun readString(input: DataInputStream): String {
        val size = input.readInt()
        require(size in 0..MAX_STRING_BYTES) { "invalid policy string size" }
        val bytes = ByteArray(size).also(input::readFully)
        return UTF8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }

    private fun readBoolean(input: DataInputStream): Boolean = when (input.readUnsignedByte()) {
        0 -> false
        1 -> true
        else -> error("invalid policy boolean")
    }

    companion object {
        private const val MAGIC = "OPEN_ANDROID_INTELLIGENCE_NOTIFICATION_READ_POLICY_V1"
        private const val MAX_PACKAGES = 10_000
        private const val MAX_STRING_BYTES = 1024
        private val UTF8 = StandardCharsets.UTF_8
        private val logger = Logger.getLogger(PersistentNotificationPolicyAuthority::class.java.name)
    }
}

/** Mutation capability intentionally held only by local Android settings UI. */
class LocalNotificationPolicyController internal constructor(
    private val authority: PersistentNotificationPolicyAuthority,
) {
    fun apply(
        policy: NotificationCollectionPolicyV1,
        authorizationRevision: ULong,
        granted: Boolean,
    ) {
        authority.applyLocal(policy, authorizationRevision, granted)
    }

    /** 比较与写盘共用权威的锁，返回这次提交持有的快照。 */
    fun compareAndApply(
        expectedRevision: ULong,
        policy: NotificationCollectionPolicyV1,
        granted: Boolean,
    ): NotificationAuthoritySnapshot = authority.applyLocal(policy, expectedRevision + 1uL, granted, expectedRevision)

    fun revoke(authorizationRevision: ULong) {
        val snapshot = authority.snapshot()
        authority.applyLocal(snapshot.policy, authorizationRevision, granted = false)
    }
}
