package com.openandroidintelligence.gateway.remote.authproduction

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityCorruptedException
import com.openandroidintelligence.gateway.remote.auth.readProtectedCredential
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityLockedException
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityPersistence
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.protocol.RemoteBase64Url
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.File
import com.openandroidintelligence.gateway.remote.rpc.remoteOperation
import com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 读路径只取已有密钥；缺失或失效时失败，不重新生成密钥掩盖损坏。 */
class AndroidRemoteIdentityProtector : RemoteIdentityProtector {
    private fun alias(scopeKey: String) = "oai.remote.v1.$scopeKey"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    override fun hasKey(scopeKey: String): Boolean = store().containsAlias(alias(scopeKey))
    override fun seal(scopeKey: String, plaintext: ByteArray, associatedData: ByteArray): ByteArray = synchronized(keyLock) {
        val name = alias(scopeKey)
        val existing = store().getKey(name, null) as? SecretKey
        val key = existing ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key); updateAAD(associatedData)
            iv + doFinal(plaintext)
        }
    }
    override fun open(scopeKey: String, ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        val key = store().getKey(alias(scopeKey), null) as? SecretKey ?: throw RemoteIdentityLockedException()
        if (ciphertext.size < 28) throw RemoteIdentityCorruptedException()
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ciphertext.copyOfRange(0, 12)))
            updateAAD(associatedData); doFinal(ciphertext.copyOfRange(12, ciphertext.size))
        }
    }
    companion object { private val keyLock = Any() }
}

data class RemoteActiveAccount(val origin: String, val accountId: String, val epoch: Long, val loginAttemptId: String? = null)

internal const val REMOTE_HOST_STANDBY_RECORD = "remote-host-standby-v1"

/**
 * 设备凭据与活动账号/撤销代际位于同一个加密 AtomicFile 信封，所有读改写受文件锁保护。
 * 退出先提交 inactive 与更高代际；角色清理失败或进程重启都不能重新恢复旧活动账号。
 */
