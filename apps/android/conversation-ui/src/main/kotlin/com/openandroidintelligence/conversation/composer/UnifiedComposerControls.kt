package com.openandroidintelligence.conversation.composer

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.bouncyClickable
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.motion.SharedTransitionKeys
import com.openandroidintelligence.conversation.motion.m3SharedBounds
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlin.math.roundToInt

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
    Row(
        modifier = Modifier
            .horizontalScroll(rememberScrollState())
            .testTag(UnifiedComposerTags.TOOLBAR),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (selector.models.isNotEmpty()) {
            val label = selector.currentModelLabel?.takeIf { it.isNotBlank() }
                ?: stringResource(UiR.string.composer_model_selector_default)
            ComposerOptionDropdownPill(
                label = label,
                contentDescription = stringResource(UiR.string.composer_model_selector_cd, label),
                options = selector.models.map { it.key to it.label },
                selectedLabel = selector.currentModelLabel,
                expanded = modelMenuExpanded,
                onExpandedChange = { modelMenuExpanded = it },
                enabled = interactive,
                busy = selector.busy,
                onSelect = selector.onSelectModel,
                pillTestTag = UnifiedComposerTags.MODEL_SELECTOR,
            )
        }
        if (selector.efforts.isNotEmpty()) {
            val label = selector.currentEffortLabel?.takeIf { it.isNotBlank() }
                ?: stringResource(UiR.string.composer_effort_selector_default)
            ComposerOptionDropdownPill(
                label = label,
                contentDescription = stringResource(UiR.string.composer_effort_selector_cd, label),
                options = selector.efforts.map { it.id to it.label },
                selectedLabel = selector.currentEffortLabel,
                expanded = effortMenuExpanded,
                onExpandedChange = { effortMenuExpanded = it },
                enabled = interactive,
                busy = selector.busy,
                onSelect = selector.onSelectEffort,
                pillTestTag = UnifiedComposerTags.EFFORT_SELECTOR,
            )
        }
    }
}

@Composable
private fun ComposerOptionDropdownPill(
    label: String,
    contentDescription: String,
    options: List<Pair<String, String>>,
    selectedLabel: String?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    enabled: Boolean,
    busy: Boolean,
    onSelect: (String) -> Unit,
    pillTestTag: String,
) {
    Box {
        ComposerSelectorPill(
            label = label,
            contentDescription = contentDescription,
            enabled = enabled,
            busy = busy,
            onClick = { onExpandedChange(true) },
            modifier = Modifier.testTag(pillTestTag),
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            shape = RoundedCornerShape(AppRadius.Card),
        ) {
            options.forEach { (id, optionLabel) ->
                val isSelected = optionLabel == selectedLabel
                DropdownMenuItem(
                    text = { Text(text = optionLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingIcon = if (isSelected) {
                        {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(Dimensions.SmallIcon),
                            )
                        }
                    } else null,
                    onClick = {
                        onExpandedChange(false)
                        onSelect(id)
                    },
                )
            }
        }
    }
}

@Composable
private fun ComposerSelectorPill(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentAlpha = if (enabled) 1f else DisabledContentAlpha
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .heightIn(min = SelectorPillMinHeight)
            .clip(CircleShape)
            .semantics { this.contentDescription = contentDescription }
            .bouncyClickable(enabled = enabled, role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = Dimensions.SpaceCompact, end = Dimensions.SpaceSmall, top = Dimensions.SpaceTiny, bottom = Dimensions.SpaceTiny),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = SelectorPillMaxTextWidth),
            )
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(SelectorBusySpinnerSize),
                    strokeWidth = Dimensions.StrokeStitch,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
        }
    }
}

/** 圆形图标按钮：视觉直径 44dp、触摸目标 48dp，供「＋」与可选扩展前置按钮复用。 */
@Composable
fun ComposerCircleIconAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .size(Dimensions.MinimumTouchTarget)
            .clip(CircleShape)
            .bouncyClickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(Dimensions.ComposerControl),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else DisabledContentAlpha),
                    modifier = Modifier.size(Dimensions.Icon),
                )
            }
        }
    }
}

