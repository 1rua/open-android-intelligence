package com.openandroidintelligence.conversation.workbench

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** Diff 查看器宿主与内容测试标签。 */
object FileDiffSheetTags {
    const val MODAL_SHEET = "file_diff_modal_sheet"
    const val OVERLAY_SHEET = "file_diff_overlay_sheet"
    const val OVERLAY_SCRIM = "file_diff_overlay_scrim"
    const val DETAIL_CONTENT = "file_diff_detail_content"
    const val SELECTED_PATH = "file_diff_selected_path"
    const val COPY_BUTTON = "file_diff_copy_button"
    const val CLOSE_BUTTON = "file_diff_close_button"
    const val EMPTY_DIFF = "file_diff_empty_state"
    const val DIFF_LIST = "file_diff_lines_list"
    const val FILE_CHIP_ROW = "file_diff_chip_row"
    fun fileChip(index: Int): String = "file_diff_chip_$index"
    fun diffLine(index: Int): String = "file_diff_line_$index"
}

/** 宿主级 Diff 查看器状态，置于 LazyColumn 外侧避免列表回收关闭弹窗。 */
@Stable
class FileDiffSheetState(
    initialSummary: TurnFileChangeSummary? = null,
    initialFileIndex: Int = 0,
) {
    var activeSummary by mutableStateOf(initialSummary?.takeIf { it.files.isNotEmpty() })
        private set

    var selectedIndex by mutableIntStateOf(
        initialSummary?.files?.takeIf { it.isNotEmpty() }?.let { initialFileIndex.coerceIn(0, it.lastIndex) } ?: 0,
    )
        private set

    val isOpen: Boolean get() = activeSummary != null

    /** 打开指定轮次汇总并选中对应索引的文件。 */
    fun open(summary: TurnFileChangeSummary, initialFileIndex: Int = 0) {
        if (summary.files.isEmpty()) return
        activeSummary = summary
        selectedIndex = initialFileIndex.coerceIn(0, summary.files.lastIndex)
    }

    /** 切换当前选中的文件下标。 */
    fun selectFile(index: Int) {
        val files = activeSummary?.files ?: return
        if (files.isEmpty()) return
        selectedIndex = index.coerceIn(0, files.lastIndex)
    }

    /** 关闭查看器并重置选中下标。 */
    fun dismiss() {
        activeSummary = null
        selectedIndex = 0
    }
}

/** 记住当前组合内的文件差异查看器状态。 */
@Composable
fun rememberFileDiffSheetState(): FileDiffSheetState = remember { FileDiffSheetState() }

/**
 * 文件变动 Diff 详情宿主容器：
 * - [useModalBottomSheet] 为 true 时使用 MD3 [ModalBottomSheet]；
 * - 为 false 时渲染同窗口底部浮层 Overlay，适配系统数字助手窗口类型。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileDiffSheetHost(
    state: FileDiffSheetState = rememberFileDiffSheetState(),
    useModalBottomSheet: Boolean = true,
    modifier: Modifier = Modifier,
    content: @Composable (openFileDiff: (TurnFileChangeSummary, Int) -> Unit) -> Unit,
) {
    val activeSummary = state.activeSummary
    Box(modifier = modifier) {
        content { summary, index -> state.open(summary, index) }

        if (activeSummary != null && !useModalBottomSheet) {
            FileDiffOverlaySheet(
                summary = activeSummary,
                selectedIndex = state.selectedIndex,
                onSelectFile = state::selectFile,
                onDismiss = state::dismiss,
            )
        }
    }

    if (activeSummary != null && useModalBottomSheet) {
        FileDiffModalSheet(
            summary = activeSummary,
            selectedIndex = state.selectedIndex,
            onSelectFile = state::selectFile,
            onDismiss = state::dismiss,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileDiffModalSheet(
    summary: TurnFileChangeSummary,
    selectedIndex: Int,
    onSelectFile: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = AppRadius.Card, topEnd = AppRadius.Card),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.testTag(FileDiffSheetTags.MODAL_SHEET),
    ) {
        FileDiffDetailContent(
            summary = summary,
            selectedIndex = selectedIndex,
            onSelectFile = onSelectFile,
            onDismiss = onDismiss,
            modifier = Modifier.fillMaxHeight(0.85f),
        )
    }
}

@Composable
private fun FileDiffOverlaySheet(
    summary: TurnFileChangeSummary,
    selectedIndex: Int,
    onSelectFile: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val alpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = MotionSpecs.effectsFast(reduceMotion),
        label = "file-diff-overlay-alpha",
    )
    val slideProgress by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = MotionSpecs.spatialDefault(reduceMotion),
        label = "file-diff-overlay-slide",
    )

    // 系统数字助手宿主缺少 OnBackPressedDispatcherOwner，仅存在时挂载返回拦截。
    if (LocalOnBackPressedDispatcherOwner.current != null) {
        BackHandler(onBack = onDismiss)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        FileDiffOverlayScrim(alpha = alpha, onDismiss = onDismiss)
        FileDiffOverlaySurface(
            summary = summary,
            selectedIndex = selectedIndex,
            alpha = alpha,
            slideProgress = slideProgress,
            reduceMotion = reduceMotion,
            onSelectFile = onSelectFile,
            onDismiss = onDismiss,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun FileDiffOverlayScrim(
    alpha: Float,
    onDismiss: () -> Unit,
) {
    val dismissLabel = stringResource(UiR.string.conv_file_changes_scrim_dismiss_cd)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = alpha.coerceIn(0f, 1f) }
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = OverlayScrimAlpha))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                // 整屏遮罩只用于关闭文件差异层，避免在背景上绘制全屏按钮波纹。
                indication = null,
                onClickLabel = dismissLabel,
                onClick = onDismiss,
            )
            .testTag(FileDiffSheetTags.OVERLAY_SCRIM),
    )
}

@Composable
private fun FileDiffOverlaySurface(
    summary: TurnFileChangeSummary,
    selectedIndex: Int,
    alpha: Float,
    slideProgress: Float,
    reduceMotion: Boolean,
    onSelectFile: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shiftPx = with(LocalDensity.current) { OverlaySheetTravel.toPx() }
    Surface(
        shape = RoundedCornerShape(topStart = AppRadius.Card, topEnd = AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight(0.86f)
            .graphicsLayer {
                translationY = if (reduceMotion) 0f else shiftPx * (1f - slideProgress)
                this.alpha = alpha.coerceIn(0f, 1f)
            }
            // 拦截弹层内部未消费的点击事件，避免穿透到底层遮罩触发误关闭。
            .pointerInput(Unit) { detectTapGestures { } }
            .testTag(FileDiffSheetTags.OVERLAY_SHEET),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            FileDiffOverlayDragHandle()
            FileDiffDetailContent(
                summary = summary,
                selectedIndex = selectedIndex,
                onSelectFile = onSelectFile,
                onDismiss = onDismiss,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun FileDiffOverlayDragHandle() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Dimensions.SpaceSmall),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(32.dp)
                .height(4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
        )
    }
}

private val OverlaySheetTravel = 48.dp
private const val OverlayScrimAlpha = 0.32f
