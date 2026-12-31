package com.openandroidintelligence.conversation.composer

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorPosition
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.motion.SharedTransitionKeys
import com.openandroidintelligence.conversation.motion.m3SharedBounds
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 底部工具栏内的模型与思考强度选择胶囊，按非空能力动态渲染。 */
@Composable
internal fun ComposerCapabilitySelectors(
    selector: ComposerModelSelectorState,
    enabled: Boolean,
    onMenuVisibilityChanged: (Boolean) -> Unit,
) {
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var effortMenuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(modelMenuExpanded, effortMenuExpanded) {
        onMenuVisibilityChanged(modelMenuExpanded || effortMenuExpanded)
    }

    val interactive = enabled && !selector.busy
    BoxWithConstraints {
        val labelWidths = selectorLabelWidths(maxWidth, selector.models.isNotEmpty() && selector.efforts.isNotEmpty())
        ComposerSelectorRow(selector, interactive, modelMenuExpanded, effortMenuExpanded, labelWidths,
            onModelMenu = { modelMenuExpanded = it }, onEffortMenu = { effortMenuExpanded = it })
    }
}

private data class SelectorLabelWidths(val model: Dp, val effort: Dp)

/** 先给两个胶囊留出间隔、图标与内边距，窄到无法全容纳时仍可横向滑动。 */
private fun selectorLabelWidths(available: Dp, showBoth: Boolean): SelectorLabelWidths {
    if (!showBoth) return SelectorLabelWidths(SelectorPillMaxTextWidth, SelectorPillMaxTextWidth)
    val labels = (available - 112.dp).coerceAtLeast(0.dp)
    val effort = (labels * 0.35f).coerceIn(36.dp, SelectorPillMaxTextWidth)
    val model = (labels - effort).coerceIn(28.dp, SelectorPillMaxTextWidth)
    return SelectorLabelWidths(model, effort)
}

@Composable
private fun ComposerSelectorRow(
    selector: ComposerModelSelectorState,
    interactive: Boolean,
    modelMenuExpanded: Boolean,
    effortMenuExpanded: Boolean,
    labelWidths: SelectorLabelWidths,
    onModelMenu: (Boolean) -> Unit,
    onEffortMenu: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .horizontalScroll(rememberScrollState())
            .testTag(UnifiedComposerTags.TOOLBAR),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        ComposerModelDropdown(selector, interactive, modelMenuExpanded, labelWidths.model, onModelMenu)
        if (selector.efforts.isNotEmpty()) {
            val label = selector.currentEffortLabel?.takeIf { it.isNotBlank() }
                ?: stringResource(UiR.string.composer_effort_selector_default)
            ComposerOptionDropdownPill(
                label = label,
                contentDescription = stringResource(UiR.string.composer_effort_selector_cd, label),
                options = selector.efforts.map { ComposerModelOption(it.id, it.label) },
                selectedKey = selector.currentEffortId,
                expanded = effortMenuExpanded,
                onExpandedChange = onEffortMenu,
                enabled = interactive,
                busy = selector.busy,
                onSelect = selector.onSelectEffort,
                pillTestTag = UnifiedComposerTags.EFFORT_SELECTOR,
                labelMaxWidth = labelWidths.effort,
            )
        }
    }
}

@Composable
private fun ComposerModelDropdown(
    selector: ComposerModelSelectorState,
    interactive: Boolean,
    modelMenuExpanded: Boolean,
    labelMaxWidth: Dp,
    onExpandedChange: (Boolean) -> Unit,
) {
    if (selector.models.isNotEmpty()) {
        val label = selector.currentModelLabel?.takeIf { it.isNotBlank() }
            ?: stringResource(UiR.string.composer_model_selector_default)
        ComposerOptionDropdownPill(
            label = label,
            contentDescription = stringResource(UiR.string.composer_model_selector_cd, label),
            options = selector.models,
            selectedKey = selector.currentModelKey,
            expanded = modelMenuExpanded,
            onExpandedChange = onExpandedChange,
            enabled = interactive,
            busy = selector.busy,
            onSelect = selector.onSelectModel,
            pillTestTag = UnifiedComposerTags.MODEL_SELECTOR,
            labelMaxWidth = labelMaxWidth,
        )
    }
}

