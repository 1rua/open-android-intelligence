package com.openandroidintelligence.conversation.ports

import com.openandroidintelligence.conversation.model.*
import kotlinx.coroutines.flow.Flow

/** 先保存与创建号对应的预选和当前结果，再由工作台保存原稿，最后补齐尚在途的回执。 */
class DraftCreationCheckpoint(
    val persistSelection: suspend () -> Unit,
    val awaitReceipt: (suspend () -> Unit)? = null,
) {
    suspend operator fun invoke() {
        persistSelection()
        if (awaitReceipt != null) {
            awaitReceipt()
            persistSelection()
        }
    }
}

interface ConversationRepository {
    suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage
    /** 点击时按创建号交接预选。工作台不可在保存原稿前等待远端回执。 */
    fun captureDraftCreationSettings(clientConversationId: String): DraftCreationCheckpoint? = null
    suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation
    /** 脱离当前空白草稿的独立建会话（如晚到附件或已离页失败原稿重试），不得争抢或覆盖当前草稿锁与预选。 */
    suspend fun createIsolatedConversation(scope: ConversationScope, clientConversationId: String): Conversation =
        createConversation(scope, clientConversationId)
    suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage
    /** 只支持旧快照的适配器继续原子交付完整快照。渐进式载体从最近窗口实现此方法。 */
    suspend fun readRecentHistory(conversationId: String): TimelinePage = completeTimeline(conversationId)
    suspend fun readOlderHistory(conversationId: String, cursor: String): TimelinePage =
        timeline(conversationId, PageRequest(cursor))
    /** 只有核验过空闲回执的仓储可以确认该回执的本地修订。 */
    fun isIdleGenerationReceiptCurrent(conversationId: String, revision: Long): Boolean = false
    suspend fun submitBatch(batch: MessageBatch): BatchAcceptance
    /** 延时发送绑定原会话，切换会话后仍投递到原目标。 */
    suspend fun submitBatch(conversationId: String, batch: MessageBatch): BatchAcceptance =
        submitBatch(batch.copy(clientConversationId = conversationId))
    suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance
    /** 在途发送绑定原会话，旧实现可以继续委托给原入口。 */
    suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance =
        submitMessage(message)
    /** 将补充文本送入指定的进行中轮次。 */
    suspend fun steerMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance =
        error("STEERING_UNSUPPORTED")
    suspend fun pendingDeliveries(conversationId: String): List<PendingDelivery> = emptyList()
    suspend fun retryPendingDeliveries(conversationId: String): Unit = Unit
    suspend fun retryAllPendingDeliveries(): Unit = Unit
    fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent>
    suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult
    /** 按会话取消生成，默认实现沿用旧适配器的取消入口。 */
    suspend fun cancelGeneration(
        conversationId: String,
        generationId: String,
        requestId: String,
    ): CancelGenerationResult = cancelGeneration(generationId, requestId)
    suspend fun updateTitle(conversationId: String, title: String): Boolean = false

    suspend fun readOrganization(): ConversationOrganization = error("CONVERSATION_MANAGEMENT_UNSUPPORTED")
    /** 当 [expectedRevision] 与当前修订一致时，服务端才提交完整状态。 */
    suspend fun updateOrganization(expectedRevision: Long, organization: ConversationOrganization): ConversationOrganization =
        error("CONVERSATION_MANAGEMENT_UNSUPPORTED")
    suspend fun setArchived(conversationId: String, archived: Boolean): Unit = error("CONVERSATION_MANAGEMENT_UNSUPPORTED")
    suspend fun deleteConversation(conversationId: String): Unit = error("CONVERSATION_MANAGEMENT_UNSUPPORTED")

    /** 返回会话的权威元数据。返回空值时，调用方从会话列表取得标题和时间。 */
    suspend fun readConversation(conversationId: String): Conversation? = null

    /** 通过独立入口提交审批决定，默认明确返回不支持。 */
    suspend fun submitApprovalDecision(
        approvalId: ApprovalId,
        choice: ApprovalChoice,
    ): ApprovalSubmissionResult =
        ApprovalSubmissionResult(
            outcome = ApprovalSubmissionOutcome.UNSUPPORTED,
        )

    /** 只观察当前会话的问答状态。有操作权限的请求由实时仓储维护。 */
    fun observeAgentQuestions(conversationId: String): Flow<List<AgentQuestionCard>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    suspend fun submitQuestionAction(
        conversationId: String,
        questionId: AgentQuestionId,
        action: AgentQuestionAction,
    ): Boolean = false

    /** 返回 Host 上等待审批的文本形式提示。 */
    suspend fun pendingApprovalFallbacks(conversationId: String): List<VerifiedConversationEvent.ApprovalTextFallback> =
        emptyList()
}
