package com.openandroidintelligence.mobile.onboarding.screens

import androidx.compose.material3.OutlinedCard
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.mobile.onboarding.components.OnboardingStepHeader
import com.openandroidintelligence.mobile.onboarding.motion.RevealOrigin
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * Remote 连接准备页。
 *
 * 只有两条路，且**不要求已部署的用户再读一遍教程**：
 * - A「准备登录」→ 直接触发按钮展开转场，随后进入登录；
 * - B「先看连接指引」→ 进入 Remote 登录与发现指引。
 *
 * 每张卡片由一个官方可点击容器负责反馈和无障碍操作。
 *
 * @param onAlreadyDeployed 回传被点按钮的**几何信息**，供转场以它为起点展开。
 *   几何在这里采集而不是在转场里猜：只有按钮自己知道它在窗口里的真实位置。
 */
@Composable
fun RemoteConnectionChoiceScreen(
    onAlreadyDeployed: (RevealOrigin) -> Unit,
    onNotDeployed: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("onboarding-deployment"),
    ) {
        OnboardingStepHeader(
            categoryTitle = stringResource(UiR.string.conn_onboarding_remote_setup_category),
            stepIndex = 4,
            totalSteps = 5,
            onBack = onBack,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .widthIn(max = Dimensions.FormWidth)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = Dimensions.ScreenHorizontal)
                .padding(top = Dimensions.SpaceSmall),
        ) {
            Text(
                text = stringResource(UiR.string.conn_onboarding_connection_heading),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
            Text(
                text = stringResource(UiR.string.conn_onboarding_deploy_choice_title),
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(Dimensions.SpaceCompact))
            Text(
                text = stringResource(UiR.string.conn_onboarding_deploy_choice_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
            ChoiceCard(
                index = "A",
                title = stringResource(UiR.string.conn_onboarding_deploy_choice_already_deployed),
                description = stringResource(UiR.string.conn_onboarding_deploy_choice_already_deployed_desc),
                trailing = stringResource(UiR.string.conn_onboarding_deploy_choice_btn_login),
                accent = true,
                onReveal = onAlreadyDeployed,
                testTag = "onboarding-deploy-done",
            )
            Spacer(modifier = Modifier.height(Dimensions.SpaceCompact))
            ChoiceCard(
                index = "B",
                title = stringResource(UiR.string.conn_onboarding_deploy_choice_not_deployed),
                description = stringResource(UiR.string.conn_onboarding_deploy_choice_not_deployed_desc),
                trailing = stringResource(UiR.string.conn_onboarding_deploy_choice_btn_tutorial),
                accent = false,
                onClick = onNotDeployed,
                testTag = "onboarding-deploy-pending",
            )

            // ===== 边界说明：引导完成 ≠ 已连接 =====
            Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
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
                        .heightIn(min = 44.dp)
                        .background(MaterialTheme.colorScheme.tertiary),
                )
                Spacer(modifier = Modifier.width(Dimensions.SpaceCompact))
                Column {
                    Text(
                        text = stringResource(UiR.string.conn_onboarding_deploy_choice_notice_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                    Spacer(modifier = Modifier.height(Dimensions.SpaceTiny))
                    Text(
                        text = stringResource(UiR.string.conn_onboarding_deploy_choice_notice_content),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.height(Dimensions.SpaceLarge))
        }

        Spacer(modifier = Modifier.navigationBarsPadding())
    }
}

/**
 * 一张选择卡片。
 *
 * @param onReveal 需要「以按钮为起点展开」时使用：卡片自己不触发动作，
 *   而是把采集到的几何交给调用方，由流程层启动转场。
 */
@Composable
private fun ChoiceCard(
    index: String,
    title: String,
    description: String,
    trailing: String,
    accent: Boolean,
    testTag: String,
    onReveal: ((RevealOrigin) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    var origin by remember { mutableStateOf<RevealOrigin?>(null) }
    OutlinedCard(
        onClick = {
            if (onReveal != null) {
                onReveal(origin ?: RevealOrigin(center = Offset.Zero, size = coordsSize()))
            } else {
                onClick?.invoke()
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                val bounds = coords.boundsInRoot()
                origin = RevealOrigin(center = bounds.center, size = bounds.size.toIntSize())
            }
            .semantics { role = Role.Button }
            .testTag(testTag),
    ) {
        Column(Modifier.padding(Dimensions.SpaceMedium)) {
            Box(modifier = Modifier.fillMaxWidth()) {
                // 右上角大号索引字母：纯排版元素，不进无障碍树。
                Text(
                    text = index,
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier
                        .clearAndSetSemantics {}
                        .align(Alignment.TopEnd)
                        .offset(y = (-4).dp),
                )
                Column(modifier = Modifier.padding(end = Dimensions.SpaceXLarge)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(Dimensions.SpaceSmall))
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.height(Dimensions.SpaceMedium))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = trailing,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (accent) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.width(Dimensions.SpaceSmall))
                Text(
                    text = "→",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (accent) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 卡片几何缺失时的兜底尺寸（不影响正确性，只避免转场起点落在 0 尺寸）。 */
private fun coordsSize() = IntSize(width = 320, height = 120)

/** [androidx.compose.ui.geometry.Size] → [IntSize]：RevealOrigin 需要整数尺寸。 */
private fun androidx.compose.ui.geometry.Size.toIntSize(): IntSize =
    IntSize(width = width.toInt(), height = height.toInt())
