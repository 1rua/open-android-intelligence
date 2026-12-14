package com.openandroidintelligence.mobile.onboarding.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.OutlinedButton
import com.openandroidintelligence.design.components.PrimaryAction
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.ui.resources.R as UiR
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.onboarding.components.OnboardingStepHeader
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.mobile.onboarding.components.TerminalBlockView
import com.openandroidintelligence.mobile.onboarding.components.halftone
import com.openandroidintelligence.mobile.onboarding.data.RemoteTutorial
import com.openandroidintelligence.mobile.onboarding.data.RemoteTutorials
import com.openandroidintelligence.mobile.onboarding.data.TutorialStep
import com.openandroidintelligence.mobile.onboarding.motion.RevealOrigin
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced

/**
 * Remote 连接指引页。
 *
 * 连接指引沿用同一套模板（Tab → 名称/定位/元数据 → 分步卡片 → 官方仓库），
 * 差异只在 [RemoteTutorial] 数据里。新增一个 Agent 宿主不需要改这个文件。
 *
 * 步骤卡片刻意做成「编号 + 标题 + 说明 + 可复制的终端框 + 验证提示」的固定结构：
 * - 编号与左侧竖线把多步串成一条可执行路径；
 * - 终端框的语境标签（Terminal / Environment / DSH）告诉用户在**哪个环境**执行；
 * - 验证提示回答「我怎么知道我成了」，避免用户执行完不知道对错。
 */
@Composable
fun RemoteGuideScreen(
    selectedGatewayId: String,
    onSelectGateway: (String) -> Unit,
    onDone: (RevealOrigin) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tutorial = RemoteTutorials.byId(androidx.compose.ui.platform.LocalContext.current, selectedGatewayId)
    val uriHandler = LocalUriHandler.current
    val reduceMotion = LocalMotionPolicy.current.isReduced

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("onboarding-guide"),
    ) {
        OnboardingStepHeader(
            categoryTitle = "REMOTE GUIDE",
            stepIndex = 5,
            totalSteps = 5,
            onBack = onBack,
        )

        GatewayTabs(tutorial, onSelectGateway)

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .widthIn(max = Dimensions.FormWidth)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = Dimensions.ScreenHorizontal),
        ) {
            AnimatedContent(
                targetState = tutorial,
                transitionSpec = {
                    val fade = MotionSpecs.effectsDefault<Float>(reduceMotion)
                    val enter = if (reduceMotion) fadeIn(fade) else {
                        fadeIn(fade) + slideInVertically(MotionSpecs.spatialDefault(false)) { it / 42 }
                    }
                    (enter togetherWith fadeOut(fade)).using(
                        androidx.compose.animation.SizeTransform { _, _ -> MotionSpecs.morph(reduceMotion) },
                    )
                },
                label = "gateway-tutorial",
            ) { active ->
                TutorialBody(
                    tutorial = active,
                    onOpenRepository = { uriHandler.openUri(active.repoUrl) },
                )
            }
        }

        GuideCompletion(onDone)
    }
}

