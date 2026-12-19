package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.OriginalImageState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced

/** 预览图节点的大图语义标签：长按菜单挂在这个节点上，宿主测试也按它查找。 */
internal const val LightboxPreviewContentDescription = "大图预览"

/** 只在解码出可显示图像时标记图片区。 */
internal const val LightboxRenderedImageTag = "attachment-lightbox-image"

/** 关闭按钮的语义标签。 */
internal const val LightboxCloseContentDescription = "关闭大图预览"

/** 长按图片动作的无障碍标签。 */
internal const val LightboxLongClickLabel = "显示大图操作菜单"

/** 遮罩透明度：压暗宿主界面但仍能看出背后是对话，提醒用户这是浮层而不是新页面。 */
private const val ScrimAlpha = 0.94f

@Composable
internal fun LightboxContent(
    attachment: TimelineAttachment,
    onDismiss: () -> Unit,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    windowCloseFocus: FocusRequester? = null,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    var menuOpen by remember { mutableStateOf(false) }
    val inWindow = windowCloseFocus != null
    val imageFocus = rememberLightboxMenuImageFocus(inWindow, menuOpen)

    RequestOriginal(attachment, onRequestOriginal)
    val bitmap = rememberLightboxBitmap(attachment)
    val retryOriginal = retryOriginal(attachment, onRequestOriginal)

    val closeMenu = { menuOpen = false }
    val windowModifier = if (!inWindow) Modifier else Modifier.lightboxWindowFocus {
        if (menuOpen) closeMenu() else onDismiss()
    }
    Column(
        modifier.then(windowModifier).fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = ScrimAlpha)),
    ) {
        LightboxTopBar(
            attachment = attachment,
            onDismiss = onDismiss,
            onDownload = onDownload,
            saveActionVisible = !menuOpen,
            closeModifier = lightboxActionFocus(windowCloseFocus),
        )
        LightboxImageStage(
            bitmap = bitmap,
            attachment = attachment,
            reduceMotion = reduceMotion,
            onMenuOpen = { menuOpen = true },
            imageFocus = imageFocus,
            onRetryOriginal = retryOriginal,
            actions = {
                LightboxActions(attachment, menuOpen, inWindow, closeMenu, onDismiss, onDownload)
            },
            modifier = Modifier.weight(1f)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
        )
    }
}

@Composable
private fun RequestOriginal(attachment: TimelineAttachment, onRequestOriginal: ((String) -> Unit)?) {
    // 打开时若原图还没请求过，只请求一次；已有结果或失败时不再反复触发。
    LaunchedEffect(attachment.draftId) {
        if (attachment.originalState == OriginalImageState.IDLE) {
            onRequestOriginal?.invoke(attachment.draftId)
        }
    }
}

private fun retryOriginal(attachment: TimelineAttachment, onRequestOriginal: ((String) -> Unit)?): (() -> Unit)? {
    if (attachment.originalState != OriginalImageState.FAILED) return null
    return onRequestOriginal?.let { request -> { request(attachment.draftId) } }
}

/** 图片区：优先原图，未就绪/失败时保留预览并给出明确状态文案。 */
@Composable
private fun LightboxImageStage(
    bitmap: ImageBitmap?,
    attachment: TimelineAttachment,
    reduceMotion: Boolean,
    onMenuOpen: () -> Unit,
    imageFocus: FocusRequester?,
    onRetryOriginal: (() -> Unit)?,
    actions: @Composable BoxScope.() -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize()) {
        ZoomableImageStage(
            bitmap = bitmap,
            reduceMotion = reduceMotion,
            onLongPress = onMenuOpen,
            modifier = Modifier.fillMaxSize()
                .then(if (bitmap == null) Modifier else Modifier.testTag(LightboxRenderedImageTag))
                .then(imageFocus?.let { Modifier.focusRequester(it).lightboxMenuKey(onMenuOpen).focusable() } ?: Modifier),
        )

        if (bitmap == null) {
            ImageStagePlaceholder(
                attachment = attachment,
                onRetryOriginal = onRetryOriginal,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = Dimensions.SpaceLarge),
            )
        } else {
            OriginalImageStatus(attachment, onRetryOriginal)
        }

        actions()
    }
}

