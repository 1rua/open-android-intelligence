package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.AttachmentDownloadState
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.conversation.voice.formatVoiceDuration
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 消息时间线的列表容器。视觉规范严格遵循设计系统与产品规格（2026-10-21 §5.1）：
 * 1. 助手与用户消息各自按内容测量，正文气泡保留长文本与 Markdown 的宽度上限；
 * 2. 用户消息：右对齐气泡，`surfaceContainerHigh` + `onSurface`，20dp 圆角、尾部方向角 4dp；
 * 3. 元数据：时间与状态统一 `AppTextStyles.MonoSmall` + `onSurfaceVariant`，状态用文字表达，
 *    等待用 warning、失败才用 error —— 颜色永远不是唯一信号；
 * 4. Markdown 代码块：深色圆角容器、语言标签、独立复制代码按钮、横向自由滚动与等宽字体。
 *
 * @param onDecide 提交一次结构化审批决策，走它自己的端点（§7.2）。决策与被按下卡片的
 *   标识一起传递，因此一组行可以共用同一个回调而不丢失回答的是哪张审批。无法渲染的
 *   卡片不调用此回调，而是在文本降级行中明确要求用户手动回复宿主命令。
 */
@Composable
fun MessageTimeline(
    entries: List<TimelineEntry>,
    onDecide: (approvalId: String, choice: ApprovalChoice) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    generation: GenerationState? = null,
    ready: Boolean = true,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary> = emptyMap(),
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
) {
    val displayItems = rememberTimelineDisplayItems(
        entries = entries,
        generation = generation,
        turnFileChangesByGeneration = turnFileChangesByGeneration,
    )
    val timing = rememberExecutionTimingStore(threadId = null)
    val presentations = rememberStreamingPresentations(entries, owner = null, generation = generation)
    val toolCardRevealTracker = LocalToolCardRevealTracker.current ?: rememberToolCardRevealTracker(
        threadId = null,
        displayItems = displayItems,
        ready = ready,
    )
    AttachmentPreviewHost(
        attachments = entries.flatMap { it.attachments },
        onDownload = onDownloadAttachment,
        onRequestOriginal = onRequestOriginalAttachment,
        modifier = modifier.fillMaxWidth(),
    ) { openPreview ->
        FileDiffSheetHost(
            useModalBottomSheet = true,
            modifier = Modifier.fillMaxWidth(),
        ) { openHostFileDiff ->
            val resolvedOpenFileDiff = onOpenFileDiff ?: openHostFileDiff
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Dimensions.TimelineSpacing),
            ) {
                displayItems.forEach { item ->
                    key(item.key) {
                        TimelineDisplayRow(
                            item = item,
                            onDecide = onDecide,
                            timing = timing,
                            presentations = presentations,
                            toolCardRevealTracker = toolCardRevealTracker,
                            onDownloadAttachment = onDownloadAttachment,
                            onRequestOriginalAttachment = onRequestOriginalAttachment,
                            onOpenAttachmentPreview = openPreview,
                            onOpenFileDiff = resolvedOpenFileDiff,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 时间线中的一行：审批请求独占一行渲染卡片，其余条目按消息方向分派。
 *
 * 卡片把自身的 approvalId 绑定进 [onDecide]，容器因此不必再解构条目：
 * 被按下的那张卡片就是被回答的那张审批（§7.2）。
 */
@Composable
fun TimelineRow(
    entry: TimelineEntry,
    onDecide: (String, ApprovalChoice) -> Unit,
    presentations: StreamingPresentationRegistry? = null,
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenAttachmentPreview: ((String) -> Unit)? = null,
    turnFileChanges: TurnFileChangeSummary? = null,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
) {
    if (entry.failureDiagnostic) {
        ConversationFailureRow(entry.key, entry.failure, modifier, entry.messageStatusErrorCode)
        return
    }
    val approval = entry.approval
    if (approval != null) {
        // A request the Gateway made, not something anyone said: it owns
        // a row of its own so message folding never touches it.
        ApprovalCard(
            state = approval,
            onDecide = { choice -> onDecide(approval.request.approvalId.value, choice) },
            modifier = modifier.fillMaxWidth(),
        )
    } else if (entry.isUser) {
        UserMessageBubble(
            entry = entry,
            modifier = modifier,
            onDownloadAttachment = onDownloadAttachment,
            onRequestOriginalAttachment = onRequestOriginalAttachment,
            onOpenAttachmentPreview = onOpenAttachmentPreview,
        )
    } else if (
        entry.systemThreadId != null ||
        entry.executionFact ||
        ContextInjectionFilter.classifySender(entry.sender) == ContextInjectionFilter.SenderRole.ASSISTANT
    ) {
        AssistantMessageRow(
            entry = entry,
            presentations = presentations,
            onDownloadAttachment = onDownloadAttachment,
            onRequestOriginalAttachment = onRequestOriginalAttachment,
            onOpenAttachmentPreview = onOpenAttachmentPreview,
            turnFileChanges = turnFileChanges,
            onOpenFileDiff = onOpenFileDiff,
            modifier = modifier.semantics {
                contentDescription = "OaiMessage:${entry.key}:${if (entry.isStreaming) "streaming" else "completed"}"
            },
        )
    }
    // 缺失或非对话角色（system/developer/context/tool/unknown）在非本地特殊卡片场景下严禁退化渲染为助手气泡
}

/**
 * 用户气泡：`surfaceContainerHigh`（"用户说的内容"这一层），不再是 secondaryContainer。
 * 尾部方向角（右下）压到 4dp，其余三角 20dp —— 方向感来自形状，不靠第二个强调色。
 */
@Composable
private fun UserMessageBubble(
    entry: TimelineEntry,
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenAttachmentPreview: ((String) -> Unit)? = null,
) {
    val failed = entry.submissionFailureCode != null || entry.messageStatus == AgentMessageStatus.FAILED
    val fileMetadataVisible = entry.attachments.any { !it.isImage }
    MessageRowLayout(isUser = true, modifier = modifier) {
        MessageAttachments(
            attachments = entry.attachments,
            onDownload = onDownloadAttachment,
            onRequestOriginal = onRequestOriginalAttachment,
            onOpenPreview = onOpenAttachmentPreview,
            fileMetadata = if (fileMetadataVisible) { { MessageMetadata(entry, failed) } } else null,
        )
        if (entry.text.isNotBlank()) {
            MessageBubble(isUser = true, messageKey = entry.key) {
                SelectionContainer {
                    Text(text = entry.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        if (!fileMetadataVisible) MessageMetadata(entry, failed)

        // 复制按钮放在气泡外侧下方：只复制原文，不改变气泡本身的排版与高度。
        if (entry.text.isNotBlank()) {
            MessageCopyAction(
                messageKey = entry.key,
                text = entry.text,
                modifier = Modifier.padding(top = Dimensions.SpaceTiny),
            )
        }
    }
}

/**
 * 用户与助手行宽策略分离：
 * - 用户消息：右对齐，保持 `0.86f` 比例与 [Dimensions.MessageWidth] 上限；
 * - 助手消息与过程/工具卡片：全宽铺满可用阅读区，与工具卡片左右严格对齐。
 */
@Composable
private fun MessageRowLayout(
    isUser: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (isUser) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
            // Use ordinary layout nodes so expandable step cards can remeasure
            // the bubble directly, without a subcomposition in the animated parent.
            Box(Modifier.fillMaxWidth(Dimensions.MessageWidthFraction), contentAlignment = Alignment.TopEnd) {
                Column(
                    modifier = Modifier.widthIn(max = Dimensions.MessageWidth),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                    content = content,
                )
            }
        }
    } else {
        Column(
            modifier = modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            content = content,
        )
    }
}

@Composable
private fun MessageBubble(
    isUser: Boolean,
    messageKey: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.testTag("message-bubble:$messageKey"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(
            topStart = AppRadius.Bubble,
            topEnd = AppRadius.Bubble,
            bottomStart = if (isUser) AppRadius.Bubble else AppRadius.ExtraSmall,
            bottomEnd = if (isUser) AppRadius.ExtraSmall else AppRadius.Bubble,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceCompact),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            content = content,
        )
    }
}

internal fun messageStatusResource(status: AgentMessageStatus, errorCode: AgentMessageErrorCode?): Int = when (status) {
    AgentMessageStatus.QUEUED -> UiR.string.conv_timeline_status_queued
    AgentMessageStatus.DELIVERED -> UiR.string.conv_timeline_status_delivered
    AgentMessageStatus.COMPLETED -> UiR.string.conv_timeline_status_completed
    AgentMessageStatus.FAILED -> when (errorCode) {
        AgentMessageErrorCode.AGENT_UNAVAILABLE -> UiR.string.conv_timeline_err_agent_unavailable
        AgentMessageErrorCode.INVALID_MESSAGE -> UiR.string.conv_timeline_err_invalid_message
        AgentMessageErrorCode.UNSUPPORTED_CAPABILITY -> UiR.string.conv_timeline_err_unsupported_capability
        AgentMessageErrorCode.PROTOCOL_ERROR -> UiR.string.conv_timeline_err_protocol_error
        AgentMessageErrorCode.ATTACHMENT_READ_FAILED -> UiR.string.conv_timeline_err_attachment_read_failed
        AgentMessageErrorCode.AGENT_MEDIA_REJECTED -> UiR.string.conv_timeline_err_agent_media_rejected
        AgentMessageErrorCode.MODEL_REQUEST_REJECTED -> UiR.string.conv_timeline_err_model_request_rejected
        AgentMessageErrorCode.APPROVAL_UNSUPPORTED -> UiR.string.conv_timeline_err_approval_fallback
        AgentMessageErrorCode.AGENT_REQUEST_FAILED, null -> UiR.string.conv_failure_no_detail
    }
}

@Composable
private fun messageStatusLabel(status: AgentMessageStatus, errorCode: AgentMessageErrorCode?): String {
    val resource = messageStatusResource(status, errorCode)
    val text = stringResource(resource)
    return if (status == AgentMessageStatus.FAILED && resource != UiR.string.conv_failure_no_detail) {
        stringResource(UiR.string.conv_timeline_status_failed_prefix, text)
    } else text
}

@Composable
internal fun ConversationFailureRow(
    key: String,
    failure: ConversationFailure?,
    modifier: Modifier = Modifier,
    legacyCode: AgentMessageErrorCode? = null,
    subscription: Boolean = false,
) {
    val fields = remember(failure) {
        listOfNotNull(failure?.message, failure?.reason, failure?.details, failure?.rawText)
            .filter { it.isNotBlank() }.distinct()
    }
    val code = failure?.code?.takeIf { it.isNotBlank() && it !in fields }
    val fullText = remember(fields, code) { (fields + listOfNotNull(code)).joinToString("\n\n") }
    val fallback = when {
        failure?.origin == ConversationFailureOrigin.LOCAL_TRANSPORT -> stringResource(UiR.string.conv_failure_local_transport)
        subscription -> stringResource(UiR.string.conv_failure_subscription)
        legacyCode != null && legacyCode != AgentMessageErrorCode.AGENT_REQUEST_FAILED ->
            messageStatusLabel(AgentMessageStatus.FAILED, legacyCode)
        else -> stringResource(UiR.string.conv_failure_no_detail)
    }
    val preview = fields.firstOrNull() ?: fallback
    val clipboard = LocalClipboardManager.current
    var detailsOpen by rememberSaveable(key) { mutableStateOf(false) }
    val copyLabel = stringResource(UiR.string.conv_failure_copy)
    val copyText = fullText.ifBlank { fallback }
    MessageRowLayout(isUser = false, modifier = modifier.testTag("conversation-failure:$key")) {
        Text(
            text = preview,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (failure?.origin == ConversationFailureOrigin.LOCAL_TRANSPORT && fields.isNotEmpty()) {
            Text(fallback, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
        }
        if (fullText.isNotBlank()) {
            Row {
                TextButton(onClick = { detailsOpen = true }) { Text(stringResource(UiR.string.conv_failure_details)) }
                TextButton(onClick = { clipboard.setText(AnnotatedString(copyText)) }) { Text(copyLabel) }
            }
        }
    }
    if (detailsOpen) {
        AlertDialog(
            onDismissRequest = { detailsOpen = false },
            shape = RoundedCornerShape(AppRadius.Card),
            title = { Text(stringResource(UiR.string.conv_failure_details)) },
            text = {
                SelectionContainer(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(copyText, modifier = Modifier.testTag("conversation-failure-full-text"))
                }
            },
            confirmButton = {
                TextButton(onClick = { clipboard.setText(AnnotatedString(copyText)) }) { Text(copyLabel) }
            },
            dismissButton = {
                TextButton(onClick = { detailsOpen = false }) { Text(stringResource(UiR.string.conv_failure_close)) }
            },
        )
    }
}

@Composable
private fun AttachmentFallbackChip(filename: String, isImage: Boolean) {
    Surface(
        shape = RoundedCornerShape(AppRadius.Small),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = if (isImage) Icons.Default.Image else Icons.AutoMirrored.Filled.InsertDriveFile,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Text(
                text = filename,
                style = MaterialTheme.typography.labelSmall,
                maxLines = if (isImage) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 宿主级大图预览槽。
 *
 * 预览 id 与唯一的 [AttachmentLightbox] 都放在 Lazy 列表外：列表项因折叠换 key、
 * 流式自动滚底或回收时，用户正在看的大图不会跟着消失；按 id 从最新附件列表里
 * 取对象，保存/原图状态仍能实时刷新。
 */
@Composable
fun AttachmentPreviewHost(
    attachments: List<TimelineAttachment>,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable (openPreview: (String) -> Unit) -> Unit,
) {
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = openId?.let { id -> attachments.firstOrNull { it.draftId == id } }
    LaunchedEffect(openId, selected) {
        // 消息被删除/切换会话后附件不复存在：关闭预览，而不是继续显示旧对象。
        if (openId != null && selected == null) openId = null
    }
    Box(modifier) {
        content { id -> openId = id }
    }
    if (selected != null) {
        AttachmentLightbox(
            attachment = selected,
            onDismiss = { openId = null },
            onDownload = onDownload,
            onRequestOriginal = onRequestOriginal,
        )
    }
}

/** 所有发送者和附件身份都走同一入口；图片与普通文件分别呈现。 */
@Composable
private fun MessageAttachments(
    attachments: List<TimelineAttachment>,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)?,
    onOpenPreview: ((String) -> Unit)? = null,
    fileMetadata: (@Composable () -> Unit)? = null,
) {
    attachments.forEachIndexed { index, attachment ->
        HistoricalAttachmentCard(
            attachment = attachment,
            onDownload = onDownload,
            onRequestOriginal = onRequestOriginal,
            onOpenPreview = onOpenPreview,
            fileMetadata = fileMetadata.takeIf { index == attachments.indexOfLast { !it.isImage } },
        )
    }
}

/**
 * 附件卡分流：
 * - 图片：气泡内只保留图片本身（文件名与下载按钮都已移除），点击进入全屏预览；
 * - 语音：文件名 + 时长芯片，不提供大图预览；
 * - 其它文件：保留文件名、本地/下载状态与下载按钮，PDF 等仍可保存。
 */
@Composable
fun HistoricalAttachmentCard(
    attachment: TimelineAttachment,
    onDownload: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    onRequestOriginal: ((String) -> Unit)? = null,
    onOpenPreview: ((String) -> Unit)? = null,
    showCaption: Boolean = false,
    fileMetadata: (@Composable () -> Unit)? = null,
) {
    when {
        attachment.isImage ->
            ImageAttachmentCard(attachment, modifier, onDownload, onRequestOriginal, onOpenPreview, showCaption)
        attachment.isAudio ->
            AudioAttachmentCard(attachment, modifier, onDownload, fileMetadata)
        else ->
            FileAttachmentCard(attachment, modifier, onDownload, fileMetadata)
    }
}

/**
 * 语音附件：文件名 + 真实时长芯片。
 *
 * 时长只来自本进程观察到的录音结果（见 `TimelineAttachment.audioDurationMs`）；
 * 没有记录时只显示文件名，不编造一个「0 秒」。
 */
@Composable
private fun AudioAttachmentCard(
    attachment: TimelineAttachment,
    modifier: Modifier,
    onDownload: ((String) -> Unit)?,
    metadata: (@Composable () -> Unit)?,
) {
    val name = attachment.filename.ifBlank { "语音消息" }
    Column(modifier.widthIn(max = Dimensions.MessageWidth), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        Surface(
            shape = RoundedCornerShape(AppRadius.Small),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "语音附件：$name" },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceSmall),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Icon(
                    imageVector = Icons.Outlined.GraphicEq,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                attachment.audioDurationMs?.takeIf { it > 0L }?.let { duration ->
                    Surface(
                        shape = RoundedCornerShape(AppRadius.ExtraSmall),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.testTag("attachment-audio-duration:${attachment.draftId}"),
                    ) {
                        Text(
                            text = formatVoiceDuration(duration),
                            style = AppTextStyles.MonoSmall,
                            modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = 2.dp),
                        )
                    }
                }
            }
        }
        when (attachment.localState) {
            AttachmentLocalState.PENDING -> Text("正在读取语音…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AttachmentLocalState.UNAVAILABLE -> Text("原件不可用，附件信息仍保留", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AttachmentLocalState.FAILED -> Text("本地保存失败，请检查手机存储空间或连接", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            AttachmentLocalState.SAVED -> Unit
        }
        when (attachment.downloadState) {
            AttachmentDownloadState.SAVED -> Text("已保存到下载目录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AttachmentDownloadState.FAILED -> Text("下载失败，请重试", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            else -> Unit
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            TextButton(onClick = { onDownload?.invoke(attachment.draftId) }, enabled =
                onDownload != null && attachment.localState != AttachmentLocalState.UNAVAILABLE && attachment.downloadState != AttachmentDownloadState.DOWNLOADING) {
                Text(if (attachment.downloadState == AttachmentDownloadState.DOWNLOADING) "下载中…" else "下载")
            }
            Spacer(Modifier.weight(1f))
            metadata?.invoke()
        }
    }
}

/**
 * 图片附件：不再显示文件名与列表内下载按钮。
 *
 * 图片按比例完整显示（ContentScale.Fit），宽高受 [Dimensions.AttachmentImageMaxHeight]
 * 约束；点击进入 [AttachmentLightbox]，下载入口在预览操作栏与长按菜单中。
 */
@Composable
private fun ImageAttachmentCard(
    attachment: TimelineAttachment,
    modifier: Modifier,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)?,
    onOpenPreview: ((String) -> Unit)?,
    showCaption: Boolean,
) {
    // 宿主提供了预览打开回调时，Dialog 由宿主级 AttachmentPreviewHost 持有：
    // 列表项滚动回收/折叠换 key 不会销毁用户正在看的大图。
    var localPreviewVisible by rememberSaveable(attachment.draftId) { mutableStateOf(false) }
    val openPreview: () -> Unit = {
        if (onOpenPreview != null) onOpenPreview(attachment.draftId) else localPreviewVisible = true
    }
    // 缩略图解码放到 IO 线程并交给 ImageDecoder 处理 EXIF 方向；失败时保留可点的
    // 占位，用户仍可进入 Lightbox 尝试加载原图，而不是得到一张空白。
    val imageState = rememberImagePreviewState(attachment.previewBytes, attachment.draftId)
    val previewScope = LocalImagePreviewScope.current
    val previewStarted = remember(previewScope,attachment.draftId) { System.nanoTime() }
    val previewDrawn = remember(previewScope,attachment.draftId) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val image = when (imageState) {
        is ImagePreviewState.Ready -> imageState.bitmap
        is ImagePreviewState.Pending -> imageState.lastGood
        ImagePreviewState.Failed, ImagePreviewState.Missing -> null
    }
    val canOpen = image != null || attachment.localState != AttachmentLocalState.UNAVAILABLE

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        if (showCaption) {
            AttachmentFallbackChip(attachment.filename.ifBlank { "图片附件" }, isImage = true)
        }
        if (image != null) {
            BoxWithConstraints {
                val ratio = image.width.toFloat() / image.height
                val imageWidth = minOf(maxWidth, Dimensions.MessageWidth, Dimensions.AttachmentImageMaxHeight * ratio)
                // Only the image paints a background; the larger transparent wrapper owns touch/semantics.
                Box(
                    modifier = Modifier
                        .testTag("attachment-image-target:${attachment.draftId}")
                        .sizeIn(minWidth = Dimensions.MinimumTouchTarget, minHeight = Dimensions.MinimumTouchTarget)
                        .semantics { contentDescription = "查看大图：${attachment.filename.ifBlank { "图片" }}" }
                        .clickable(enabled = canOpen, role = Role.Button, onClickLabel = "查看大图", onClick = openPreview),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = image,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .testTag("attachment-image:${attachment.draftId}")
                            .drawWithContent {
                                drawContent()
                                if (previewDrawn.compareAndSet(false,true)) GatewayLog.protocolEvidence("preview.first_draw",mapOf(
                                    "attachmentId" to attachment.draftId,"elapsedNs" to System.nanoTime()-previewStarted))
                            }
                            .size(width = imageWidth, height = imageWidth / ratio)
                            .clip(RoundedCornerShape(AppRadius.Medium))
                            .background(MaterialTheme.colorScheme.surfaceContainerLow),
                    )
                }
            }
        } else {
            ImagePreviewPlaceholder(
                attachment = attachment,
                canOpen = canOpen,
                onOpen = openPreview,
                loading = imageState is ImagePreviewState.Pending ||
                    (imageState is ImagePreviewState.Missing && attachment.localState == AttachmentLocalState.PENDING),
            )
        }

        when (attachment.localState) {
            AttachmentLocalState.PENDING -> Text(
                "正在读取图片…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AttachmentLocalState.UNAVAILABLE -> Text(
                "原件不可用，暂时无法查看大图",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AttachmentLocalState.FAILED -> Text(
                "本地保存失败，请检查手机存储空间或连接",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            AttachmentLocalState.SAVED -> Unit
        }
        // 图片的下载状态只在 Lightbox 内就地反馈；列表不再重复显示保存结果。
        // 附件库需要直接识别与保存文件；会话气泡保持纯图降噪。
        if (showCaption) {
            when (attachment.downloadState) {
                AttachmentDownloadState.SAVED -> Text(
                    "已保存到下载目录",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                AttachmentDownloadState.FAILED -> Text(
                    "下载失败，请重试",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )

                else -> Unit
            }
            // 没有下载端口时不显示一个点了只会被 Dialog 遮住的按钮。
            if (onDownload != null) {
                val canDownload = attachment.localState != AttachmentLocalState.UNAVAILABLE &&
                    (attachment.downloadState == AttachmentDownloadState.IDLE ||
                        attachment.downloadState == AttachmentDownloadState.FAILED)
                TextButton(
                    onClick = { onDownload(attachment.draftId) },
                    enabled = canDownload,
                ) {
                    Text(
                        when (attachment.downloadState) {
                            AttachmentDownloadState.DOWNLOADING -> "下载中…"
                            AttachmentDownloadState.SAVED -> "已保存"
                            AttachmentDownloadState.FAILED -> "重试下载"
                            AttachmentDownloadState.IDLE -> "下载"
                        },
                    )
                }
            }
        }

        if (onOpenPreview == null && localPreviewVisible) {
            AttachmentLightbox(
                attachment = attachment,
                onDismiss = { localPreviewVisible = false },
                onDownload = onDownload,
                onRequestOriginal = onRequestOriginal,
            )
        }
    }
}

@Composable
private fun ImagePreviewPlaceholder(
    attachment: TimelineAttachment,
    canOpen: Boolean,
    onOpen: () -> Unit,
    loading: Boolean,
) {
    val shape = RoundedCornerShape(AppRadius.Medium)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(
                min = Dimensions.AttachmentImageMaxHeight / 2,
                max = Dimensions.AttachmentImageMaxHeight,
            )
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant, shape)
            .then(
                if (canOpen) {
                    Modifier
                        .clickable(role = Role.Button, onClickLabel = "查看大图", onClick = onOpen)
                        .semantics {
                            contentDescription = "查看大图：${attachment.filename.ifBlank { "图片" }}"
                            if (loading) stateDescription = "正在加载"
                        }
                } else {
                    Modifier.semantics {
                        contentDescription = if (loading) "正在加载图片预览" else "图片预览不可用"
                    }
                },
            )
            .padding(Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(Dimensions.Icon),
                strokeWidth = 2.dp,
            )
        } else {
            Icon(
                imageVector = Icons.Default.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(Dimensions.Icon),
            )
            Text(
                text = if (attachment.localState == AttachmentLocalState.UNAVAILABLE) {
                    "原件不可用，暂时无法查看"
                } else {
                    "图片预览不可用"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 普通文件附件：文件名是唯一身份，因此保留文件名与下载按钮。 */
@Composable
private fun FileAttachmentCard(
    attachment: TimelineAttachment,
    modifier: Modifier,
    onDownload: ((String) -> Unit)?,
    metadata: (@Composable () -> Unit)?,
) {
    Column(modifier.widthIn(max = Dimensions.MessageWidth), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        AttachmentFallbackChip(attachment.filename.ifBlank { "附件文件" }, isImage = false)
        when (attachment.localState) {
            AttachmentLocalState.PENDING -> Text("正在保存到本机…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AttachmentLocalState.UNAVAILABLE -> Text("原件不可用，附件信息仍保留", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AttachmentLocalState.FAILED -> Text("本地保存失败，请检查手机存储空间或连接", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            AttachmentLocalState.SAVED -> Unit
        }
        when (attachment.downloadState) {
            AttachmentDownloadState.SAVED -> Text("已保存到下载目录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AttachmentDownloadState.FAILED -> Text("下载失败，请重试", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            else -> Unit
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            TextButton(onClick = { onDownload?.invoke(attachment.draftId) }, enabled =
                onDownload != null && attachment.localState != AttachmentLocalState.UNAVAILABLE && attachment.downloadState != AttachmentDownloadState.DOWNLOADING) {
                Text(if (attachment.downloadState == AttachmentDownloadState.DOWNLOADING) "下载中…" else "下载")
            }
            Spacer(Modifier.weight(1f))
            metadata?.invoke()
        }
    }
}

/**
 * 助手正文与用户正文共用内容自适应气泡。
 * 正文直接交给 [MarkdownDocumentView]，字号走 bodyLarge（16sp / 26sp 行高）。
 */
@Composable
private fun AssistantMessageRow(
    entry: TimelineEntry,
    presentations: StreamingPresentationRegistry? = null,
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenAttachmentPreview: ((String) -> Unit)? = null,
    turnFileChanges: TurnFileChangeSummary? = null,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
) {
    val failed = entry.messageStatus == AgentMessageStatus.FAILED || entry.submissionFailureCode != null
    val fileMetadataVisible = entry.attachments.any { !it.isImage }
    MessageRowLayout(isUser = false, modifier = modifier) {
        MessageAttachments(
            attachments = entry.attachments,
            onDownload = onDownloadAttachment,
            onRequestOriginal = onRequestOriginalAttachment,
            onOpenPreview = onOpenAttachmentPreview,
            fileMetadata = if (fileMetadataVisible) { { MessageMetadata(entry, failed) } } else null,
        )

        // 与 AssistantMessageContent 的流式光标门禁保持严格一致：仅当存在可见正文、思考、步骤或处于活跃流式时才挂载气泡，
        // 避免在非活跃流式快照下挂载无内容的空 MessageBubble。
        val streamingBubbleActive = entry.isStreaming &&
            (presentations == null || presentations.frameFor(entry)?.active == true)
        val hasVisibleContent = entry.text.isNotBlank() ||
            entry.reasoning.isNotEmpty() ||
            entry.executionSteps.isNotEmpty() ||
            entry.timelineSteps.isNotEmpty() ||
            streamingBubbleActive

        if (hasVisibleContent) {
            AssistantMessageContent(
                entry = entry,
                presentations = presentations,
                bubbleWrapper = { bubbleContent ->
                    MessageBubble(
                        isUser = false,
                        messageKey = entry.key,
                        modifier = Modifier.fillMaxWidth(),
                        content = bubbleContent,
                    )
                },
            )
        }

        val visibleTurnFileChanges = turnFileChanges?.takeIf { it.files.isNotEmpty() }
        if (visibleTurnFileChanges != null && onOpenFileDiff != null) {
            TurnFileChangesCard(
                summary = visibleTurnFileChanges,
                onOpenDiff = onOpenFileDiff,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (!fileMetadataVisible && (hasVisibleContent || visibleTurnFileChanges != null || entry.isStreaming || entry.attachments.isNotEmpty() || failed)) {
            MessageMetadata(entry = entry, failed = failed)
        }

        // 与用户气泡一致的「原文复制」入口：复制的是含 Markdown 标记的原始内容。
        if (entry.text.isNotBlank()) {
            MessageCopyAction(messageKey = entry.key, text = entry.text)
        }
    }
}

/**
 * 时间线一行的一次渲染结果：普通条目仍交给 [TimelineRow]，
 * 执行段交给 [ExecutionTurnRow]。耗时 store 在这一层注入，
 * 因此从单条呈现转为执行段时，已观察到的耗时不会丢失。
 */
@Composable
fun TimelineDisplayRow(
    item: TimelineDisplayItem,
    onDecide: (String, ApprovalChoice) -> Unit,
    timing: ExecutionTimingStore,
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenAttachmentPreview: ((String) -> Unit)? = null,
    evidenceOwner: Any? = null,
    presentations: StreamingPresentationRegistry? = null,
    toolCardRevealTracker: ToolCardRevealTracker? = LocalToolCardRevealTracker.current,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
) {
    val inheritedPreviewScope = LocalImagePreviewScope.current
    if (GatewayLog.protocolEvidenceEnabled) {
        val entry = when (item) {
            is TimelineDisplayItem.Single -> item.entry
            is TimelineDisplayItem.Execution -> item.run.finalEntry
        }
        val steps = (item as? TimelineDisplayItem.Execution)?.run?.steps.orEmpty()
        val hasContent = entry.text.isNotBlank() || entry.attachments.isNotEmpty() || steps.isNotEmpty()
        val streaming = when (item) {
            is TimelineDisplayItem.Single -> entry.isStreaming
            is TimelineDisplayItem.Execution -> item.run.isStreaming
        }
        val unknownStep = steps.filterIsInstance<ExecutionStep.ToolCall>()
            .any { it.block.executionStatus == NativeExecutionStatus.UNKNOWN }
        var observed by rememberSaveable(evidenceOwner, item.key, entry.clientMessageId, entry.generationId) { mutableIntStateOf(0) }
        val view = LocalView.current
        val frameCallbacks = remember(view, evidenceOwner, item.key, entry.clientMessageId, entry.generationId) { mutableSetOf<Runnable>() }
        DisposableEffect(view, evidenceOwner, item.key, entry.clientMessageId, entry.generationId) {
            val observer = view.viewTreeObserver
            onDispose {
                if (observer.isAlive) frameCallbacks.toList().forEach(observer::unregisterFrameCommitCallback)
                frameCallbacks.clear()
            }
        }
        // SideEffect 只在本次组合成功应用后执行。首个可见内容与非流式快照
        // 各记录一次，不按 token 记录，也不把此边界冒充屏幕/GPU呈现测量。
        SideEffect {
            if (hasContent) {
                val phases = buildList {
                    if ((observed and 1) == 0) add(1 to "first_visible")
                    if (!streaming && !entry.pendingAcceptance && !unknownStep && (observed and 2) == 0)
                        add(2 to "non_streaming_visible")
                }
                phases.forEach { (bit, phase) ->
                    GatewayLog.protocolEvidence("T9.compose_applied", mapOf(
                        "messageId" to entry.key, "clientMessageId" to entry.clientMessageId?.value,
                        "generationId" to entry.generationId, "phase" to phase, "stepCount" to steps.size,
                    ))
                    // 真正的渲染帧提交回调与组合应用分别记时；软件渲染没有这个事实。
                    if (GatewayLog.protocolEvidenceEnabled && view.isHardwareAccelerated) {
                        val observer = view.viewTreeObserver
                        lateinit var callback: Runnable
                        callback = Runnable {
                            frameCallbacks.remove(callback)
                            GatewayLog.protocolEvidence("T10.frame_committed", mapOf(
                                "messageId" to entry.key, "clientMessageId" to entry.clientMessageId?.value,
                                "generationId" to entry.generationId, "phase" to phase))
                        }
                        frameCallbacks.add(callback)
                        observer.registerFrameCommitCallback(callback)
                    }
                    observed = observed or bit
                }
            }
        }
    }
    CompositionLocalProvider(
        LocalExecutionTiming provides timing,
        LocalStreamingPresentationRegistry provides presentations,
        LocalToolCardRevealTracker provides toolCardRevealTracker,
    ) {
        CompositionLocalProvider(
            LocalImagePreviewScope provides (evidenceOwner ?: inheritedPreviewScope),
        ) {
            when (item) {
                is TimelineDisplayItem.Single -> TimelineRow(
                    entry = item.entry,
                    presentations = presentations,
                    onDecide = onDecide,
                    modifier = modifier,
                    onDownloadAttachment = onDownloadAttachment,
                    onRequestOriginalAttachment = onRequestOriginalAttachment,
                    onOpenAttachmentPreview = onOpenAttachmentPreview,
                    turnFileChanges = item.turnFileChanges,
                    onOpenFileDiff = onOpenFileDiff,
                )

                is TimelineDisplayItem.Execution -> ExecutionTurnRow(
                    run = item.run,
                    presentations = presentations,
                    modifier = modifier,
                    onDownloadAttachment = onDownloadAttachment,
                    onRequestOriginalAttachment = onRequestOriginalAttachment,
                    onOpenAttachmentPreview = onOpenAttachmentPreview,
                    onOpenFileDiff = onOpenFileDiff,
                )
            }
        }
    }
}

/**
 * 一个助手执行段：最终消息附件 → 按时序平铺的独立步骤卡片 + 最终回答 → 元数据/复制。
 *
 * 过程条目自身的附件由 [AssistantExecutionTurnBody] 的 slot 在过程区域内部渲染；
 * 没有最终回答时，最终消息的附件也属于过程内容，因此不在外层重复渲染。
 */
@Composable
private fun ExecutionTurnRow(
    run: AssistantExecutionRun,
    presentations: StreamingPresentationRegistry?,
    modifier: Modifier,
    onDownloadAttachment: ((String) -> Unit)?,
    onRequestOriginalAttachment: ((String) -> Unit)?,
    onOpenAttachmentPreview: ((String) -> Unit)?,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
) {
    val failed = run.finalEntry.messageStatus == AgentMessageStatus.FAILED ||
        run.finalEntry.submissionFailureCode != null
    val fileMetadataVisible = run.hasFinalAnswer && run.finalEntry.attachments.any { !it.isImage }
    MessageRowLayout(isUser = false, modifier = modifier) {
        if (run.hasFinalAnswer) {
            MessageAttachments(
                attachments = run.finalEntry.attachments,
                onDownload = onDownloadAttachment,
                onRequestOriginal = onRequestOriginalAttachment,
                onOpenPreview = onOpenAttachmentPreview,
                fileMetadata = if (fileMetadataVisible) { { MessageMetadata(run.finalEntry, failed) } } else null,
            )
        }

        AssistantExecutionTurnBody(
            run = run,
            presentations = presentations,
            finalAnswerSlot = { _, _ ->
                MessageBubble(
                    isUser = false,
                    messageKey = run.finalEntry.key,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    StreamingReplyBody(
                        entry = run.finalEntry,
                        registry = presentations,
                        finalOnly = true,
                    ) { shownBlocks, presenting ->
                        MarkdownDocumentView(blocks = shownBlocks, isStreaming = presenting)
                    }
                }
            },
            processAttachmentsSlot = { processEntry ->
                if (processEntry.attachments.isNotEmpty()) {
                    MessageAttachments(
                        attachments = processEntry.attachments,
                        onDownload = onDownloadAttachment,
                        onRequestOriginal = onRequestOriginalAttachment,
                        onOpenPreview = onOpenAttachmentPreview,
                    )
                }
            },
        )

        val visibleTurnFileChanges = run.turnFileChanges?.takeIf { it.files.isNotEmpty() }
        if (visibleTurnFileChanges != null && onOpenFileDiff != null) {
            TurnFileChangesCard(
                summary = visibleTurnFileChanges,
                onOpenDiff = onOpenFileDiff,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        val hasVisibleTurnContent = run.steps.isNotEmpty() ||
            (run.hasFinalAnswer && run.finalBlocks.isNotEmpty()) ||
            run.finalEntry.attachments.isNotEmpty() ||
            visibleTurnFileChanges != null ||
            run.isStreaming
        if (!fileMetadataVisible && (hasVisibleTurnContent || failed)) {
            MessageMetadata(entry = run.finalEntry, failed = failed)
        }

        // 复制的是最终消息的原始文本（含 Markdown 标记），与既有逐条复制语义一致。
        if (run.finalEntry.text.isNotBlank()) {
            MessageCopyAction(messageKey = run.finalEntry.key, text = run.finalEntry.text)
        }
    }
}

/** 复制成功提示的展示时长：足够看清，又不会长期占位。 */
private const val CopyFeedbackDurationMillis = 1600L

/**
 * 单条消息的「复制原文」按钮。
 *
 * 复制的是消息未渲染前的原始内容（含 Markdown 标记），与界面上看到的样子无关；
 * 成功后按钮原地变成「复制成功」并在 1.6 秒后恢复，不弹 Toast、不推动正文布局。
 */
@Composable
fun MessageCopyAction(
    messageKey: String,
    text: String,
    modifier: Modifier = Modifier,
) {
    val clipboardManager = LocalClipboardManager.current
    // 反馈状态跟随消息身份而不是正文：流式输出更新 text 时不能把「复制成功」提前清掉
    var copied by remember(messageKey) { mutableStateOf(false) }
    // 每次点击递增，保证连续点击会重新计时，而不是因为 copied 已经是 true 而忽略
    var copyRequests by remember(messageKey) { mutableStateOf(0) }

    LaunchedEffect(copyRequests) {
        if (copyRequests == 0) return@LaunchedEffect
        copied = true
        delay(CopyFeedbackDurationMillis)
        copied = false
    }

    Row(
        modifier = modifier
            .heightIn(min = Dimensions.MinimumTouchTarget)
            .clip(RoundedCornerShape(AppRadius.ExtraSmall))
            .clickable(role = Role.Button) {
                clipboardManager.setText(AnnotatedString(text))
                copyRequests++
            }
            // 复制成功属于状态变化：用 liveRegion 让读屏软件在按钮聚焦时也能播报结果。
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Icon(
            imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
            contentDescription = null,
            tint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        Text(
            text = if (copied) "复制成功" else "复制",
            style = MaterialTheme.typography.labelSmall,
            color = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 时间 / 送达状态：统一等宽小字，状态用文字而不是"变色圆点"。
 *
 * 颜色映射只有两处例外：等待（QUEUED / 等待合并）用 warning，失败才用 error；
 * 其余保持 onSurfaceVariant —— 时间戳不该抢正文的注意力。
 */
@Composable
private fun MessageMetadata(
    entry: TimelineEntry,
    failed: Boolean,
    modifier: Modifier = Modifier,
) {
    val stateColors = LocalAppStateColors.current
    val meta: Pair<String, Color>? = when {
        entry.failure != null -> null // 已在独立错误行展示。
        entry.submissionFailureCode != null ->
            "发送失败 · ${entry.submissionFailureCode}" to MaterialTheme.colorScheme.error
        entry.messageStatus != null ->
            messageStatusLabel(entry.messageStatus, entry.messageStatusErrorCode) to when {
                failed -> MaterialTheme.colorScheme.error
                entry.messageStatus == AgentMessageStatus.QUEUED -> stateColors.warning
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
        entry.pendingAcceptance ->
            (if (entry.batchGroupId != null) "等待合并" else "等待 Gateway 接收") to stateColors.warning
        entry.isStreaming -> "正在输出…" to MaterialTheme.colorScheme.onSurfaceVariant
        else -> formatTime(entry.timestamp).takeIf { it.isNotEmpty() }
            ?.let { it to MaterialTheme.colorScheme.onSurfaceVariant }
    }
    meta?.let { (text, color) ->
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            // 流式状态点与文字并存：点只是"还在长"的辅助信号，减少动态时保持静止。
            if (entry.isStreaming) StreamingStatusDot()
            Text(
                text = text,
                style = AppTextStyles.MonoSmall,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 流式输出的状态点：极缓的 1.2s alpha 呼吸；减少动态时完全静止。 */
@Composable
private fun StreamingStatusDot() {
    val reduced = LocalMotionPolicy.current.isReduced
    val alpha = if (reduced) {
        0.75f
    } else {
        val transition = rememberInfiniteTransition(label = "streaming-dot")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1200),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "streaming-dot-alpha",
        ).value
    }
    Box(
        modifier = Modifier
            .size(Dimensions.SpaceTiny)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = alpha)),
    )
}

/**
 * 伴随流式输出闪烁的光标，视觉效果严格对齐 fronted-preview 的 .streaming-cursor
 */
@Composable
fun StreamingCursor(modifier: Modifier = Modifier) {
    val reduced = LocalMotionPolicy.current.isReduced
    val alpha = if (reduced) {
        1f
    } else {
        val infiniteTransition = rememberInfiniteTransition(label = "streaming-cursor")
        infiniteTransition.animateFloat(
            initialValue = 1f,
            targetValue = 0f,
            animationSpec = infiniteRepeatable(
                animation = keyframes {
                    durationMillis = 800
                    1f at 0
                    1f at 400
                    0f at 401
                    0f at 800
                },
                repeatMode = RepeatMode.Restart,
            ),
            label = "cursor-alpha",
        ).value
    }
    Box(
        modifier = modifier
            .width(2.dp)
            .height(16.dp)
            .graphicsLayer { this.alpha = alpha }
            .background(MaterialTheme.colorScheme.primary, CircleShape),
    )
}

/** 思考点：3 点错峰位移 2dp + alpha，一个循环 1400ms；减少动态时静态。 */
private val TypingDotSize = 6.dp
private val TypingDotRise = 2.dp
private const val TypingDotsCycleMillis = 1400
private const val TypingDotsStaggerMillis = 160
private const val StaticTypingDotAlpha = 0.55f

/**
 * 正在思考动画组件：对齐 fronted-preview 的 #thinkingIndicator 与 .typing-dot
 */
@Composable
fun ThinkingIndicator(
    modifier: Modifier = Modifier,
    text: String = "正在思考",
) {
    val reduced = LocalMotionPolicy.current.isReduced
    Box(
        modifier = modifier
            .fillMaxWidth(),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(
                topStart = AppRadius.Bubble,
                topEnd = AppRadius.Bubble,
                bottomStart = AppRadius.ExtraSmall,
                bottomEnd = AppRadius.Bubble,
            ),
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = Dimensions.SpaceMedium,
                    vertical = Dimensions.SpaceCompact,
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TypingDots(reduced = reduced)
            }
        }
    }
}

/**
 * 3 颗连续跳动点：对齐 fronted-preview 的 .typing-dot 关键帧动画。
 *
 * 位移与 alpha 都放在 `graphicsLayer` 的绘制 lambda 里读取，逐帧只失效图层、不触发重组。
 */
@Composable
fun TypingDots(
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "typing-dots")
    val progress: List<State<Float>?> = if (reduced) {
        List(3) { null }
    } else {
        List(3) { index ->
            infiniteTransition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = keyframes {
                        durationMillis = TypingDotsCycleMillis
                        val start = index * TypingDotsStaggerMillis
                        0f at 0
                        if (start > 0) 0f at start
                        1f at (start + 300).coerceAtMost(TypingDotsCycleMillis)
                        0f at (start + 700).coerceAtMost(TypingDotsCycleMillis)
                        0f at TypingDotsCycleMillis
                    },
                    repeatMode = RepeatMode.Restart,
                ),
                label = "dot-anim-$index",
            )
        }
    }
    val risePx = with(LocalDensity.current) { TypingDotRise.toPx() }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        progress.forEach { state ->
            Box(
                modifier = Modifier
                    .size(TypingDotSize)
                    .graphicsLayer {
                        val value = state?.value ?: 0f
                        translationY = -risePx * value
                        alpha = if (state == null) StaticTypingDotAlpha else 0.35f + 0.65f * value
                    }
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

internal fun parseMarkdownBlocks(text: String): List<TimelineBlock> =
    MarkdownParser.parse(text)

private fun formatTime(epochMillis: Long): String = if (epochMillis <= 0) "" else
    DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(epochMillis))
