package com.openandroidintelligence.conversation.composer

import android.net.Uri
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.workbench.LocalWorkbenchCompositionObserver
import com.openandroidintelligence.conversation.workbench.PastedImageContent
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced

/** 统一输入卡片：紧凑单行与展开双层共用同一个输入节点以保焦点连续。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun UnifiedComposerInputCard(
    editor: TextFieldState,
    editorKey: Any?,
    inputTransformation: InputTransformation,
    labels: ComposerResolvedLabels,
    expanded: Boolean,
    onFocusChange: (Boolean) -> Unit,
    state: UnifiedComposerState,
    callbacks: UnifiedComposerCallbacks,
    appearance: UnifiedComposerAppearance,
    actionState: ComposerActionState,
    cardTopSlot: (@Composable () -> Unit)?,
    extraLeadingActions: (@Composable RowScope.() -> Unit)?,
    onSelectorMenuVisibilityChanged: (Boolean) -> Unit,
    onSubmitDraft: () -> Unit,
    containerShape: Shape,
    containerColor: Color,
    modifier: Modifier = Modifier,
    wrapInSurface: Boolean = true,
) {
    val cardModifier = modifier.semantics { if (expanded) stateDescription = labels.expandedDesc }

    val innerContent: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            cardTopSlot?.invoke()
            UnifiedComposerCardLayout(
                expanded = expanded,
                editor = editor,
                editorKey = editorKey,
                inputTransformation = inputTransformation,
                labels = labels,
                onFocusChange = onFocusChange,
                state = state,
                callbacks = callbacks,
                appearance = appearance,
                actionState = actionState,
                extraLeadingActions = extraLeadingActions,
                onSelectorMenuVisibilityChanged = onSelectorMenuVisibilityChanged,
                onSubmitDraft = onSubmitDraft,
            )
        }
    }

    if (wrapInSurface) {
        Surface(
            shape = containerShape,
            color = containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = appearance.borderStroke,
            modifier = cardModifier.testTag(UnifiedComposerTags.CONTAINER),
            content = innerContent,
        )
    } else {
        Box(modifier = cardModifier) { innerContent() }
    }
}

@Composable
private fun UnifiedComposerCardLayout(
    expanded: Boolean,
    editor: TextFieldState,
    editorKey: Any?,
    inputTransformation: InputTransformation,
    labels: ComposerResolvedLabels,
    onFocusChange: (Boolean) -> Unit,
    state: UnifiedComposerState,
    callbacks: UnifiedComposerCallbacks,
    appearance: UnifiedComposerAppearance,
    actionState: ComposerActionState,
    extraLeadingActions: (@Composable RowScope.() -> Unit)?,
    onSelectorMenuVisibilityChanged: (Boolean) -> Unit,
    onSubmitDraft: () -> Unit,
) {
    val selector = state.modelSelector
    val hasCapabilities = selector != null && (selector.models.isNotEmpty() || selector.efforts.isNotEmpty() || selector.followBackendDefault)
    val primaryTag = appearance.primaryActionTestTag
        ?: if (actionState.primaryMode == UnifiedComposerPrimaryMode.VOICE) "chat-composer-voice" else "chat-composer-send"

    val reduced = LocalMotionPolicy.current.isReduced
    val progress = composerExpansion(expanded, reduced)
    Layout(
        content = {
            Box(Modifier.layoutId(SLOT_INPUT).inputViewport(editor).animateInputHeight(reduced)) {
                key(editorKey) {
                    UnifiedComposerInputField(
                        editor, inputTransformation, labels.placeholderText, labels.inputDesc,
                        state.enabled, state.maxLines, onFocusChange, callbacks.onPasteImages, appearance,
                    )
                }
            }
            Box(Modifier.layoutId(SLOT_ATTACH)) {
                ComposerCircleIconAction(
                    Icons.Default.Add, labels.attachDesc, callbacks.onAttachClick,
                    Modifier.testTag(appearance.attachTestTag), state.enabled,
                )
            }
            Box(Modifier.layoutId(SLOT_EXTRA_LEADING)) {
                if (extraLeadingActions != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny), content = extraLeadingActions)
                }
            }
            Box(Modifier.layoutId(SLOT_SELECTORS)) {
                if (expanded && hasCapabilities) {
                    ComposerCapabilitySelectors(selector, state.enabled, onSelectorMenuVisibilityChanged)
                }
            }
            Box(Modifier.layoutId(SLOT_PRIMARY)) {
                UnifiedComposerPrimaryAction(
                    actionState, labels, appearance, onSubmitDraft, callbacks.onStop, callbacks.onVoiceClick, Modifier.testTag(primaryTag),
                )
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceSmall),
    ) { measurables, constraints ->
        // 只在测量阶段读取进度，不为动画重组输入法、选择区和操作按钮。
        measureComposerSlots(measurables, constraints, progress.value.coerceIn(0f, 1f))
    }
}

@Composable
private fun composerExpansion(expanded: Boolean, reduced: Boolean): State<Float> {
    val target = if (expanded) 1f else 0f
    if (reduced) return rememberUpdatedState(target)
    return animateFloatAsState(target, MotionSpecs.morph(reduced), label = "composer-expansion")
}

/** 多行草稿始终用最终行宽换行，只逐步露出文本，避免先挤出多行随后缩回。 */
private fun Modifier.inputViewport(editor: TextFieldState): Modifier = clipToBounds().layout { measurable, constraints ->
    val visibleWidth = constraints.minWidth
    val textWidth = if (editor.text.isEmpty()) visibleWidth else constraints.maxWidth
    val input = measurable.measure(constraints.copy(minWidth = textWidth, maxWidth = textWidth))
    layout(visibleWidth, input.height) { input.placeRelative(0, 0) }
}

