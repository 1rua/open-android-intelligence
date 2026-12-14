package com.openandroidintelligence.mobile.onboarding.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.mobile.onboarding.components.OnboardingStepHeader
import com.openandroidintelligence.mobile.onboarding.components.TerminalBlockView
import com.openandroidintelligence.mobile.onboarding.data.RemoteTutorial
import com.openandroidintelligence.mobile.onboarding.data.RemoteTutorials
import com.openandroidintelligence.mobile.onboarding.data.TutorialStep
import com.openandroidintelligence.mobile.onboarding.motion.RevealOrigin
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 用户选择教程后查看具体步骤，确认结束后才进入登录流程。 */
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
        modifier = modifier.fillMaxSize().testTag("onboarding-guide"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        OnboardingStepHeader(
            categoryTitle = stringResource(UiR.string.onboarding_guide_step),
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
    OnboardingNextAction(
        label = stringResource(UiR.string.conn_onboarding_guide_btn_deployed),
        tag = "onboarding-guide-done",
        onNext = { onDone(doneOrigin ?: RevealOrigin(androidx.compose.ui.geometry.Offset.Zero, IntSize(320, 52))) },
        buttonModifier = Modifier.onGloballyPositioned { coords ->
            val bounds = coords.boundsInRoot()
            doneOrigin = RevealOrigin(bounds.center, bounds.size.toIntSize())
        },
    ) {
        Text(
            text = stringResource(UiR.string.conn_onboarding_guide_hint_incomplete),
            modifier = Modifier.padding(top = Dimensions.SpaceSmall),
            style = MaterialTheme.typography.bodySmall,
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

/** 按实际步骤生成分组列表，复制按钮和官方仓库入口各自保留独立操作。 */
@Composable
private fun TutorialBody(tutorial: RemoteTutorial, onOpenRepository: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = Dimensions.SpaceLarge)) {
        StepIntroduction(tutorial.displayName, tutorial.tagline)
        Spacer(Modifier.height(Dimensions.SpaceLarge))
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            tutorial.steps.forEachIndexed { index, step ->
                TutorialStepRow(index, tutorial.steps.size, step)
            }
        }
        Spacer(Modifier.height(Dimensions.SpaceMedium))
        val description = stringResource(UiR.string.conn_onboarding_guide_open_repo_format, tutorial.repoUrl)
        OutlinedButton(
            onClick = onOpenRepository,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget)
                .semantics { contentDescription = description },
        ) {
            Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(Dimensions.SmallIcon))
            Spacer(Modifier.width(Dimensions.SpaceSmall))
            Text(stringResource(UiR.string.conn_onboarding_guide_repo_label))
            Spacer(Modifier.width(Dimensions.SpaceSmall))
            Text(
                text = tutorial.repoUrl.removePrefix("https://"),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun TutorialStepRow(index: Int, count: Int, step: TutorialStep) {
    val colors = MaterialTheme.colorScheme
    SegmentedListItem(
        shapes = ListItemDefaults.segmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(containerColor = colors.surfaceContainerLow),
        leadingContent = {
            Surface(shape = CircleShape, color = colors.primaryContainer) {
                Box(Modifier.defaultMinSize(Dimensions.SpaceXLarge, Dimensions.SpaceXLarge), contentAlignment = Alignment.Center) {
                    Text((index + 1).toString(), style = MaterialTheme.typography.titleMedium)
                }
            }
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                Text(step.body, style = MaterialTheme.typography.bodyMedium)
                step.terminal?.let { TerminalBlockView(block = it) }
                step.verifyHint?.let { hint ->
                    Text(
                        stringResource(UiR.string.conn_onboarding_guide_verified_preview),
                        style = MaterialTheme.typography.labelLarge, color = LocalAppStateColors.current.success,
                    )
                    Text(hint, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
    ) {
        Text(step.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    }
}

/** [androidx.compose.ui.geometry.Size] → [IntSize]：RevealOrigin 需要整数尺寸。 */
private fun androidx.compose.ui.geometry.Size.toIntSize(): IntSize =
    IntSize(width = width.toInt(), height = height.toInt())