@Composable
private fun GuideCompletion(onDone: (RevealOrigin) -> Unit) {
    var doneOrigin by remember { mutableStateOf<RevealOrigin?>(null) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                horizontal = Dimensions.ScreenHorizontal,
                vertical = Dimensions.SpaceMedium,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PrimaryAction(
            onClick = {
                val captured = doneOrigin
                onDone(captured ?: RevealOrigin(
                    center = androidx.compose.ui.geometry.Offset.Zero,
                    size = IntSize(320, 52),
                ))
            },
            modifier = Modifier
                .widthIn(max = Dimensions.FormWidth)
                .fillMaxWidth()
                .heightIn(min = Dimensions.MinimumTouchTarget + Dimensions.SpaceSmall)
                .onGloballyPositioned { coords ->
                    val bounds = coords.boundsInRoot()
                    doneOrigin = RevealOrigin(center = bounds.center, size = bounds.size.toIntSize())
                }
                .testTag("onboarding-guide-done"),
        ) {
            Text(text = stringResource(UiR.string.conn_onboarding_guide_btn_deployed), style = MaterialTheme.typography.labelLarge)
            Spacer(modifier = Modifier.width(Dimensions.SpaceSmall))
            Text(text = "→", style = MaterialTheme.typography.labelLarge)
        }
        Spacer(modifier = Modifier.height(Dimensions.SpaceTiny))
        Text(
            text = stringResource(UiR.string.conn_onboarding_guide_hint_incomplete),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 使用教程本身的稳定标识，旧偏好可回到当前受支持的入口。 */
@Composable
private fun GatewayTabs(current: RemoteTutorial, onSelectGateway: (String) -> Unit) {
    val tutorials = RemoteTutorials.all(androidx.compose.ui.platform.LocalContext.current)
    val selected = tutorials.indexOfFirst { it.id == current.id }
    PrimaryTabRow(selectedTabIndex = selected) {
        tutorials.forEach { tutorial ->
            val description = stringResource(UiR.string.conn_onboarding_guide_title_format, tutorial.shortName)
            Tab(
                selected = tutorial.id == current.id,
                onClick = { onSelectGateway(tutorial.id) },
                text = { Text(tutorial.shortName) },
                modifier = Modifier.testTag("gateway-tab-${tutorial.id}")
                    .semantics { contentDescription = description },
            )
        }
    }
}

/** 教程正文：名称 → 定位 → 元数据 chip → 分步卡片 → 官方仓库。 */
@Composable
private fun TutorialBody(
    tutorial: RemoteTutorial,
    onOpenRepository: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .halftone(alpha = 0.10f, dotSpacing = 9.dp)
            .padding(top = Dimensions.SpaceSmall),
    ) {
        Text(
            text = tutorial.displayName,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
        Text(
            text = tutorial.tagline,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(Dimensions.SpaceCompact))

        // 元数据 chip：语言/协议/插件版本，用等宽字排技术参数。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            tutorial.chips.forEach { chip ->
                Box(
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.extraSmall)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .border(
                            Dimensions.StrokeHairline,
                            MaterialTheme.colorScheme.outlineVariant,
                            MaterialTheme.shapes.extraSmall,
                        )
                        .padding(horizontal = Dimensions.SpaceSmall, vertical = 3.dp),
                ) {
                    Text(
                        text = chip.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
        tutorial.steps.forEachIndexed { index, step ->
            TutorialStepRow(
                index = index + 1,
                step = step,
                isLast = index == tutorial.steps.lastIndex,
            )
        }

        // ===== 官方仓库入口 =====
        Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
        val openRepoDesc = stringResource(UiR.string.conn_onboarding_guide_open_repo_format, tutorial.repoUrl)
        OutlinedButton(
            onClick = onOpenRepository,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = openRepoDesc },
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Spacer(modifier = Modifier.width(Dimensions.SpaceSmall))
            Text(
                text = stringResource(UiR.string.conn_onboarding_guide_repo_label),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.width(Dimensions.SpaceSmall))
            Text(
                text = tutorial.repoUrl.removePrefix("https://"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
    }
}

/**
 * 一步教程。
 *
 * 左侧序号圆点 + 连接竖线构成路径；最后一步不画竖线，避免线悬在页面底部。
 */
@Composable
private fun TutorialStepRow(
    index: Int,
    step: TutorialStep,
    isLast: Boolean,
) {
    val stateColors = LocalAppStateColors.current
    Row(modifier = Modifier.fillMaxWidth()) {
        // ---- 左侧路径列 ----
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.width(Dimensions.SpaceLarge + Dimensions.SpaceSmall),
        ) {
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = Dimensions.Icon, minHeight = Dimensions.Icon)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(
                        Dimensions.StrokeHairline,
                        MaterialTheme.colorScheme.onSurfaceVariant,
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = index.toString().padStart(2, '0'),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!isLast) {
                Box(
                    modifier = Modifier
                        .width(Dimensions.StrokeHairline)
                        .height(Dimensions.SpaceLarge + Dimensions.SpaceXLarge)
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
            }
        }

        Spacer(modifier = Modifier.width(Dimensions.SpaceCompact))

        // ---- 右侧内容 ----
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = step.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(Dimensions.SpaceTiny))
            Text(
                text = step.body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            step.terminal?.let { block ->
                Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
                TerminalBlockView(block = block)
            }
            step.verifyHint?.let { hint ->
                Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(Dimensions.SpaceCompact),
                ) {
                    Box(
                        modifier = Modifier
                            .width(2.dp)
                            .heightIn(min = 34.dp)
                            .background(stateColors.success),
                    )
                    Spacer(modifier = Modifier.width(Dimensions.SpaceCompact))
                    Column {
                        Text(
                            text = stringResource(UiR.string.conn_onboarding_guide_verified_preview),
                            style = MaterialTheme.typography.labelSmall,
                            color = stateColors.success,
                        )
                        Spacer(modifier = Modifier.height(Dimensions.SpaceTiny))
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
        }
    }
}

/** [androidx.compose.ui.geometry.Size] → [IntSize]：RevealOrigin 需要整数尺寸。 */
private fun androidx.compose.ui.geometry.Size.toIntSize(): IntSize =
    IntSize(width = width.toInt(), height = height.toInt())