private fun Modifier.animateInputHeight(reduced: Boolean): Modifier =
    if (reduced) this else animateContentSize(MotionSpecs.morph<IntSize>(reduced), alignment = Alignment.BottomStart)

private data class ComposerMeasuredControls(
    val input: Measurable,
    val selectors: Measurable,
    val attach: Placeable,
    val extra: Placeable,
    val primary: Placeable,
    val leftSectionWidth: Int,
    val maxW: Int,
    val gap: Int,
    val tierGap: Int,
    val minRowHeight: Int,
)

private fun MeasureScope.measureComposerSlots(
    measurables: List<Measurable>,
    constraints: Constraints,
    fraction: Float,
): MeasureResult {
    val loose = constraints.copy(minWidth = 0, minHeight = 0)
    val attach = measurables.first { it.layoutId == SLOT_ATTACH }.measure(loose)
    val extra = measurables.first { it.layoutId == SLOT_EXTRA_LEADING }.measure(loose)
    val primary = measurables.first { it.layoutId == SLOT_PRIMARY }.measure(loose)
    val gap = Dimensions.SpaceSmall.roundToPx()
    val leftWidth = attach.width + if (extra.width > 0) gap + extra.width else 0
    val maxW = if (constraints.hasBoundedWidth) constraints.maxWidth else leftWidth + gap + primary.width + gap + 200.dp.roundToPx()
    val slots = ComposerMeasuredControls(
        input = measurables.first { it.layoutId == SLOT_INPUT },
        selectors = measurables.first { it.layoutId == SLOT_SELECTORS },
        attach = attach,
        extra = extra,
        primary = primary,
        leftSectionWidth = leftWidth,
        maxW = maxW,
        gap = gap,
        tierGap = Dimensions.SpaceTiny.roundToPx(),
        minRowHeight = Dimensions.ComposerMinHeight.roundToPx(),
    )
    return placeComposerRows(slots, constraints.maxHeight, fraction)
}