@Composable
private fun ComposerOptionDropdownPill(
    label: String,
    contentDescription: String,
    options: List<ComposerModelOption>,
    selectedKey: String?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    enabled: Boolean,
    busy: Boolean,
    onSelect: (String) -> Unit,
    pillTestTag: String,
    labelMaxWidth: Dp,
) {
    var anchor by remember { mutableStateOf(Rect.Zero) }
    Box(Modifier.onGloballyPositioned { anchor = it.boundsInWindow() }) {
        ComposerSelectorPill(
            label = label,
            contentDescription = contentDescription,
            enabled = enabled,
            busy = busy,
            onClick = { onExpandedChange(true) },
            labelMaxWidth = labelMaxWidth,
            modifier = Modifier.testTag(pillTestTag),
        )
        DropdownMenuPopup(
            expanded = expanded,
            modifier = Modifier.heightIn(max = menuHeightLimit(anchor)),
            popupPositionProvider = MenuDefaults.rememberDropdownMenuPopupPositionProvider(MenuAnchorPosition.Above),
            onDismissRequest = { onExpandedChange(false) },
        ) {
            // 先给出菜单宽度，让列表按可用高度测量，避免查询未渲染项的固有尺寸。
            Box(Modifier.weight(1f, fill = false).width(OptionMenuWidth)) {
                val optionTag = if (pillTestTag == UnifiedComposerTags.MODEL_SELECTOR) UnifiedComposerTags::modelOption
                else UnifiedComposerTags::effortOption
                ComposerOptionMenu(options, selectedKey, enabled, optionTag) {
                    onExpandedChange(false)
                    onSelect(it)
                }
            }
        }
    }
}

/** 标题与选项共享菜单的滚动区域，按提供商首次出现的顺序分组。 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ComposerOptionMenu(
    options: List<ComposerModelOption>,
    selectedKey: String?,
    enabled: Boolean,
    optionTag: (String) -> String,
    onSelect: (String) -> Unit,
) {
    val groups = remember(options) { options.groupBy { it.providerId } }
    DropdownMenuGroup(shapes = MenuDefaults.groupShapes()) {
        // 弹出菜单拥有独立窗口，需要在列表上为系统测试重新启用资源标识。
        LazyColumn(Modifier.selectableGroup().semantics { testTagsAsResourceId = true }) {
            groups.forEach { (id, models) ->
                val provider = models.first().providerName?.takeIf(String::isNotBlank) ?: id
                if (!provider.isNullOrBlank()) providerHeading(provider)
                items(models) { model ->
                    ComposerOptionRow(model.label, model.key == selectedKey, enabled, optionTag(model.testId)) {
                        onSelect(model.key)
                    }
                }
            }
        }
    }
}

private fun LazyListScope.providerHeading(name: String) {
    item {
        MenuDefaults.DropdownMenuGroupLabel {
            Text(name, Modifier.semantics { heading() }, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun ComposerOptionRow(label: String, isSelected: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        modifier = Modifier.testTag(tag).semantics {
            role = Role.RadioButton
            selected = isSelected
        },
        trailingIcon = if (isSelected) {
            { Icon(Icons.Default.Check, null, Modifier.size(Dimensions.SmallIcon), tint = MaterialTheme.colorScheme.primary) }
        } else null,
        enabled = enabled,
        onClick = onClick,
    )
}

/** 根据窗口中入口上下两侧的可见高度约束菜单，避开状态栏、挖孔和软键盘。 */
@Composable
private fun menuHeightLimit(anchor: Rect): Dp {
    val window = LocalWindowInfo.current.containerSize
    val safe = WindowInsets.safeDrawing
    return with(LocalDensity.current) {
        val above = anchor.top - safe.getTop(this)
        val below = window.height - safe.getBottom(this) - anchor.bottom
        (maxOf(above, below).toDp() - OptionMenuVerticalMargin).coerceAtLeast(Dimensions.MinimumTouchTarget)
    }
}

@Composable
private fun ComposerSelectorPill(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    labelMaxWidth: Dp,
    modifier: Modifier = Modifier,
) {
    AssistChip(
        onClick = onClick,
        modifier = modifier.heightIn(min = Dimensions.MinimumTouchTarget)
            .semantics { this.contentDescription = contentDescription },
        enabled = enabled,
        label = {
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = labelMaxWidth),
            )
        },
        trailingIcon = {
            if (busy) {
                ComposerBusyIndicator()
            } else {
                Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(AssistChipDefaults.IconSize))
            }
        },
    )
}

