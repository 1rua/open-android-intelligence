package com.openandroidintelligence.conversation.ports

import com.openandroidintelligence.conversation.model.*
import java.io.InputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

data class ConversationScope(
    val profileId: String,
    val gatewayId: String,
    val accountId: String,
    val installId: String,
)

data class PageRequest(val cursor: String? = null, val limit: Int = 50)
data class ConversationPage(val conversations: List<ConversationSummary>, val nextCursor: String?, val snapshotRevision: Long? = null,
    /** Cached history can render a screen, but absence from it is never evidence of deletion. */
    val authoritative: Boolean = true)
data class ConversationSummary(val id: ConversationId, val title: String, val updatedAt: Long, val archived: Boolean = false)
data class Conversation(val id: ConversationId, val title: String, val createdAt: Long)

data class MessageBatch(
    val batchId: String,
    val messages: List<OutgoingMessage>,
    val clientConversationId: String? = null,
)

data class OutgoingMessage(
    val clientMessageId: ClientMessageId,
    val text: String,
    val attachmentIds: List<String> = emptyList(),
    val command: MessagePart.Command? = null,
    val delivery: MessageDeliveryMode = MessageDeliveryMode.NORMAL,
)

/** How a follow-up relates to an already-running Agent turn. */
enum class MessageDeliveryMode(val wireValue: String) {
    /** The host's ordinary message path. */
    NORMAL("normal"),

    /** Hold on this phone until the current turn reaches a terminal state. */
    QUEUE("queue"),

    /** Inject into the exact running generation; never create a second turn. */
    STEER("steer"),
}

enum class PendingDeliveryState(val wireValue: String) {
    QUEUED("queued"),
    SENDING("sending"),
    FAILED("failed"),
    OUTCOME_UNKNOWN("outcome_unknown"),
}

data class PendingDelivery(
    val clientMessageId: ClientMessageId,
    val conversationId: ConversationId,
    val text: String,
    val attachmentCount: Int,
    val state: PendingDeliveryState,
    val errorCode: String? = null,
    val generationId: String? = null,
    val failure: ConversationFailure? = null,
)

/**
 * The Gateway's answer to a batch submission.
 *
 * [memberIds] is the authoritative client→server message id mapping. A member
 * mirrored under its local client id would appear a second time as soon as the
 * same message arrives from the Gateway under the id the Gateway issued, so
 * callers must key the mirror by [memberIds] rather than by the local id.
 */
data class BatchAcceptance(
    val batchId: String,
    val memberIds: Map<String, String> = emptyMap(),
    val generationId: String? = null,
    val authoritative: Boolean = true,
) {
    /**
     * The ids the Gateway issued for the accepted members.
     *
     * Derived from [memberIds] rather than stored beside it: a second list
     * would be a state that can disagree with the mapping it mirrors.
     */
    val acceptedMessageIds: List<String> get() = memberIds.values.toList()
}
data class MessageAcceptance(
    val messageId: String,
    val correlationId: String,
    val generationId: String? = null,
    val delivery: MessageDeliveryMode = MessageDeliveryMode.NORMAL,
    /** false 表示本地已记录/启动提交，尚无服务端身份回执。 */
    val authoritative: Boolean = true,
)

/**
 * The closed set an Agent-side command may answer with (contract §7.1).
 *
 * `OUTCOME_UNKNOWN` is a real answer too: it is what the Gateway says when it
 * cannot tell whether the command landed, so the UI must not paint it as
 * success or as a refusal it can retry blindly.
 */
enum class CommandOutcome {
    CREATED_CONVERSATION,
    REJECTED,
    UNSUPPORTED,
    OUTCOME_UNKNOWN,
}

enum class AgentMessageStatus(val wireValue: String) {
    QUEUED("queued"), DELIVERED("delivered"), COMPLETED("completed"), FAILED("failed"),
}

enum class AgentMessageErrorCode(val wireValue: String) {
    AGENT_UNAVAILABLE("AGENT_UNAVAILABLE"),
    INVALID_MESSAGE("INVALID_MESSAGE"),
    UNSUPPORTED_CAPABILITY("UNSUPPORTED_CAPABILITY"),
    PROTOCOL_ERROR("PROTOCOL_ERROR"),
    AGENT_REQUEST_FAILED("AGENT_REQUEST_FAILED"),
    ATTACHMENT_READ_FAILED("ATTACHMENT_READ_FAILED"),
    AGENT_MEDIA_REJECTED("AGENT_MEDIA_REJECTED"),
    MODEL_REQUEST_REJECTED("MODEL_REQUEST_REJECTED"),
    APPROVAL_UNSUPPORTED("APPROVAL_UNSUPPORTED"),
}
data class CancelSubmissionResult(val success: Boolean)
data class PendingSubmissionIntent(
    val intentId: SubmitIntentId,
    val clientMessageId: ClientMessageId,
    val draftRevision: Long,
    val text: String,
    val attachments: List<AttachmentDraftId> = emptyList(),
)

