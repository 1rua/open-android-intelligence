package com.openandroidintelligence.mobile.e2e

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.MessageTimeline
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.robolectric.Shadows.shadowOf
import org.robolectric.fakes.BaseCursor

// 用可控制的生成状态和历史消息驱动真实会话控制器。
internal class FakeWorkbenchGateway(
    var timelineMessages: List<TimelineMessage> = emptyList(),
) : ConversationRepository, GenerationTracker, MessageOutcomeQuery {
    override val generationId = MutableStateFlow<String?>(null)
    override val generationState = MutableStateFlow(GenerationState.IDLE)

    override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
        ConversationPage(emptyList(), null)
    override suspend fun timeline(conversationId: String, page: PageRequest) =
        TimelinePage(timelineMessages, null)
    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
        Conversation(ConversationId("conv_test"), "", 0)
    override suspend fun submitMessage(message: OutgoingMessage) =
        MessageAcceptance("msg_test", message.clientMessageId.value)
    override suspend fun submitMessage(conversationId: String, message: OutgoingMessage) =
        MessageAcceptance("msg_test", message.clientMessageId.value)
    override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
    override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
    override suspend fun cancelGeneration(generationId: String, requestId: String) =
        CancelGenerationResult(CancelGenerationOutcome.CANCELLED)
    override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId) = MessageReceipt.NotFound
}

private class FakeAttachmentCoordinator : AttachmentDraftCoordinator {
    override suspend fun prepare(selection: LocalAttachmentSelection): AttachmentDraft =
        AttachmentDraft(AttachmentDraftId("draft_voice"), selection.filename, selection.mediaType, 100L, "hash", AttachmentState.VERIFIED)
    override suspend fun armSubmission(draftId: String, revision: Long) =
        PendingSubmissionIntent(SubmitIntentId("intent"), ClientMessageId("client"), revision, "")
    override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
    override fun observe(draftId: String) =
        MutableStateFlow(AttachmentDraftState(AttachmentDraftId(draftId), AttachmentState.VERIFIED))
    override fun retry(draftId: String) = Unit
    override suspend fun discard(draftId: String) = Unit
    override suspend fun releaseAfterSubmit(draftId: String) = Unit
    override fun remoteAttachmentId(draftId: String) = "remote_$draftId"
}

internal fun createWorkbenchController(scope: CoroutineScope, gateway: FakeWorkbenchGateway): WorkbenchController =
    WorkbenchController(
        scope = scope,
        repository = gateway,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        scopeFactory = { ConversationScope("profile", "gateway", "account", "install") },
        attachmentCoordinator = FakeAttachmentCoordinator(),
        allowSending = true,
        restoreLastThread = false,
    )

internal fun assistantEntry(
    key: String = "msg_e2e",
    text: String = "",
    streaming: Boolean = false,
    reasoning: List<MessageReasoning> = emptyList(),
    attachments: List<TimelineAttachment> = emptyList(),
) = TimelineEntry(
    key = key,
    sender = "assistant",
    text = text,
    isUser = false,
    timestamp = System.currentTimeMillis(),
    pendingAcceptance = false,
    batchGroupId = null,
    attachments = attachments,
    isStreaming = streaming,
    reasoning = reasoning,
)

internal fun ComposeContentTestRule.showTimeline(entry: TimelineEntry, generation: GenerationState) {
    setContent {
        MaterialTheme {
            MessageTimeline(entries = listOf(entry), generation = generation)
        }
    }
}

// 模拟系统选图返回的文件名和字节流，图片由 Android 编码器生成。
internal fun Context.registerTestImage(uriString: String, width: Int, height: Int, mimeType: String): Uri {
    val uri = Uri.parse(uriString)
    val shadowResolver = shadowOf(contentResolver)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val output = ByteArrayOutputStream()
    val format = when {
        mimeType.contains("jpeg") || mimeType.contains("jpg") -> Bitmap.CompressFormat.JPEG
        else -> Bitmap.CompressFormat.PNG
    }
    check(bitmap.compress(format, 90, output))
    val bytes = output.toByteArray()
    bitmap.recycle()

    shadowResolver.registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
    shadowResolver.setCursor(
        uri,
        object : BaseCursor() {
            override fun moveToFirst() = true
            override fun getColumnIndex(columnName: String) =
                if (columnName == OpenableColumns.DISPLAY_NAME) 0 else -1
            override fun getString(columnIndex: Int) = "test_image.${mimeType.substringAfter('/')}"
            override fun close() = Unit
        },
    )
    return uri
}
