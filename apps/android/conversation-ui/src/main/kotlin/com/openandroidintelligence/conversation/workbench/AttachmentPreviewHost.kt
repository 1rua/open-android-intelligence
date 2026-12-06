package com.openandroidintelligence.conversation.workbench

import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.WindowInsets as AndroidWindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.openandroidintelligence.conversation.model.TimelineAttachment

/** 预览身份由列表外的宿主持有，系统助手也可用同一状态处理返回键。 */
class AttachmentPreviewHostState {
    internal var openId by mutableStateOf<String?>(null)
        private set

    fun open(id: String) {
        openId = id
    }

    fun dismiss(): Boolean {
        if (openId == null) return false
        openId = null
        return true
    }
}

private val previewHostSaver = Saver<AttachmentPreviewHostState, String>(
    save = { it.openId },
    restore = { id -> AttachmentPreviewHostState().apply { open(id) } },
)

/** 列表滚动与卡片回收不会关闭大图，预览始终读取宿主当前公布的附件。 */
@Composable
fun AttachmentPreviewHost(
    attachments: List<TimelineAttachment>,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    inWindow: Boolean = false,
    state: AttachmentPreviewHostState = rememberSaveable(saver = previewHostSaver) { AttachmentPreviewHostState() },
    content: @Composable (openPreview: (String) -> Unit) -> Unit,
) {
    val id = state.openId
    val selected = id?.let { attachments.firstOrNull { item -> item.draftId == id } }
    LaunchedEffect(id, selected) { if (id != null && selected == null) state.dismiss() }
    val dismiss = { state.dismiss(); Unit }
    if (inWindow) {
        InWindowAttachmentPreview(selected, dismiss, onDownload, onRequestOriginal, modifier) { content(state::open) }
    } else {
        Box(modifier) { content(state::open) }
        if (selected != null) AttachmentLightbox(selected, dismiss, onDownload, onRequestOriginal)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun InWindowAttachmentPreview(
    selected: TimelineAttachment?,
    onDismiss: () -> Unit,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)?,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val backgroundFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val isOpen = selected != null
    var restoreBackgroundFocus by remember { mutableStateOf(false) }
    LaunchedEffect(isOpen) {
        if (isOpen) {
            restoreBackgroundFocus = backgroundFocus.saveFocusedChild()
            focusManager.clearFocus(force = true)
            closeFocus.requestFocus()
        } else if (restoreBackgroundFocus) {
            restoreBackgroundFocus = false
            backgroundFocus.restoreFocusedChild()
        }
    }
    Box(modifier) {
        // 保持输入栏和列表在原组合中，只阻断焦点进入和 Android 无障碍遍历。
        Box(
            Modifier.focusRequester(backgroundFocus)
                .then(if (isOpen) Modifier.clearAndSetSemantics {} else Modifier)
                .focusProperties { enter = { if (isOpen) FocusRequester.Cancel else FocusRequester.Default } }
                .focusGroup(),
            propagateMinConstraints = true,
        ) { content() }
        if (selected != null) {
            if (LocalOnBackPressedDispatcherOwner.current != null) BackHandler(onBack = onDismiss)
            LightboxContent(
                attachment = selected,
                onDismiss = onDismiss,
                onDownload = onDownload,
                onRequestOriginal = onRequestOriginal,
                // 覆盖宿主范围并拦截空白区域的触摸，保持底下时间线与输入栏的位置。
                modifier = Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { } },
                windowCloseFocus = closeFocus,
            )
        }
    }
}

/**
 * 附件全屏大图预览。
 *
 * 由消息宿主打开，返回键或关闭按钮退出。
 * 图片优先使用控制器按需加载的 [TimelineAttachment.originalBytes]（已缩到展示尺寸），
 * 尚未就绪时回退 512px 缩略图，并明确标注「当前为预览图」，绝不画空白。
 *
 * 手势：双指缩放 1x–5x、拖拽平移、双击在 1x/2.5x 之间切换、长按弹出保存/关闭菜单。
 * 拖拽释放继承 [VelocityTracker] 的初速度做 decay 惯性；越界回弹由弹簧完成；
 * 系统开启「减少动态」时不投影速度、直接吸附，双击也直接落到目标值。
 */
@Composable
fun AttachmentLightbox(
    attachment: TimelineAttachment,
    onDismiss: () -> Unit,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            // 由窗口层测量全屏，避免 Compose 用扣除系统栏后的小尺寸重新测量。
            usePlatformDefaultWidth = true,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        DialogWindowChrome()
        LightboxContent(
            attachment = attachment,
            onDismiss = onDismiss,
            onDownload = onDownload,
            onRequestOriginal = onRequestOriginal,
            modifier = modifier,
        )
    }
}

/**
 * 把 Dialog 自己的窗口改成透明并隐藏系统栏。
 *
 * Dialog 默认带不透明白底与自己的窗口 inset 策略；不改的话遮罩后面会露出一块
 * 白板，状态栏也会把图片往下压。隐藏与恢复都作用在 Dialog 窗口上，退出时恢复
 * 系统栏，宿主窗口的可见性不受影响。
 */
@Composable
private fun DialogWindowChrome() {
    val view = LocalView.current
    DisposableEffect(view) {
        // Dialog 的内容视图由 Compose 放进一个实现了 DialogWindowProvider 的窗口容器；
        // 取不到时保持默认外观即可，不能让一个装饰性效果把预览本身弄崩。
        val window = runCatching { (view.parent as? DialogWindowProvider)?.window }.getOrNull()
        val controller = window?.let { runCatching { it.insetsController }.getOrNull() }
        if (window != null) {
            runCatching {
                window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                window.setDecorFitsSystemWindows(false)
                // 浮动窗口也必须占满屏幕，避免被平台居中并额外留白。
                window.attributes = window.attributes.apply {
                    width = WindowManager.LayoutParams.MATCH_PARENT
                    height = WindowManager.LayoutParams.MATCH_PARENT
                    gravity = Gravity.TOP or Gravity.START
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    setFitInsetsTypes(0)
                }
            }
            runCatching {
                controller?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller?.hide(AndroidWindowInsets.Type.systemBars())
            }
        }
        onDispose {
            runCatching { controller?.show(AndroidWindowInsets.Type.systemBars()) }
        }
    }
}