enum class CommandTrigger(val prefix: Char) { SLASH('/'), SKILL('$') }

data class AgentCommand(
    val command: String,
    val description: String,
    val argumentHint: String? = null,
    val trigger: CommandTrigger = if (command.startsWith("$")) CommandTrigger.SKILL else CommandTrigger.SLASH,
    val remoteAction: Boolean = false,
)

/** 一类目录读取失败时，另一类仍可独立展示。 */
enum class SkillAvailability { UNSUPPORTED, NEEDS_SESSION, EMPTY, FAILED }

data class AgentCommandCatalog(
    val version: CatalogVersion,
    val commands: List<AgentCommand>,
    val skillAvailability: SkillAvailability? = null,
    val skillsTruncated: Boolean = false,
    val skillFailure: String? = null,
)

enum class AgentCommandResultKind {
    STATUS, PERMISSION, FORK, GOAL, GOAL_CLEARED, NO_GOAL, DIFF, NO_DIFF, NOT_GIT, BINARY_DIFF,
    REVIEW_STARTED, COMPACT_STARTED, SKILLS,
}

/** 状态与目标按字段交付，正文可以包含任意换行。 */
data class AgentCommandResult(
    val kind: AgentCommandResultKind,
    val detail: String = "",
    val truncated: Boolean = false,
    val status: String = "",
    val model: String = "",
    val permission: String = "",
)

data class MirrorScope(
    val profileId: String,
    val gatewayId: String,
    val accountId: String,
    val installId: String,
)

interface MirrorSession

/** 持久事件读取者负责恢复历史；已有本地快照无需再并发请求完整历史。 */
interface EventSynchronizedHistory {
    fun observesHistory(conversationId: String): Boolean
}

/**
 * Optional recovery port for a request whose HTTP result is unknown.
 * Implementations must query the Gateway by the original client message ID
 * before a retry; callers must never infer that a lost response means failure.
 */
interface MessageOutcomeQuery {
    suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage?

    /** 重发前只允许把确实查无记录表示为空。隐藏正文或中断核对都不构成重发许可。 */
    suspend fun queryForRetry(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? =
        queryMessage(conversationId, clientMessageId)
}

/** 每一页都必须属于同一目录版本，游标过期时整次重读。 */
suspend fun ConversationRepository.completeConversations(scope: ConversationScope): ConversationPage {
    repeat(3) { attempt ->
        runCatching { readConversationPages(scope) }.fold(
            onSuccess = { return it },
            onFailure = { cause ->
                if (cause is kotlinx.coroutines.CancellationException || cause !is Exception) throw cause
                if (attempt == 2 || !cause.message.orEmpty().contains("CURSOR_EXPIRED")) throw cause
            },
        )
    }
    error("CONVERSATIONS_RESYNC_FAILED")
}

private suspend fun ConversationRepository.readConversationPages(scope: ConversationScope): ConversationPage {

    val conversations = linkedMapOf<String, ConversationSummary>()
    val cursors = mutableSetOf<String>()
    var cursor: String? = null
    var revision: Long? = null
    var first = true
    var authoritative = true

    do {
        val page = listConversations(scope, PageRequest(cursor, 100))
        if (!first && page.snapshotRevision != revision) error("CURSOR_EXPIRED")
        first = false
        revision = page.snapshotRevision
        authoritative = authoritative && page.authoritative
        page.conversations.forEach { conversations[it.id.value] = it }
        cursor = page.nextCursor
        check(cursor == null || cursors.add(cursor)) { "CONVERSATIONS_CURSOR_CYCLE" }
    } while (cursor != null)
    return ConversationPage(conversations.values.toList(), null, revision, authoritative)

}

interface AgentCommandCatalogRepository {
    /** 由载体认领的控制命令必须走专用接口，不能混为普通消息。 */
    fun handlesCommand(text: String): Boolean = false
    fun commandError(text: String): String? = null
    fun commandMatcher(): (String) -> Boolean = ::handlesCommand

    suspend fun execute(conversationId: String, text: String): AgentCommandResult = error("COMMAND_UNSUPPORTED")

    suspend fun get(gatewayId: String, languageCode: String): AgentCommandCatalog

    suspend fun get(gatewayId: String, languageCode: String, conversationId: String?): AgentCommandCatalog =
        get(gatewayId, languageCode)

    /** 仅在用户输入命令时允许为当前会话按需加载原生目录。 */
    suspend fun forInput(gatewayId: String, languageCode: String, conversationId: String?): AgentCommandCatalog =
        get(gatewayId, languageCode, conversationId)

