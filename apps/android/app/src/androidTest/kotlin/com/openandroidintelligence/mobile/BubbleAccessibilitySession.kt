package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow

/** 系统气泡的真实控制器与固定本地历史。无障碍检查不访问设备上的真实账号。 */
internal class BubbleAccessibilitySession : AutoCloseable {
    private val job = SupervisorJob()
    private val history = BubbleAccessibilityHistory()
    val controller = WorkbenchController(
        CoroutineScope(job + Dispatchers.Unconfined), history, history,
        { ConversationScope("profile", "gateway", "account", "installation") },
        supportsApprovalCards = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        mediaDispatcher = Dispatchers.Unconfined,
    ).apply { openThread("planning") }
    val pickers = ConversationAttachmentPickers(camera = {}, gallery = {}, document = {}, receive = { false }, paste = {})

    override fun close() {
        controller.close()
        job.cancel()
    }
}

internal class BubbleAccessibilityHistory : ConversationRepository, AgentCommandCatalogRepository {
    override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("local"), emptyList())
    override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
    override suspend fun timeline(conversationId: String, page: PageRequest) =
        TimelinePage(listOf(TimelineMessage("answer", "assistant", listOf(MessagePart.Text("上午去美术馆。")), 0L)), null)
    override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("意外创建会话")
    override suspend fun submitBatch(batch: MessageBatch) = error("意外发送一批消息")
    override suspend fun submitMessage(message: OutgoingMessage) = error("意外发送消息")
    override suspend fun cancelGeneration(generationId: String, requestId: String) = error("意外停止生成")
}