private data class PrimaryActionAnimatedStyle(
    val width: Dp,
    val shape: RoundedCornerShape,
    val scale: Float,
    val containerColor: Color,
    val contentColor: Color,
)

@Composable
private fun rememberPrimaryActionStyle(
    mode: UnifiedComposerPrimaryMode,
    enabled: Boolean,
    pressed: Boolean,
    reduced: Boolean,
): PrimaryActionAnimatedStyle {
    val isStop = mode == UnifiedComposerPrimaryMode.STOP
    val width by animateDpAsState(
        targetValue = if (isStop) StopActionWidth else Dimensions.ComposerPrimaryAction,
        animationSpec = MotionSpecs.spatialFast(reduced),
        label = "unified-primary-width",
    )
    val cornerPercent by animateFloatAsState(
        targetValue = when {
            enabled && pressed -> PressedActionCornerPercent
            isStop -> StopActionCornerPercent
            else -> 50f
        },
        animationSpec = MotionSpecs.spatialFast(reduced),
        label = "unified-primary-corner",
    )
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed && !reduced) MotionSpecs.PressScaleCompact else 1f,
        animationSpec = MotionSpecs.press(reduced),
        label = "unified-primary-scale",
    )
    val (targetBg, targetFg) = primaryActionColors(mode, enabled)
    val containerColor by animateColorAsState(targetBg, MotionSpecs.effectsFast(reduced), label = "unified-primary-container")
    val contentColor by animateColorAsState(targetFg, MotionSpecs.effectsFast(reduced), label = "unified-primary-content")
    return PrimaryActionAnimatedStyle(
        width = width,
        shape = RoundedCornerShape(percent = cornerPercent.coerceIn(0f, 50f).roundToInt()),
        scale = scale,
        containerColor = containerColor,
        contentColor = contentColor,
    )
}

@Composable
private fun primaryActionColors(
    mode: UnifiedComposerPrimaryMode,
    enabled: Boolean,
): Pair<Color, Color> = when {
    !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = DisabledContainerAlpha) to
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DisabledContentAlpha)
    mode == UnifiedComposerPrimaryMode.SEND -> MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
    mode == UnifiedComposerPrimaryMode.STOP -> MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurface
    else -> MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
}

/** 右侧单一动态主操作按钮（停止 / 发送 / 语音三态平滑形变）。 */
@OptIn(ExperimentalSharedTransitionApi::class)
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
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val style = rememberPrimaryActionStyle(actionState.primaryMode, actionState.primaryEnabled, pressed, reduced)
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
    val sharedModifier = if (appearance.useSharedBounds) {
        Modifier.m3SharedBounds(SharedTransitionKeys.composerAction("send-stop"), clipShape = style.shape)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .then(sharedModifier)
            .graphicsLayer {
                scaleX = style.scale
                scaleY = style.scale
            }
            .width(style.width.coerceAtLeast(Dimensions.MinimumTouchTarget))
            .height(Dimensions.ComposerPrimaryAction.coerceAtLeast(Dimensions.MinimumTouchTarget))
            .background(color = style.containerColor, shape = style.shape)
            .clip(style.shape)
            .semantics { contentDescription = activeDescription }
            .clickable(interactionSource, LocalIndication.current, actionState.primaryEnabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        PrimaryActionIconSwap(actionState.primaryMode, reduced, appearance, style.contentColor)
    }
}

@Composable
private fun PrimaryActionIconSwap(
    mode: UnifiedComposerPrimaryMode,
    reduced: Boolean,
    appearance: UnifiedComposerAppearance,
    tint: Color,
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
            tint = tint,
            modifier = Modifier.size(Dimensions.Icon),
        )
    }
}

private const val DisabledContainerAlpha = 0.12f
private const val DisabledContentAlpha = 0.38f
private val StopActionWidth = 56.dp
private const val StopActionCornerPercent = 36f
private const val PressedActionCornerPercent = 32f
private val SelectorPillMinHeight = 36.dp
private val SelectorPillMaxTextWidth = 144.dp
private val SelectorBusySpinnerSize = 14.dp