    fun observe(gatewayId: String, conversationId: String?): Flow<AgentCommandCatalog> = emptyFlow()
}

/** 已提交文件只能在原端点、工作区、会话与授权主体下复用。连接身份仅约束未知 commit 的回执恢复。 */
data class RemoteAttachmentUpload(
    val authority: String,
    val conversationId: String,
    val uploadId: String,
    val connectionId: String,
    val connectionGeneration: Long,
    val phase: RemoteAttachmentUploadPhase,
    val sizeBytes: Long,
    val sha256Hex: String,
    val path: String? = null,
    val name: String? = null,
)
enum class RemoteAttachmentUploadPhase { PREPARING, COMMIT_UNKNOWN, CONFIRMED }

data class RecoveredAttachmentDraft(val draft: AttachmentDraft, val content: StagedAttachmentContent, val remoteId: String?,
    val clientAttachmentId: String? = null, val remoteUpload: RemoteAttachmentUpload? = null)
interface AttachmentDraftRecoveryStore {
    fun load(): List<RecoveredAttachmentDraft>
    fun save(records: List<RecoveredAttachmentDraft>)
}

interface AttachmentDraftCoordinator {
    fun restoredDrafts(): List<AttachmentDraft> = emptyList()
    suspend fun prepare(selection: LocalAttachmentSelection): AttachmentDraft
    suspend fun armSubmission(draftId: String, revision: Long): PendingSubmissionIntent
    suspend fun cancelSubmission(intentId: String): CancelSubmissionResult
    fun observe(draftId: String): Flow<AttachmentDraftState>
    fun retry(draftId: String)
    suspend fun discard(draftId: String)
    /** 远端受理且历史原件保存成功后，释放上传临时内容。 */
    suspend fun releaseAfterSubmit(draftId: String)
    /** 使用已核验的本地源保存历史原件，成功后才可释放上传暂存。 */
    suspend fun archiveSubmitted(conversationId: String, draftId: String, media: HistoricalMediaPort) {
        error("ATTACHMENT_ARCHIVE_UNAVAILABLE")
    }
    /** 重建本地上传源，不代表重新上传、重新确认或重新发送消息。 */
    suspend fun ensureSubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort) {
        error("ATTACHMENT_RECOVERY_UNAVAILABLE")
    }
    /** 仅供用户明确重试；等待本次远端核验/上传结束，不发送消息。 */
    suspend fun retrySubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort): AttachmentDraft =
        error("ATTACHMENT_RECOVERY_UNAVAILABLE")
    fun remoteAttachmentId(draftId: String): String?
}

interface ConversationMirrorStore {
    suspend fun open(scope: MirrorScope): MirrorSession
    suspend fun lock(scope: MirrorScope)
    suspend fun wipeForUnpairing(scope: MirrorScope)
    suspend fun wipeForLocalAccountRemoval(scope: MirrorScope)
}

/** 同帧发布宿主轮次身份与状态。停止只使用宿主已签发的轮次身份。 */
data class GenerationSnapshot(
    val generationId: String?,
    val state: GenerationState,
    val conversationId: String? = null,
    val failure: ConversationFailure? = null,
    /** 宿主已核实当前会话没有活跃轮次；默认空闲和仓储解绑都缺少这个事实。 */
    val idleConfirmed: Boolean = false,
)

interface GenerationTracker {
    val generationId: kotlinx.coroutines.flow.StateFlow<String?>
    val generationState:kotlinx.coroutines.flow.StateFlow<GenerationState>? get()=null
    val generationSnapshot: kotlinx.coroutines.flow.StateFlow<GenerationSnapshot>? get()=null
}

/** 镜像事件提交屏障；供工作台在消费终态快照前等待已入队的镜像持久化与事件投递完成。 */
interface EventCommitBarrier {
    suspend fun awaitPendingEventCommits()
}

data class HistoricalMediaMetadata(val conversationId:String,val attachmentId:String,val filename:String,val mediaType:String,
    val sizeBytes:Long,val sha256:String,val remoteAvailable:Boolean,val estimatedLocalBytes:Long,
    val sourceVersion: String? = null)
/** 正文权威提交后产生的媒体变更；没有单条修订的删除是永久屏障。 */
data class HistoricalMediaTransition(val conversationId: String, val messageId: String, val revision: Long?,
    val attachmentIds: List<String>, val deleted: Boolean) {
    init { require(revision == null || revision >= 0); require(deleted || revision != null) }
}
/** 内容身份与已确认修订水位分离；只有同一修订域的水位才能比较。 */
data class HistoricalMediaReferenceState(val contentVersion: String, val revisionDomain: String? = null, val highestRevision: Long? = null)