class RemoteCredentialVault internal constructor(
    directory: File,
    private val protector: RemoteIdentityProtector,
    private val commitRoleTerminal: (AtomicFile, FileOutputStream) -> Unit = { file, stream -> file.finishWrite(stream) },
    private val commitCredentials: (AtomicFile, FileOutputStream) -> Unit,
) : RemoteIdentityPersistence {
    private val directory = directory.apply { check(mkdirs() || isDirectory) }
    private val atomic = AtomicFile(File(directory, "remote-credentials.bin"))
    private val lockFile = File(directory, "remote-credentials.lock")
    // 只保存撤销待办位，不包含账号、凭据或业务内容；解密失败也不能恢复旧会话。
    private val revocation = AtomicFile(File(directory, "remote-revocation.bin"))
    // 独立按角色终结围栏只保存 epoch、账号指纹和固定错误码；主凭据写入失败时仍能阻止重启复活。
    private val roleTerminal = AtomicFile(File(directory, "remote-role-terminal.bin"))
    private val monitor = monitors.computeIfAbsent(lockFile.canonicalPath) { Any() }
    private val transactionMutex = transactions.computeIfAbsent(lockFile.canonicalPath) { Mutex() }
    private val loginFence = RemoteLoginAttemptFence(directory)
    private val master = "credential-vault"
    private val aad = "oai-remote-credential-vault/v1".encodeToByteArray()

    constructor(directory: File, protector: RemoteIdentityProtector) : this(directory, protector,
        { file, stream -> file.finishWrite(stream) }, { file, stream -> file.finishWrite(stream) })
    constructor(context: Context) : this(File(context.noBackupFilesDir, "remote"), AndroidRemoteIdentityProtector())

    /** 安装身份与本凭据仓库使用同一安装目录及保护器，避免注入仓库后混入另一套存储。 */
    internal fun installationIdentityStore(defaultName: () -> String) = RemoteInstallationIdentityStore(directory, protector, defaultName)

    suspend fun <T> credentialTransaction(block: suspend () -> T): T = transactionMutex.withLock {
        withContext(Dispatchers.IO) {
            RandomAccessFile(File(directory, "remote-refresh.lock"), "rw").use { file -> file.channel.lock().use { block() } }
        }
    }

    override fun read(scopeKey: String): ByteArray? = locked {
        val state = load()
        (state.records[scopeKey])?.let(RemoteBase64Url::decode)
    }
    override fun writeAtomic(scopeKey: String, value: ByteArray) = locked {
        val state = load()
        save(state.copy(records = state.records + (scopeKey to RemoteBase64Url.encode(value))))
    }
    override fun clear(scopeKey: String) = locked {
        val state = load()
        // 以原子替换提交清空，不删除文件；旧角色即使恢复进程也读不到旧密文。
        save(state.copy(records = state.records - scopeKey))
    }
    internal fun readActiveRecord(account: RemoteActiveAccount, key: String): ByteArray? = locked {
        val state = load()
        check(authorizationCurrent(account) && state.active == account) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
        state.records[key]?.let(RemoteBase64Url::decode)
    }

    internal fun writeActiveRecord(account: RemoteActiveAccount, key: String, value: ByteArray) = locked {
        val state = load()
        check(authorizationCurrent(account) && state.active == account) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
        save(state.copy(records = state.records + (key to RemoteBase64Url.encode(value))))
    }

    fun beginLoginAttempt(): String { loginFence.block(); return loginFence.allowNewAttempt() }
    fun cancelLoginAttempt(id: String) = loginFence.cancelAttempt(id)
    fun requireLoginAttempt(id: String) = loginFence.requirePending(id)
    fun authorizationEpoch(): Long = locked { load().epoch }
    fun requireEpoch(expected: Long) = locked { check(load().epoch == expected) { "REMOTE_AUTHORIZATION_SUPERSEDED" } }
    fun activeAccount(): RemoteActiveAccount? = locked {
        if (revocationPending()) null else load().active?.takeIf {
            !processFailClosed(it) && (it.loginAttemptId == null || loginFence.authorized(it.loginAttemptId))
        }
    }
    internal data class RoleFailures(val clientRegistration: String? = null, val clientStop: String? = null)

    internal fun roleFailures(account: RemoteActiveAccount): RoleFailures = locked {
        val state = load()
        check(state.active == account) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
        val terminal = remoteOperation { loadRoleTerminal(account) }.getOrElse {
            recordRemoteFailure(ROLE_TERMINAL_UNAVAILABLE, it)
            return@locked state.failures.copy(clientStop = state.failures.clientStop ?: ROLE_TERMINAL_UNAVAILABLE)
        }
        state.failures.copy(clientStop = terminal?.client ?: state.failures.clientStop)
    }

    /** 已知拒绝直接生效，冷启动与待命服务均按读取失败的原因再次核验。 */
    internal fun readRoleFailuresForRestore(account: RemoteActiveAccount): RoleFailures = locked {
        val state = load()
        check(state.active == account) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
        val failures = state.failures
        if (failures.clientStop != null || failures.clientRegistration != null) return@locked failures
        failures.copy(clientStop = loadRoleTerminal(account)?.client)
    }

    internal fun stopClientUntilLogin(account: RemoteActiveAccount, code: String) = locked {
        val state = load()
        if (state.active != account) return@locked
        val safe = safeRoleErrorCode(code, "CONNECTION_FAILED")
        val updated = state.copy(failures = state.failures.copy(clientStop = safe))
        persistRoleTerminal(updated, account, { it.copy(client = safe) })
    }
    /** 仅用于角色终态围栏本身也不可用时；账号级失败关闭，下一次显式登录建立新 epoch。 */
    internal fun failClosed(account: RemoteActiveAccount) = locked {
        markFailClosed(account)
    }
    fun revokeActive(): Long = locked { revokeActiveLocked() }
    private fun revokeActiveLocked(): Long {
        saveRevocation(true)
        val state = load(); val next = Math.addExact(state.epoch, 1)
        save(state.copy(epoch = next, active = null, records = state.records.withoutActiveAccess(), failures = RoleFailures()))
        saveRevocation(false)
        return next
    }
    fun activate(origin: String, accountId: String, expectedEpoch: Long, loginAttemptId: String? = null,
        clientRegistrationError: String? = null): RemoteActiveAccount = locked {
        check(!revocationPending()) { "REMOTE_LOGOUT_INCOMPLETE" }
        val state = load()
        check(state.epoch == expectedEpoch) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
        loginAttemptId?.let(loginFence::requirePending)
        val account = RemoteActiveAccount(origin, accountId, expectedEpoch, loginAttemptId)
        val records = if (clientRegistrationError == null) state.records else
            state.records - RemoteIdentityScope(origin, accountId, RemoteRole.CLIENT).storageKey
        save(state.copy(active = account, records = records, failures = RoleFailures(clientRegistrationError)))
        var activated = false
        try {
            loginAttemptId?.let(loginFence::complete)
            activated = true
        } finally {
            if (!activated) remoteOperation { save(state.copy(active = null)) }.onFailure {
                recordRemoteFailure("LOGIN_ROLLBACK_FAILED", it)
            }
        }
        account
    }
    fun requireCurrent(account: RemoteActiveAccount) = locked {
        check(authorizationCurrent(account) && load().active == account) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
    }
    private fun authorizationCurrent(account: RemoteActiveAccount): Boolean =
        !revocationPending() && !processFailClosed(account) &&
            (account.loginAttemptId == null || loginFence.authorized(account.loginAttemptId))
    private fun revocationPending(): Boolean = revocation.readCredential({ revocation.baseFile.exists() }) {
        it.firstOrNull()?.toInt() != 0
    }
    private fun saveRevocation(pending: Boolean) {
        revocation.writeCredential { stream ->
            stream.write(if (pending) 1 else 0); revocation.finishWrite(stream)
            // AtomicFile.finishWrite 在部分平台只记录替换错误；重新读取确认，不能据此误报退出成功。
            check(revocation.baseFile.isFile && revocation.openRead().use { it.readBytes().contentEquals(byteArrayOf(if (pending) 1 else 0)) }) { "REMOTE_LOGOUT_INCOMPLETE" }
        }
    }
    private data class RoleTerminal(val epoch: Long, val account: String,
        val client: String? = null)
    private fun loadRoleTerminal(account: RemoteActiveAccount): RoleTerminal? {
        val bytes = roleTerminal.readCredential({ failure ->
            // 已有文件暂时不可读时保留 IO 类型，只有真正缺失才表示没有终态。
            if (roleTerminal.baseFile.exists()) throw failure
            return null
        }) { it }
        val value = RemoteWireJson.decode(bytes).objectValue()
        check(value.longValue("v") == 1L) { ROLE_TERMINAL_UNAVAILABLE }
        val epoch = value.longValue("epoch")
        val accountFingerprint = value.requiredText("account")
        check(epoch >= 0 && accountFingerprint.matches(Regex("[0-9a-f]{64}"))) { ROLE_TERMINAL_UNAVAILABLE }
        val terminal = RoleTerminal(epoch, accountFingerprint, value.optionalText("client")?.let(::checkTerminalCode))
        check(epoch <= account.epoch) { ROLE_TERMINAL_UNAVAILABLE }
        return terminal.takeIf { it.epoch == account.epoch && it.account == accountKey(account) }
    }

    private fun checkTerminalCode(code: String): String {
        check(code != INVALID_ROLE_ERROR && safeRoleErrorCode(code, INVALID_ROLE_ERROR) == code) { ROLE_TERMINAL_UNAVAILABLE }
        return code
    }

    private fun updateRoleTerminal(account: RemoteActiveAccount, update: (RoleTerminal) -> RoleTerminal) {
        val current = remoteOperation { loadRoleTerminal(account) }.getOrElse {
            recordRemoteFailure(ROLE_TERMINAL_UNAVAILABLE, it)
            // 损坏记录无法证明当前授权仍然有效。
            RoleTerminal(account.epoch, accountKey(account), ROLE_TERMINAL_UNAVAILABLE)
        } ?: RoleTerminal(account.epoch, accountKey(account))
        saveRoleTerminal(update(current))
    }
    private fun persistRoleTerminal(updated: State, account: RemoteActiveAccount, update: (RoleTerminal) -> RoleTerminal) {
        val terminalPersisted = remoteOperation { updateRoleTerminal(account, update) }
            .onFailure { recordRemoteFailure(ROLE_TERMINAL_UNAVAILABLE, it) }.isSuccess
        val stored = remoteOperation { save(updated) }.onFailure { recordRemoteFailure(ROLE_TERMINAL_UNAVAILABLE, it) }
        if (!terminalPersisted && stored.isFailure) failClosedLocked(account)
    }
    private fun saveRoleTerminal(state: RoleTerminal) {
        val bytes = Json.canonical(obj("v" to 1, "epoch" to state.epoch, "account" to state.account,
            "client" to state.client)).encodeToByteArray()
        roleTerminal.commitCredential(bytes, ROLE_TERMINAL_UNAVAILABLE, commitRoleTerminal)
    }
    private fun failClosedLocked(account: RemoteActiveAccount): Nothing {
        markFailClosed(account)
        throw RemoteRpcException("REMOTE_LOGOUT_INCOMPLETE")
    }
    private fun markFailClosed(account: RemoteActiveAccount) {
        processFailedClosed += processKey(account)
        // 旧连接的清理回调可能晚于新账号登录。持锁读取到其他代次时，只封住旧账号。
        val current = runCatching { load() }.getOrNull()
        if (current != null && current.active != account) return
        val markerStaged = remoteOperation { saveRevocation(true) }.onFailure {
            recordRemoteFailure("REMOTE_REVOCATION_MARKER_FAILED", it)
        }.isSuccess
        val inactiveSaved = remoteOperation {
            val state = current ?: return
            val records = state.records.withoutActiveAccess()
            save(state.copy(epoch = Math.addExact(state.epoch, 1), active = null, records = records, failures = RoleFailures()))
        }.onFailure { recordRemoteFailure("REMOTE_REVOCATION_SAVE_FAILED", it) }.isSuccess
        if (markerStaged && inactiveSaved) remoteOperation { saveRevocation(false) }
            .onFailure { recordRemoteFailure("REMOTE_REVOCATION_RELEASE_FAILED", it) }
    }
    private fun accountKey(account: RemoteActiveAccount): String = MessageDigest.getInstance("SHA-256")
        .digest("${account.origin}\u0000${account.accountId}\u0000${account.epoch}".encodeToByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun processKey(account: RemoteActiveAccount) = "${lockFile.canonicalPath}\u0000${accountKey(account)}"
    private fun processFailClosed(account: RemoteActiveAccount) = processKey(account) in processFailedClosed
    private fun Map<String, String>.withoutActiveAccess() =
        filterKeys { it != REMOTE_HOST_STANDBY_RECORD && !it.startsWith(ACCOUNT_RECORD_PREFIX) && !it.startsWith("push-client:") }

    private data class State(val epoch: Long = 0, val active: RemoteActiveAccount? = null, val records: Map<String, String> = emptyMap(),
        val failures: RoleFailures = RoleFailures())
    private fun load(): State {
        val ciphertext = atomic.readCredential({ return State() }) { it }
        if (!protector.hasKey(master)) throw RemoteIdentityLockedException()
        val plain = readProtectedCredential { protector.open(master, ciphertext, aad) }
        return try { readProtectedCredential { decodeState(plain) } } finally { plain.fill(0) }
    }

    private fun decodeState(plain: ByteArray): State {
        val value = RemoteWireJson.decode(plain).objectValue()
        check(value.longValue("v") == 1L)
        val epoch = value.longValue("epoch"); check(epoch >= 0)
        val active = value.value("active").let { row -> if (row == JsonValue.JNull) null else row.objectValue().let {
            RemoteActiveAccount(it.requiredText("origin"), it.requiredText("accountId"), epoch, it.optionalText("loginAttemptId"))
        } }
        val records = value.value("records").objectValue().fields.associate { (key, v) -> key to ((v as? JsonValue.JString) ?: error("INVALID_MESSAGE")).value }
        return State(epoch, active, records, RoleFailures(value.optionalText("clientRegistrationError"), value.optionalText("clientStop")))
    }
    private fun save(state: State) {
        val plain = Json.canonical(obj("v" to 1, "epoch" to state.epoch,
            "clientRegistrationError" to state.failures.clientRegistration,
            "clientStop" to state.failures.clientStop, "active" to state.active?.let { obj("origin" to it.origin, "accountId" to it.accountId, "loginAttemptId" to it.loginAttemptId) }, "records" to state.records)).encodeToByteArray()
        val cipher = try {
            remoteOperation { protector.seal(master, plain, aad) }.getOrElse {
                recordRemoteFailure(ROLE_TERMINAL_UNAVAILABLE, it)
                throw RemoteRpcException(ROLE_TERMINAL_UNAVAILABLE)
            }
        } finally { plain.fill(0) }
        atomic.commitCredential(cipher, ROLE_TERMINAL_UNAVAILABLE, commitCredentials)
    }
    private fun <T> locked(block: () -> T): T = synchronized(monitor) {
        RandomAccessFile(lockFile, "rw").use { file -> file.channel.lock().use { block() } }
    }
    companion object {
        private const val ROLE_TERMINAL_UNAVAILABLE = "REMOTE_CREDENTIAL_PERSISTENCE_FAILED"
        private const val INVALID_ROLE_ERROR = "__INVALID_REMOTE_ROLE_ERROR__"
        private val monitors = ConcurrentHashMap<String, Any>()
        private val transactions = ConcurrentHashMap<String, Mutex>()
        private val processFailedClosed = ConcurrentHashMap.newKeySet<String>()
    }
}