/** 减少动态时保留进行中语义，不播放循环动画。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ComposerBusyIndicator(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val icon = modifier.size(AssistChipDefaults.IconSize)
    if (LocalMotionPolicy.current.isReduced) {
        Icon(Icons.Default.HourglassEmpty, null, icon.progressSemantics(), tint = color)
    } else {
        LoadingIndicator(modifier = icon, color = color)
    }
}

/** 附件和扩展操作共用同一个官方次级图标按钮。 */
@Composable
fun ComposerCircleIconAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    FilledTonalIconButton(
        onClick = onClick,
        modifier = modifier.size(Dimensions.MinimumTouchTarget),
        enabled = enabled,
        shapes = IconButtonDefaults.shapes(),
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Icon(icon, contentDescription)
    }
}

/** 发送与录音发送使用同一共享边界。由图标按钮负责形变、波纹和禁用色。 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun ComposerActionButton(
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shared: Boolean = true,
    send: Boolean = true,
    content: @Composable () -> Unit,
) {
    val bounds = if (shared) {
        Modifier.m3SharedBounds(
            SharedTransitionKeys.composerAction("send-stop"),
            clipShape = IconButtonDefaults.filledShape,
        )
    } else {
        Modifier
    }
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.then(bounds).semantics { contentDescription = description },
        shapes = IconButtonDefaults.shapes(),
        colors = if (send) {
            IconButtonDefaults.filledIconButtonColors()
        } else {
            IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        content = content,
    )
}

/** 右侧单一动态主操作按钮（停止 / 发送 / 语音三态平滑形变）。 */
@Composable
internal fun UnifiedComposerPrimaryAction(
    actionState: ComposerActionState,
    labels: ComposerResolvedLabels,
    appearance: UnifiedComposerAppearance,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onVoiceClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val width by animateDpAsState(
        targetValue = if (actionState.primaryMode == UnifiedComposerPrimaryMode.STOP) StopActionWidth else Dimensions.ComposerPrimaryAction,
        animationSpec = MotionSpecs.morph(reduced),
        label = "unified-primary-width",
    )
    val activeDescription = when (actionState.primaryMode) {
        UnifiedComposerPrimaryMode.STOP -> if (actionState.waitingCancel) labels.stoppingDesc else labels.stopDesc
        UnifiedComposerPrimaryMode.SEND -> labels.sendDesc
        UnifiedComposerPrimaryMode.VOICE -> labels.voiceDesc
    }
    val onClick = when (actionState.primaryMode) {
        UnifiedComposerPrimaryMode.STOP -> onStop
        UnifiedComposerPrimaryMode.SEND -> onSend
        UnifiedComposerPrimaryMode.VOICE -> onVoiceClick
    }
    ComposerActionButton(
        description = activeDescription,
        onClick = onClick,
        modifier = modifier.width(width).height(Dimensions.ComposerPrimaryAction),
        enabled = actionState.primaryEnabled,
        shared = appearance.useSharedBounds,
        send = actionState.primaryMode == UnifiedComposerPrimaryMode.SEND,
    ) {
        PrimaryActionIconSwap(actionState.primaryMode, reduced, appearance)
    }
}

@Composable
private fun PrimaryActionIconSwap(
    mode: UnifiedComposerPrimaryMode,
    reduced: Boolean,
    appearance: UnifiedComposerAppearance,
) {
    AnimatedContent(
        targetState = mode,
        transitionSpec = {
            if (reduced) {
                fadeIn(MotionSpecs.reducedFade()) togetherWith fadeOut(MotionSpecs.reducedFade())
            } else {
                (fadeIn(MotionSpecs.effectsFast(false)) + scaleIn(MotionSpecs.spatialFast(false), initialScale = 0.8f))
                    .togetherWith(fadeOut(MotionSpecs.effectsFast(false)) + scaleOut(MotionSpecs.spatialFast(false), targetScale = 0.8f))
            }
        },
        label = "unified-primary-icon",
    ) { currentMode ->
        Icon(
            imageVector = when (currentMode) {
                UnifiedComposerPrimaryMode.STOP -> appearance.stopIcon
                UnifiedComposerPrimaryMode.SEND -> appearance.sendIcon
                UnifiedComposerPrimaryMode.VOICE -> appearance.voiceIcon
            },
            contentDescription = null,
            modifier = Modifier.size(Dimensions.Icon),
        )
    }
}

// 对齐 Material 3 菜单项最大宽度和菜单与窗口边缘的垂直间距。
private val OptionMenuWidth = 280.dp
private val OptionMenuVerticalMargin = 48.dp
private val StopActionWidth = 56.dp
private val SelectorPillMaxTextWidth = 144.dp