/** 已认证的原件数据源；只解析服务端确认的附件引用，不接收任意 URL 或文件路径。 */
interface HistoricalMediaSource {
    fun checkCurrent()
    /** 已认证历史引用的内容版本；补全下载数据不会改变版本。 */
    fun referenceVersion(conversationId: String, attachmentId: String): String? = null
    fun referenceState(conversationId: String, attachmentId: String): HistoricalMediaReferenceState? =
        referenceVersion(conversationId, attachmentId)?.let { HistoricalMediaReferenceState(it) }
    /** 已确认引用自带的完整性；缺少摘要时不能借此认领已有原件。 */
    fun knownMetadata(conversationId: String, attachmentId: String): HistoricalMediaMetadata? = null
    fun observeReferenceVersions(observer: (String, String, String) -> Unit): AutoCloseable = AutoCloseable {}
    /** 与新引用提交共用围栏，旧原件不能跨过更新后再发布。 */
    fun <T> withReferenceVersion(conversationId: String, attachmentId: String, expected: String?, commit: () -> T): T {
        check(referenceVersion(conversationId, attachmentId) == expected) { "REMOTE_MEDIA_REFERENCE_CHANGED" }
        return commit()
    }
    /** 上游未声明摘要时 sha256 为空；持久缓存必须在完整读取后计算真实摘要。 */
    suspend fun metadata(conversationId: String, attachmentId: String): HistoricalMediaMetadata
    suspend fun consumeOriginal(metadata: HistoricalMediaMetadata, consume: (InputStream) -> Unit)
}

interface HistoricalMediaPort {
    /** 只从已持久消息的明确长度及摘要恢复旧原件，默认不认领未知来源。 */
    suspend fun restoreKnownOriginal(conversationId: String, attachmentId: String, sizeBytes: Long, sha256: String): Boolean = false
    suspend fun metadata(conversationId:String,attachmentId:String):HistoricalMediaMetadata
    suspend fun retain(metadata:HistoricalMediaMetadata)
    fun isRetained(attachmentId:String):Boolean
    fun preview(attachmentId:String):ByteArray?
    fun remove(attachmentId:String)
    fun remove(conversationId: String, attachmentId: String) = remove(attachmentId)
    suspend fun localMetadata(conversationId: String, attachmentId: String): HistoricalMediaMetadata? = null
    suspend fun ensureLocal(conversationId: String, attachmentId: String): HistoricalMediaMetadata =
        metadata(conversationId, attachmentId).also { retain(it) }
    suspend fun archiveSubmitted(conversationId: String, attachmentId: String, filename: String, mediaType: String,
        content: AttachmentContentSource, sizeBytes: Long, sha256: String, localDraftId: String? = null) {
        error("ATTACHMENT_ARCHIVE_UNAVAILABLE")
    }
    suspend fun submittedMetadata(conversationId: String, localDraftId: String): HistoricalMediaMetadata? = null
    suspend fun submittedDraftIds(conversationId: String, attachmentId: String): List<String> = emptyList()
    suspend fun openOriginal(conversationId: String, attachmentId: String): InputStream = error("LOCAL_MEDIA_UNAVAILABLE")
    fun preview(conversationId: String, attachmentId: String): ByteArray? = preview(attachmentId)
    suspend fun applyTransition(transition: HistoricalMediaTransition) { error("MEDIA_REVISION_UNSUPPORTED") }
    /** 在任何等待或读取之前取得原件代数；删除、恢复和账号清理都会使旧值失效。 */
    fun originalEpoch(conversationId: String, attachmentId: String): String = error("MEDIA_REVISION_UNSUPPORTED")
    /** 与媒体变更共用提交锁，保证最终发布不能跨越已接受的删除或恢复。 */
    fun <T> withOriginalEpoch(conversationId: String, attachmentId: String, epoch: String, commit: () -> T): T =
        error("MEDIA_REVISION_UNSUPPORTED")
}

data class AttachmentDownloadResult(val uri: String, val filename: String, val recoveryWarningCode: String? = null)
interface AttachmentDownloadPort {
    suspend fun download(conversationId: String, attachmentId: String): AttachmentDownloadResult
}

/** 已保存的未确认创建只查询回执；调用此端口不能隐式重新 POST。 */
interface ConversationCreationRecovery {
    suspend fun recoverConversationCreation(scope: ConversationScope, clientConversationId: String): Conversation
}

/** 原生创建的发送围栏；回调必须在真正连接前完成持久提交。 */
interface ConversationCreationDispatch {
    suspend fun createConversation(scope: ConversationScope, clientConversationId: String,
        beforeDispatch: suspend () -> Unit): Conversation
}
