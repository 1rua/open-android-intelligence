package com.openandroidintelligence.conversation.composer

import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.workbench.LocalWorkbenchCompositionObserver
import com.openandroidintelligence.conversation.workbench.PastedImageContent
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlin.math.ceil

/** 单一 20dp 圆角输入卡片：紧凑单行与展开双层共用同一个输入节点以保焦点连续。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun UnifiedComposerInputCard(
    editor: TextFieldState,
    editorKey: Any?,
    inputTransformation: InputTransformation,
    labels: ComposerResolvedLabels,
    expanded: Boolean,
    focused: Boolean,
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
    val reduced = LocalMotionPolicy.current.isReduced
    val borderColorState = animateColorAsState(
        targetValue = if (appearance.showFocusBorder && focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0f),
        animationSpec = MotionSpecs.effectsFast(reduced),
        label = "unified-composer-focus-border",
    )
    val sizeSpec = if (expanded) MotionSpecs.expand<IntSize>(reduced) else MotionSpecs.collapse<IntSize>(reduced)
    val cardModifier = modifier
        .animateContentSize(sizeSpec)
        .composerFocusBorder(appearance.showFocusBorder, borderColorState)
        .semantics { if (expanded) stateDescription = labels.expandedDesc }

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

private fun Modifier.composerFocusBorder(
    enabled: Boolean,
    borderColorState: State<Color>,
): Modifier = drawWithContent {
    drawContent()
    val color = if (enabled) borderColorState.value else Color.Transparent
    if (color.alpha <= 0f) return@drawWithContent
    val strokePx = if (Dimensions.StrokeHairline == Dp.Hairline) 1f else ceil(Dimensions.StrokeHairline.toPx())
    val halfStroke = strokePx / 2f
    val radiusPx = (AppRadius.Card.toPx() - halfStroke).coerceAtLeast(0f)
    drawRoundRect(
        color = color,
        topLeft = Offset(halfStroke, halfStroke),
        size = Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f)),
        cornerRadius = CornerRadius(radiusPx, radiusPx),
        style = Stroke(width = strokePx),
    )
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
    val hasCapabilities = selector != null && (selector.models.isNotEmpty() || selector.efforts.isNotEmpty())
    val primaryTag = appearance.primaryActionTestTag
        ?: if (actionState.primaryMode == UnifiedComposerPrimaryMode.VOICE) "chat-composer-voice" else "chat-composer-send"

    Layout(
        content = {
            Box(Modifier.layoutId(SLOT_INPUT)) {
                key(editorKey) {
                    UnifiedComposerInputField(
                        editor, inputTransformation, labels.placeholderText, labels.inputDesc,
                        state.enabled, state.maxLines, onFocusChange, callbacks.onPasteImages, appearance.inputTestTag,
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
                if (expanded && hasCapabilities && selector != null) {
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
        measureComposerSlots(measurables, constraints, expanded)
    }
}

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
    expanded: Boolean,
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
    return if (!expanded) layoutCompactComposer(slots, constraints) else layoutExpandedComposer(slots, constraints)
}

private fun MeasureScope.layoutCompactComposer(
    slots: ComposerMeasuredControls,
    constraints: Constraints,
): MeasureResult {
    val selectorsPlaceable = slots.selectors.measure(Constraints.fixed(0, 0))
    val inputW = (slots.maxW - slots.leftSectionWidth - slots.gap - slots.primary.width - slots.gap).coerceAtLeast(0)
    val inputPlaceable = slots.input.measure(Constraints(inputW, inputW, 0, constraints.maxHeight))
    val totalHeight = maxOf(slots.minRowHeight, slots.attach.height, slots.extra.height, inputPlaceable.height, slots.primary.height)
    return layout(slots.maxW, totalHeight) {
        slots.attach.placeRelative(0, (totalHeight - slots.attach.height) / 2)
        if (slots.extra.width > 0) slots.extra.placeRelative(slots.attach.width + slots.gap, (totalHeight - slots.extra.height) / 2)
        inputPlaceable.placeRelative(slots.leftSectionWidth + slots.gap, (totalHeight - inputPlaceable.height) / 2)
        selectorsPlaceable.placeRelative(0, 0)
        slots.primary.placeRelative((slots.maxW - slots.primary.width).coerceAtLeast(0), (totalHeight - slots.primary.height) / 2)
    }
}

private fun MeasureScope.layoutExpandedComposer(
    slots: ComposerMeasuredControls,
    constraints: Constraints,
): MeasureResult {
    val inputPlaceable = slots.input.measure(Constraints(slots.maxW, slots.maxW, 0, constraints.maxHeight))
    val selectorsMaxW = (slots.maxW - slots.leftSectionWidth - slots.gap - slots.primary.width - slots.gap).coerceAtLeast(0)
    val selectorsPlaceable = slots.selectors.measure(Constraints(0, selectorsMaxW, 0, constraints.maxHeight))
    val toolbarH = maxOf(slots.minRowHeight, slots.attach.height, slots.extra.height, selectorsPlaceable.height, slots.primary.height)
    val toolbarY = inputPlaceable.height + slots.tierGap
    return layout(slots.maxW, toolbarY + toolbarH) {
        inputPlaceable.placeRelative(0, 0)
        slots.attach.placeRelative(0, toolbarY + (toolbarH - slots.attach.height) / 2)
        if (slots.extra.width > 0) slots.extra.placeRelative(slots.attach.width + slots.gap, toolbarY + (toolbarH - slots.extra.height) / 2)
        if (selectorsPlaceable.width > 0) selectorsPlaceable.placeRelative(slots.leftSectionWidth + slots.gap, toolbarY + (toolbarH - selectorsPlaceable.height) / 2)
        slots.primary.placeRelative((slots.maxW - slots.primary.width).coerceAtLeast(0), toolbarY + (toolbarH - slots.primary.height) / 2)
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
    testTag: String,
) {
    LocalWorkbenchCompositionObserver.current?.invoke("composer_input")
    val receiver = rememberImagePasteListener(onPasteImages)
    BasicTextField(
        state = editor,
        inputTransformation = inputTransformation,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onPasteImages != null) Modifier.contentReceiver(receiver) else Modifier)
            .onFocusChanged { onFocusChange(it.isFocused) }
            .semantics { contentDescription = inputContentDescription }
            .testTag(testTag),
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = maxLines.coerceAtLeast(1)),
        textStyle = MaterialTheme.typography.bodyLarge.copy(
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorator = { innerTextField ->
            Box(Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceCompact)) {
                if (editor.text.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                innerTextField()
            }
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
