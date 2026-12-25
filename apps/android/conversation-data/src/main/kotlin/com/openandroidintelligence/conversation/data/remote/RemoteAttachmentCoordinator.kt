package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.remote.rpc.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 本机校验的加密暂存与后端上传分离；只有具体会话存在后才进行真实工作区上传。 */
class RemoteAttachmentCoordinator(
    private val carrier: RemoteSessionCarrier,
    private val scope: CoroutineScope,
    private val staging: LocalAttachmentStagingStore,
    private val recovery: AttachmentDraftRecoveryStore,
    private val mediaSource: RemoteAuthenticatedMediaSource? = null,
    private val workspaceId: String = "",
    private val authorityIdentity: String = "",
    private val isCurrent: () -> Boolean = { true },
    draftState: DraftState = DraftState(scope.coroutineContext[Job]),
) : AttachmentDraftCoordinator {
    /** 仅供同一认证工作区在进程内复用；不同工作区必须创建新对象。 */
    class DraftState(private val parent: Job? = null) {
        internal val drafts = ConcurrentHashMap<String, AttachmentDraft>()
        internal val content = ConcurrentHashMap<String, StagedAttachmentContent>()
        internal val states = ConcurrentHashMap<String, MutableStateFlow<AttachmentDraftState>>()
        internal val jobs = ConcurrentHashMap<String, Job>()
        internal val uploads = ConcurrentHashMap<String, RemoteAttachmentUpload>()
        internal val uploadLocks = ConcurrentHashMap<String, Mutex>()
        internal val ephemeral = ConcurrentHashMap.newKeySet<String>()
        internal val localScope = CoroutineScope(SupervisorJob(parent) + Dispatchers.IO)
        internal var initialized = false

        /** 仅在认证工作区最终退役时调用，重连期间必须保留。 */
        suspend fun close() {
            localScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
    private val shared = draftState
    private val drafts = shared.drafts
    private val content = shared.content
    private val states = shared.states
    private val jobs = shared.jobs
    private val uploads = shared.uploads
    private val uploadLocks = shared.uploadLocks
    private val connection = carrier.channel.scope
    // 当前实例是进程内的恢复凭据；进程重启后不能拿旧 peer 的临时 completed 表作为权威。
    private val recoverableUploads = ConcurrentHashMap.newKeySet<String>()
    private val authority = Json.canonical(obj("origin" to connection.origin, "account" to connection.accountId,
        "host" to connection.hostDeviceId, "client" to connection.clientDeviceId, "backend" to carrier.backend,
        "workspace" to workspaceId, "identity" to authorityIdentity))
    private fun current() { check(isCurrent() && carrier.channel.scope == connection && scope.isActive) { "REMOTE_ATTACHMENT_SCOPE_CHANGED" } }
    private val ephemeral = shared.ephemeral
    init {
        synchronized(shared) {
            if (!shared.initialized) {
                recovery.load().forEach { record ->
                    record.remoteUpload?.let { uploads[record.draft.id.value] = it }
                    val unknown = record.remoteUpload?.phase?.let { it != RemoteAttachmentUploadPhase.CONFIRMED } == true
                    val draft = record.draft.copy(state = if (unknown) AttachmentState.OUTCOME_UNKNOWN else AttachmentState.VERIFIED,
                        errorMessage = if (unknown) "REMOTE_ATTACHMENT_OUTCOME_UNKNOWN" else null)
                    drafts[draft.id.value] = draft
                    content[draft.id.value] = record.content
                    states[draft.id.value] = MutableStateFlow(AttachmentDraftState(draft.id, draft.state, errorMessage = draft.errorMessage))
                }
                shared.initialized = true
            }
        }
    }
    fun isImage(draftId: String): Boolean = drafts[draftId]?.mediaType?.startsWith("image/", ignoreCase = true) == true
    override fun restoredDrafts() = drafts.values.toList()
    private fun persist() = synchronized(shared) { recovery.save(drafts.values.filter { it.id.value !in ephemeral || uploads.containsKey(it.id.value) }.mapNotNull { draft ->
        content[draft.id.value]?.let { RecoveredAttachmentDraft(draft, it, null, remoteUpload = uploads[draft.id.value]) }
    }) }
    override suspend fun prepare(selection: LocalAttachmentSelection): AttachmentDraft {
        check(shared.localScope.isActive) { "REMOTE_ATTACHMENT_DRAFT_STATE_CLOSED" }
        val id = "attachment_${UUID.randomUUID()}"
        val draft = AttachmentDraft(AttachmentDraftId(id), selection.filename, selection.mediaType, 0, "", AttachmentState.LOCAL_PREPARING)
        drafts[id] = draft
        states[id] = MutableStateFlow(AttachmentDraftState(draft.id, draft.state))
        if (!selection.recoverAfterRestart) ephemeral += id
        jobs[id] = shared.localScope.launch {
            remoteOperation {
                val context = currentCoroutineContext()
                val staged = staging.stage(selection, { bytes -> states[id]?.value = AttachmentDraftState(draft.id,
                    AttachmentState.LOCAL_PREPARING, transferredBytes = bytes) }, { !context.isActive })
                content[id] = staged
                drafts[id] = draft.copy(sizeBytes = staged.sizeBytes, sha256 = "sha256:${staged.sha256Hex}", state = AttachmentState.VERIFIED)
                persist()
                states[id]?.value = AttachmentDraftState(draft.id, AttachmentState.VERIFIED, 1f, staged.sizeBytes, staged.sizeBytes)
            }.onFailure { readFailed(id) }
        }
        return draft
    }
    override fun observe(draftId: String): Flow<AttachmentDraftState> = states[draftId]
        ?: flowOf(AttachmentDraftState(AttachmentDraftId(draftId), AttachmentState.TERMINAL_FAILURE, errorMessage = "ATTACHMENT_NOT_FOUND"))
    override fun remoteAttachmentId(draftId: String): String? = draftId.takeIf { content.containsKey(it) && states[it]?.value?.state == AttachmentState.VERIFIED }
    override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(SubmitIntentId("intent_${UUID.randomUUID()}"),
        ClientMessageId("message_${UUID.randomUUID()}"), revision, "", listOf(AttachmentDraftId(draftId)))
    override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
    override fun retry(draftId: String) {
        if (uploads[draftId]?.phase?.let { it != RemoteAttachmentUploadPhase.CONFIRMED } == true) return
        val staged = content[draftId] ?: return
        jobs[draftId] = shared.localScope.launch {
            remoteOperation {
                staging.openStream(staged.id).use { stream -> val buffer = ByteArray(64 * 1024); while (stream.read(buffer) >= 0) currentCoroutineContext().ensureActive() }
                states[draftId]?.value = AttachmentDraftState(AttachmentDraftId(draftId), AttachmentState.VERIFIED)
            }.onFailure { readFailed(draftId) }
        }
    }

    private fun readFailed(draftId: String) {
        states[draftId]?.value = AttachmentDraftState(
            AttachmentDraftId(draftId), AttachmentState.RETRYABLE_FAILURE, errorMessage = "ATTACHMENT_READ_FAILED",
        )
    }
    override suspend fun discard(draftId: String) { releaseAfterSubmit(draftId) }
    override suspend fun releaseAfterSubmit(draftId: String) {
        jobs.remove(draftId)?.cancelAndJoin()
        content.remove(draftId)?.let { staging.delete(it.id) }
        drafts.remove(draftId)
        states.remove(draftId)?.value = AttachmentDraftState(AttachmentDraftId(draftId), AttachmentState.TERMINAL_FAILURE, errorMessage = "ATTACHMENT_NOT_FOUND")
        ephemeral.remove(draftId); uploads.remove(draftId); recoverableUploads.remove(draftId); persist()
    }
    override suspend fun archiveSubmitted(conversationId: String, draftId: String, media: HistoricalMediaPort) {
        val draft = drafts[draftId] ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
        val staged = content[draftId] ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
        media.archiveSubmitted(conversationId, draftId, draft.filename, draft.mediaType,
            AttachmentContentSource { staging.openStream(staged.id) }, staged.sizeBytes, "sha256:${staged.sha256Hex}", draftId)
    }
    override suspend fun ensureSubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort) {
        if (content.containsKey(draftId)) return
        val metadata = media.submittedMetadata(conversationId, draftId) ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
        val staged = withContext(Dispatchers.IO) { staging.stage(LocalAttachmentSelection(metadata.filename, metadata.mediaType,
            AttachmentContentSource { runBlocking { media.openOriginal(conversationId, metadata.attachmentId) } })) }
        val draft = AttachmentDraft(AttachmentDraftId(draftId), metadata.filename, metadata.mediaType, staged.sizeBytes,
            "sha256:${staged.sha256Hex}", AttachmentState.VERIFIED)
        drafts[draftId] = draft; content[draftId] = staged
        states[draftId] = MutableStateFlow(AttachmentDraftState(draft.id, draft.state)); persist()
    }
    override suspend fun retrySubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort): AttachmentDraft {
        ensureSubmittedSource(conversationId, draftId, media)
        if (uploads[draftId]?.phase?.let { it != RemoteAttachmentUploadPhase.CONFIRMED } == true) promptContent(conversationId, draftId)
        return drafts[draftId] ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
    }

    suspend fun promptContent(localConversationId: String, draftId: String): List<JsonValue> =
        uploadLocks.computeIfAbsent(draftId) { Mutex() }.withLock { promptContentLocked(localConversationId, draftId) }

    private suspend fun promptContentLocked(localConversationId: String, draftId: String): List<JsonValue> {
        current()
        val draft = drafts[draftId] ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
        val staged = content[draftId] ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
        if (isImage(draftId)) return inlineImage(staged, draft, RemoteLocalIds.decode(localConversationId))
        if ("workspace.upload.v1" !in carrier.channel.capabilities) throw RemoteSessionException("WORKSPACE_UPLOAD_UNSUPPORTED")
        val publicSession = publicSessionId(carrier.backend, RemoteLocalIds.decode(localConversationId))
        val prior = uploads[draftId]
        if (prior != null) return resumeUpload(localConversationId, draftId, publicSession, prior, staged)
        return upload(localConversationId, draftId, publicSession, draft, staged)
    }

    private suspend fun inlineImage(
        staged: StagedAttachmentContent, draft: AttachmentDraft, sessionId: String,
    ): List<JsonValue> {
        val limits = if (carrier is HarnessSessionCarrier) carrier.loadImageLimits(sessionId) else carrier.imageLimits()
        current()
        return withContext(Dispatchers.IO) {
            val image = try {
                prepareRemoteImage(limits) { staging.openStream(staged.id) }
            } catch (failure: java.io.IOException) {
                val code = failure.message?.takeIf { it.startsWith("IMAGE_") } ?: "ATTACHMENT_READ_FAILED"
                throw unsentPromptError(code).apply { initCause(failure) }
            }
            try {
                currentCoroutineContext().ensureActive()
                val original = image.original
                val sources = when (carrier) {
                    is AcpSessionCarrier, is HarnessSessionCarrier, is CodexSessionCarrier -> currentCoroutineContext()[RemotePromptImages]
                    else -> null
                }
                val data = sources?.register(image.bytes, limits) {
                    current()
                    if (original) staging.openStream(staged.id)
                    else prepareRemoteImage(limits) { staging.openStream(staged.id) }.bytes.inputStream()
                } ?: Base64.getEncoder().encodeToString(image.bytes)
                listOf(carrier.imagePayload(data, image.mediaType, draft.filename))
            } finally { image.bytes.fill(0) }
        }
    }

    private suspend fun resumeUpload(
        localConversationId: String, draftId: String, publicSession: String, prior: RemoteAttachmentUpload, staged: StagedAttachmentContent,
    ): List<JsonValue> {
        if (prior.authority != authority || prior.conversationId != localConversationId ||
            prior.sizeBytes != staged.sizeBytes || prior.sha256Hex != staged.sha256Hex) throw java.io.IOException("REMOTE_ATTACHMENT_SCOPE_MISMATCH")
        if (prior.phase == RemoteAttachmentUploadPhase.CONFIRMED) return confirmedContent(localConversationId, draftId, prior)
        // 公开 commit 只在原 peer 内幂等；无查询接口，也不能跨重启或跨连接重放 mutation。
        if (prior.phase != RemoteAttachmentUploadPhase.COMMIT_UNKNOWN || prior.uploadId !in recoverableUploads ||
            prior.connectionId != connection.connectionId || prior.connectionGeneration != connection.generation)
            throw java.io.IOException("REMOTE_ATTACHMENT_OUTCOME_UNKNOWN")
        return commit(localConversationId, publicSession, draftId, prior)
    }

    private suspend fun upload(
        localConversationId: String, draftId: String, publicSession: String, draft: AttachmentDraft, staged: StagedAttachmentContent,
    ): List<JsonValue> {
        val record = RemoteAttachmentUpload(authority, localConversationId, UUID.randomUUID().toString(),
            connection.connectionId, connection.generation, RemoteAttachmentUploadPhase.PREPARING, staged.sizeBytes, staged.sha256Hex)
        uploads[draftId] = record
        persist()
        val upload = record.uploadId
        var commitDispatched = false
        return runCatching {
            sendChunks(publicSession, upload, draft, staged)
            current()
            // 在发送 commit 前落盘，崩溃只能留下未知，不能留下可重新 create 的假失败。
            val unknown = record.copy(phase = RemoteAttachmentUploadPhase.COMMIT_UNKNOWN)
            uploads[draftId] = unknown
            persist()
            recoverableUploads += upload
            commitDispatched = true
            commit(localConversationId, publicSession, draftId, unknown)
        }.getOrElse { cause ->
            if (cause is Exception && !commitDispatched) abortUpload(draftId, publicSession, upload, cause)
            throw cause
        }
    }

    private suspend fun sendChunks(publicSession: String, upload: String, draft: AttachmentDraft, staged: StagedAttachmentContent) {
        val rpc = carrier.channel
        val opened = rpc.invoke("workspace.upload.open", obj("sessionId" to publicSession, "uploadId" to upload,
            "name" to draft.filename, "totalBytes" to staged.sizeBytes))
        current()
        val chunkBytes = opened.number("chunkBytes")?.takeIf { it in 1..65_536 }?.toInt()
            ?: throw RemoteSessionException("REMOTE_UPLOAD_INVALID")
        if (opened.text("uploadId") != upload) throw RemoteSessionException("REMOTE_UPLOAD_INVALID")
        writeUpload(publicSession, upload, staged, chunkBytes)
    }

    private suspend fun writeUpload(publicSession: String, upload: String, staged: StagedAttachmentContent, chunkBytes: Int) {
        val rpc = carrier.channel
        staging.openStream(staged.id).use { stream ->
            val buffer = ByteArray(chunkBytes)
            var offset = 0L
            try {
                while (offset < staged.sizeBytes) {
                    val count = withContext(Dispatchers.IO) { stream.read(buffer, 0, minOf(chunkBytes.toLong(), staged.sizeBytes - offset).toInt()) }
                    if (count <= 0) throw RemoteSessionException("ATTACHMENT_READ_FAILED")
                    val result = rpc.invoke("workspace.upload.chunk", obj("sessionId" to publicSession, "uploadId" to upload,
                        "offset" to offset, "data" to Base64.getEncoder().encodeToString(buffer.copyOf(count))))
                    current()
                    offset += count
                    if (result.text("uploadId") != upload || result.number("receivedBytes") != offset) throw RemoteSessionException("REMOTE_UPLOAD_INVALID")
                }
            } finally { buffer.fill(0) }
        }
    }

    private suspend fun abortUpload(draftId: String, publicSession: String, upload: String, cause: Exception) {
        val rpc = carrier.channel
        // open/chunk 从不发布文件；仍只中止原上传，确认中止后才允许新的上传身份。
        val aborted = withContext(NonCancellable) { runCatching {
            rpc.invoke("workspace.upload.abort", obj("sessionId" to publicSession, "uploadId" to upload), timeoutMs = 5_000)
        }.isSuccess }
        if (aborted) { uploads.remove(draftId); persist() }
        else {
            markUnknown(draftId)
            if (cause !is CancellationException) throw java.io.IOException("REMOTE_ATTACHMENT_OUTCOME_UNKNOWN", cause)
        }
    }

    private fun markUnknown(draftId: String) {
        drafts.computeIfPresent(draftId) { _, old -> old.copy(state = AttachmentState.OUTCOME_UNKNOWN, errorMessage = "REMOTE_ATTACHMENT_OUTCOME_UNKNOWN") }
        states[draftId]?.value = AttachmentDraftState(AttachmentDraftId(draftId), AttachmentState.OUTCOME_UNKNOWN,
            errorMessage = "REMOTE_ATTACHMENT_OUTCOME_UNKNOWN")
        if (isCurrent() && carrier.channel.scope == connection) persist()
    }

    private suspend fun commit(localConversationId: String, publicSession: String, draftId: String, record: RemoteAttachmentUpload): List<JsonValue> {
        return runCatching {
            current()
            val result = carrier.channel.invoke("workspace.upload.commit", obj("sessionId" to publicSession, "uploadId" to record.uploadId))
            current()
            val staged = content[draftId] ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
            val name = result.requiredText("name")
            val path = result.requiredText("path")
            if (result.number("bytes") != staged.sizeBytes || name.isBlank() || path != "./$name" ||
                '/' in name || '\\' in name || name in setOf(".", "..")) throw RemoteSessionException("REMOTE_UPLOAD_INVALID")
            val confirmed = record.copy(phase = RemoteAttachmentUploadPhase.CONFIRMED, path = path, name = name)
            uploads[draftId] = confirmed
            drafts.computeIfPresent(draftId) { _, old -> old.copy(state = AttachmentState.VERIFIED, errorMessage = null) }
            persist()
            states[draftId]?.value = AttachmentDraftState(AttachmentDraftId(draftId), AttachmentState.VERIFIED)
            confirmedContent(localConversationId, draftId, confirmed)
        }.getOrElse { failure ->
            if (failure !is Exception) throw failure
            markUnknown(draftId)
            if (failure is CancellationException) throw failure
            throw java.io.IOException("REMOTE_ATTACHMENT_OUTCOME_UNKNOWN", failure)
        }
    }

    private fun confirmedContent(localConversationId: String, draftId: String, record: RemoteAttachmentUpload): List<JsonValue> {
        current()
        val draft = drafts[draftId] ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
        val staged = content[draftId] ?: throw RemoteSessionException("ATTACHMENT_NOT_FOUND")
        val path = record.path ?: throw RemoteSessionException("REMOTE_UPLOAD_INVALID")
        mediaSource?.submitted(localConversationId, draftId, path, record.name ?: draft.filename, draft.mediaType,
            staged.sizeBytes, "sha256:${staged.sha256Hex}")
        return listOf(obj("type" to "text", "text" to path))
    }
}