@Composable
private fun BoxScope.OriginalImageStatus(attachment: TimelineAttachment, onRetryOriginal: (() -> Unit)?) {
    originalStatusText(attachment, hasPreview = true)?.let { text ->
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(Dimensions.SpaceMedium),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            StageStatusChip(
                text = text,
                showProgress = attachment.originalState == OriginalImageState.LOADING,
            )
            if (onRetryOriginal != null) {
                Surface(
                    shape = RoundedCornerShape(AppRadius.Compact),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    TextButton(onClick = onRetryOriginal) {
                        Text("重试加载原图")
                    }
                }
            }
        }
    }
}

/** 没有可解码图片时的诚实占位：说明为什么看不到，而不是留一块空白。 */
@Composable
private fun ImageStagePlaceholder(
    attachment: TimelineAttachment,
    onRetryOriginal: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(AppRadius.Compact),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(Dimensions.SpaceMedium),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            val status = originalStatusText(attachment, hasPreview = attachment.previewBytes != null)
            Text(
                text = status ?: localStateText(attachment.localState),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (attachment.originalState == OriginalImageState.LOADING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(Dimensions.Progress),
                    strokeWidth = Dimensions.StrokeMedium,
                )
            }
            if (onRetryOriginal != null) {
                TextButton(onClick = onRetryOriginal) {
                    Text("重试加载原图")
                }
            }
        }
    }
}

/** 遮罩上的状态提示条：加载中带小进度，失败/回退时说明当前看到的是什么。 */
@Composable
private fun StageStatusChip(
    text: String,
    showProgress: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(AppRadius.Compact),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            if (showProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(Dimensions.SmallIcon),
                    strokeWidth = Dimensions.StrokeMedium,
                )
            }
            Text(text = text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** 原图状态文案；[hasPreview] 决定失败时是否还能说「当前为预览图」。 */
private fun originalStatusText(attachment: TimelineAttachment, hasPreview: Boolean): String? =
    when (attachment.originalState) {
        OriginalImageState.LOADING -> "正在加载原图…"
        OriginalImageState.FAILED -> {
            val reason = originalFailureReason(attachment.originalError)
            val detail = reason?.let { "（$it）" }.orEmpty()
            if (hasPreview) {
                "原图暂不可用$detail，当前为预览图"
            } else {
                "原图暂不可用$detail，图片预览也无法显示"
            }
        }
        OriginalImageState.READY, OriginalImageState.IDLE -> null
    }

/** 把控制器写入的错误码翻译成用户能理解的原因；未知错误仍给出通用失败文案。 */
private fun originalFailureReason(error: String?): String? {
    val code = error?.trim().orEmpty()
    return when {
        code.isEmpty() -> null
        code.contains("ORIGINAL_TOO_LARGE") -> "超过 24MB 上限"
        code.contains("ORIGINAL_DECODE_FAILED") -> "解码失败"
        code.contains("LOCAL_MEDIA_UNAVAILABLE") -> "原件不在本机"
        code.contains("ORIGINAL_EPOCH_CHANGED") -> "原件已被替换或删除"
        code.contains("REMOTE_UNAVAILABLE") -> "远端原件不可用"
        else -> "加载失败"
    }
}

/** 原图不可用又没有任何可解码字节时，按本地状态说明真实原因。 */
private fun localStateText(localState: AttachmentLocalState): String = when (localState) {
    AttachmentLocalState.PENDING -> "正在读取图片…"
    AttachmentLocalState.UNAVAILABLE -> "原件不可用，暂时无法查看大图"
    AttachmentLocalState.FAILED -> "本地保存失败，请检查手机存储空间或连接"
    AttachmentLocalState.SAVED -> "图片预览不可用"
}