/** 高度和输入位置共用同一进度，按钮与卡片底缘保持固定间距。 */
private fun MeasureScope.placeComposerRows(
    slots: ComposerMeasuredControls,
    maxHeight: Int,
    fraction: Float,
): MeasureResult {
    val inputStart = slots.leftSectionWidth + slots.gap
    val remaining = (slots.maxW - inputStart - slots.primary.width - slots.gap).coerceAtLeast(0)
    // 先让出工具栏再横向展开，收起时沿原路返回，两侧按钮始终保留完整热区。
    val rise = (fraction * 2f).coerceAtMost(1f)
    val widen = (fraction * 2f - 1f).coerceAtLeast(0f)
    val width = lerp(remaining, slots.maxW, widen)
    val input = slots.input.measure(Constraints(width, slots.maxW, 0, maxHeight))
    val selectors = slots.selectors.measure(Constraints(0, remaining, 0, maxHeight))
    val toolbarHeight = maxOf(slots.minRowHeight, slots.attach.height, slots.extra.height, selectors.height, slots.primary.height)
    val compact = maxOf(toolbarHeight, input.height)
    val height = lerp(compact, input.height + slots.tierGap + toolbarHeight, rise)
    val toolbarY = lerp((compact - toolbarHeight) / 2, input.height + slots.tierGap, rise)
    val inputY = lerp((compact - input.height) / 2, 0, rise)
    return layout(slots.maxW, height) {
        fun center(control: Placeable) = toolbarY + (toolbarHeight - control.height) / 2
        input.placeRelative(lerp(inputStart, 0, widen), inputY)
        slots.attach.placeRelative(0, center(slots.attach))
        if (slots.extra.width > 0) slots.extra.placeRelative(slots.attach.width + slots.gap, center(slots.extra))
        // 等输入区让出整行空间再放置选择器，避免覆盖文本或同时命中两个操作。
        if (selectors.width > 0 && toolbarY >= inputY + input.height) {
            selectors.placeRelative(inputStart, center(selectors))
        }
        slots.primary.placeRelative((slots.maxW - slots.primary.width).coerceAtLeast(0), center(slots.primary))
    }
}

/** 文本输入区：保留 `contentReceiver` IME 图片粘贴、多行最大高度内滚动及重组计数探针。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UnifiedComposerInputField(
    editor: TextFieldState,
    inputTransformation: InputTransformation,
    placeholder: String,
    inputContentDescription: String,
    enabled: Boolean,
    maxLines: Int,
    onFocusChange: (Boolean) -> Unit,
    onPasteImages: ((PastedImageContent) -> Unit)?,
    appearance: UnifiedComposerAppearance,
) {
    LocalWorkbenchCompositionObserver.current?.invoke("composer_input")
    val receiver = rememberImagePasteListener(onPasteImages)
    TextField(
        state = editor,
        inputTransformation = inputTransformation,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Dimensions.MinimumTouchTarget)
            .then(if (onPasteImages != null) Modifier.contentReceiver(receiver) else Modifier)
            .onFocusChanged { onFocusChange(it.isFocused) }
            .semantics { contentDescription = inputContentDescription }
            .testTag(appearance.inputTestTag),
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = maxLines.coerceAtLeast(1)),
        textStyle = MaterialTheme.typography.bodyLarge,
        contentPadding = PaddingValues(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceCompact),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
            disabledTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        placeholder = {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun rememberImagePasteListener(
    onPasteImages: ((PastedImageContent) -> Unit)?,
): ReceiveContentListener {
    val resolver = LocalContext.current.contentResolver
    val currentOnPasteImages by rememberUpdatedState(onPasteImages)
    return remember(resolver) {
        ReceiveContentListener { content ->
            val callback = currentOnPasteImages ?: return@ReceiveContentListener content
            val images = mutableListOf<Uri>()
            val remaining = content.consume { item ->
                val uri = item.uri
                val type = uri?.let { runCatching { resolver.getType(it) }.getOrNull() }
                val image = uri?.scheme == "content" &&
                    (type?.startsWith("image/") ?: content.clipMetadata.clipDescription.hasMimeType("image/*"))
                if (image) images += checkNotNull(uri)
                image
            }
            if (images.isNotEmpty()) {
                callback(PastedImageContent(images.distinct(), content.platformTransferableContent?.extras))
            }
            remaining
        }
    }
}

private const val SLOT_INPUT = "input"
private const val SLOT_ATTACH = "attach"
private const val SLOT_EXTRA_LEADING = "extra_leading"
private const val SLOT_SELECTORS = "selectors"
private const val SLOT_PRIMARY = "primary"
