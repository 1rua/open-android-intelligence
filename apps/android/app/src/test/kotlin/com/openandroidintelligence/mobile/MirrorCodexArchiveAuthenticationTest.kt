package com.openandroidintelligence.mobile

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.SqliteConversationRecords
import java.io.File
import java.io.IOException
import java.security.KeyStoreException
import javax.crypto.AEADBadTagException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MirrorCodexArchiveAuthenticationTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val account = ConversationScope("snapshot_ciphertext", "https://gateway.example", "account", "install")
    private val session = "codex-ciphertext"
    private val local = RemoteLocalIds.encode(session)
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 41 }, "AES")
        override fun delete() = Unit
    }

    @Test fun `单条密文认证失败时通知对账仍读取后续候选`() = runBlocking {
        assertCorruptCandidateIsolated { payload ->
            // 只翻转认证标签末字节，保留密文长度和行头。
            payload[payload.lastIndex] = (payload.last().toInt() xor 1).toByte()
            payload
        }
    }

    @Test fun `单条密文尾部截断时通知对账仍读取后续候选`() = runBlocking {
        assertCorruptCandidateIsolated { it.copyOf(it.size - 1) }
    }

    @Test fun `单条密文头部损坏时通知对账仍读取后续候选`() = runBlocking {
        assertCorruptCandidateIsolated { payload ->
            // 改写密文格式版本的最高位字节。
            payload[0] = 1
            payload
        }
    }

    @Test fun `单条密文完全截断时通知对账仍读取后续候选`() = runBlocking {
        assertCorruptCandidateIsolated { byteArrayOf() }
    }

    @Test fun `已撤回的历史候选密文损坏后不会重现于同一仓储的对账快照`() = runBlocking {
        val store = mirror()
        val ids = listOf("damaged", "healthy")
        val repository = codexRepository(store, session, ids)
        try {
            val initial = MirroredConversationRepository(repository, store).timeline(local, PageRequest())
            assertEquals(ids, initial.messages.map { it.id })
            val revision = initial.messages.single { it.id == "damaged" }.bodyVisibilityRevision + 1L
            // 撤回只写入磁盘镜像，仓储内仍保留首次历史回放的投影。
            store.applyAndCommit(VerifiedConversationEvent.TimelineTombstoned(
                "mirror-only", 3, "damaged", revision, ConversationId(local), projectionOnly = true,
            ))
            assertEquals(listOf("healthy"), repository.fetchReconciliationSnapshot(local).messages.map { it.id })

            replaceCiphertext("damaged") { it.copyOf(it.size - 1) }
            assertEquals(setOf("damaged"), store.readCodexArchiveEvidence(local, ids.toSet()).unavailableRows)
            assertEquals(listOf("healthy"), repository.fetchReconciliationSnapshot(local).messages.map { it.id })
        } finally {
            repository.close()
            store.wipe()
        }
    }

    private suspend fun CoroutineScope.assertCorruptCandidateIsolated(transform: (ByteArray) -> ByteArray) {
        val store = mirror()
        try {
            storeVerifiedBody(store, "damaged", "镜像中的待校验正文", 14)
            storeVerifiedBody(store, "healthy", "已验证的镜像正文", 16)
            store.applyAndCommit(VerifiedConversationEvent.TimelineTombstoned(
                "hidden", 17, "hidden", 17, ConversationId(local), projectionOnly = true,
            ))
        } finally {
            store.closeStore()
        }
        replaceCiphertext("damaged", transform)
        val reopened = mirror()
        val ids = listOf("damaged", "healthy", "hidden", "uncached")
        val repository = codexRepository(reopened, session, ids)
        try {
            val snapshot = repository.fetchReconciliationSnapshot(local)
            assertEquals(mapOf(
                "healthy" to listOf(MessagePart.Text("已验证的镜像正文")),
                "uncached" to listOf(MessagePart.Text("归档正文")),
            ), snapshot.messages.associate { it.id to it.parts })
            val evidence = reopened.readCodexArchiveEvidence(local, ids.toSet())
            assertEquals(setOf("damaged"), evidence.unavailableRows)
            assertEquals(mapOf("hidden" to 17L), evidence.retractions)
        } finally {
            repository.close()
            reopened.wipe()
        }
    }

    @Test fun `取钥错误和取消信号由通知对账继续传播`() = runBlocking {
        val store = mirror()
        try {
            storeVerifiedBody(store, "cached", "待读取的镜像正文", 16)
        } finally {
            store.closeStore()
        }
        try {
            val failures = listOf(
                KeyStoreException("测试密钥不可用"),
                IOException("测试密钥读取失败"),
                CancellationException("测试取消读取"),
                AEADBadTagException("测试密钥存储标签不可验证"),
                IllegalStateException("MIRROR_CORRUPTED"),
            )
            for (failure in failures) assertKeyReadFailure(failure)
        } finally {
            mirror().wipe()
        }
    }

    private suspend fun CoroutineScope.assertKeyReadFailure(failure: Exception) {
        val failingKey = object : AesGcmKeyProvider {
            override fun getOrCreate() = throw failure
            override fun delete() = Unit
        }
        val store = mirror(failingKey)
        // 此用例在候选读取时首次取钥。
        val repository = codexRepository(store, session, listOf("cached"), allocateProjectionRevision = null)
        try {
            val observed = runCatching { repository.fetchReconciliationSnapshot(local) }.exceptionOrNull()
            assertEquals(failure.javaClass, observed?.javaClass)
            assertEquals(failure.message, observed?.message)
        } finally {
            repository.close()
            store.closeStore()
        }
    }

    private fun mirror(provider: AesGcmKeyProvider = key) = EncryptedConversationMirror(context, account, provider, Dispatchers.Unconfined)

    private suspend fun storeVerifiedBody(store: EncryptedConversationMirror, id: String, body: String, revision: Long) {
        val message = TimelineMessage(id, "assistant", listOf(MessagePart.Text(body)), revision,
            conversationId = ConversationId(local), bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
        store.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("upsert-$id", revision, revision, message))
    }

    private fun replaceCiphertext(id: String, transform: (ByteArray) -> ByteArray) {
        val scopeParts = listOf(account.profileId, account.gatewayId, account.accountId, account.installId)
        val scopeHash = SqliteConversationRecords.digest("conversation-mirror-v1:" + Json.canonical(Json.of(scopeParts)))
        val path = File(context.noBackupFilesDir, "conversation-mirror/$scopeHash/mirror-v1.db")
        val keyFilter = arrayOf(SqliteConversationRecords.digest("message-record:$local:$id"))
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val payload = db.rawQuery("SELECT payload FROM records WHERE lookup_key=? AND tombstone=0", keyFilter).use {
                assertTrue(it.moveToFirst())
                it.getBlob(0)
            }
            val values = ContentValues().apply { put("payload", transform(payload)) }
            assertEquals(1, db.update("records", values, "lookup_key=?", keyFilter))
        }
    }
}

internal fun CoroutineScope.codexRepository(
    store: EncryptedConversationMirror,
    session: String,
    ids: List<String>,
    allocateProjectionRevision: (() -> Long)? = store.openRemoteProjectionSource(),
): RemoteConversationRepository {
    val channel = CodexHistoryChannel(session, ids)
    val endpoint = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin),
        "account", "host", BackendId("codex"), "project")
    val workspace = RemoteWorkspace(AgentEndpoint(endpoint, "测试工作区"), "/fixture")
    return RemoteConversationRepository(CodexSessionCarrier(channel), workspace, this, { RemoteLocalIds.encode(session) },
        allocateProjectionRevision = allocateProjectionRevision,
    ).apply { bindCodexArchiveEvidence(store::readCodexArchiveEvidence) }
}

private class CodexHistoryChannel(private val session: String, private val ids: List<String>) : RemoteRpcChannel {
    override val scope = RemoteRpcConnectionScope("https://gateway.example", "account", "host", "client", "next", 2)
    override val capabilities = setOf("codex.appserver.v1")
    override val events = MutableSharedFlow<RemoteRpcEvent>()
    override suspend fun close() = Unit

    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
        when (method) {
            "codex.app.stream.open", "codex.app.stream.close", "codex.app.transfer.open",
            "codex.app.transfer.chunk", "codex.app.transfer.close" -> obj()
            "codex.app.transfer.commit" -> obj("kind" to "inline", "response" to obj(
                "header" to obj("id" to "codex:$session"), "cursor" to ids.size, "hasMore" to false,
                "records" to ids.mapIndexed { index, id -> assistant(index + 1, id) },
            ))
            else -> error("意外的 Codex 请求 $method")
        }

    private fun assistant(seq: Int, id: String): JsonValue = obj("type" to "event", "event" to obj(
        "type" to "assistant/message", "seq" to seq, "time" to seq, "surfaceOp" to "append",
        "data" to obj("message" to obj("id" to id, "role" to "assistant",
            "source" to obj("kind" to "model", "provider" to "codex"),
            "content" to listOf(obj("type" to "text", "text" to "归档正文")))),
    ))

    private fun obj(vararg fields: Pair<String, Any?>): JsonValue.JObject = Json.of(fields.toMap()) as JsonValue.JObject
}
