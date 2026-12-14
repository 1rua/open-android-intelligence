package com.openandroidintelligence.mobile.onboarding.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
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
        modifier = modifier.fillMaxSize().testTag("onboarding-deployment"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        OnboardingStepHeader(stringResource(UiR.string.conn_onboarding_remote_setup_category), 4, 5, onBack)
        Column(
            modifier = Modifier.weight(1f).widthIn(max = Dimensions.FormWidth).fillMaxWidth()
                .navigationBarsPadding().verticalScroll(rememberScrollState()).padding(Dimensions.ScreenHorizontal),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceMedium),
        ) {
            StepIntroduction(
                stringResource(UiR.string.conn_onboarding_deploy_choice_title),
                stringResource(UiR.string.conn_onboarding_deploy_choice_desc),
            )
            ChoiceCard(
                title = stringResource(UiR.string.conn_onboarding_deploy_choice_already_deployed),
                description = stringResource(UiR.string.conn_onboarding_deploy_choice_already_deployed_desc),
                trailing = stringResource(UiR.string.conn_onboarding_deploy_choice_btn_login),
                icon = Icons.Rounded.Devices,
                tag = "onboarding-deploy-done",
                primary = true,
                onClick = onAlreadyDeployed,
            )
            ChoiceCard(
                title = stringResource(UiR.string.conn_onboarding_deploy_choice_not_deployed),
                description = stringResource(UiR.string.conn_onboarding_deploy_choice_not_deployed_desc),
                trailing = stringResource(UiR.string.conn_onboarding_deploy_choice_btn_tutorial),
                icon = Icons.AutoMirrored.Rounded.MenuBook,
                tag = "onboarding-deploy-pending",
                primary = false,
                onClick = { onNotDeployed() },
            )
            Text(
                stringResource(UiR.string.conn_onboarding_deploy_choice_notice_content),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 整张卡片为一个动作，登录转场从它的实际位置展开。 */
@Composable
private fun ChoiceCard(
    title: String,
    description: String,
    trailing: String,
    icon: ImageVector,
    tag: String,
    primary: Boolean,
    onClick: (RevealOrigin) -> Unit,
) {
    var origin by remember { mutableStateOf<RevealOrigin?>(null) }
    val colors = MaterialTheme.colorScheme
    Card(
        onClick = { onClick(origin ?: RevealOrigin(Offset.Zero, coordsSize())) },
        colors = CardDefaults.cardColors(
            containerColor = if (primary) colors.primaryContainer else colors.surfaceContainer,
            contentColor = if (primary) colors.onPrimaryContainer else colors.onSurface,
        ),
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth().onGloballyPositioned { coords ->
            val bounds = coords.boundsInRoot()
            origin = RevealOrigin(bounds.center, bounds.size.toIntSize())
        }.semantics { role = Role.Button }.testTag(tag),
    ) {
        Column(Modifier.padding(Dimensions.ScreenHorizontal), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
                Icon(icon, null)
                Text(title, style = MaterialTheme.typography.titleLarge)
            }
            Text(description, style = MaterialTheme.typography.bodyMedium)
            Row(
                modifier = Modifier.padding(top = Dimensions.SpaceSmall),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(trailing, style = MaterialTheme.typography.labelLarge)
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(Dimensions.SmallIcon))
            }
        }
    }
}

/** 卡片几何缺失时的兜底尺寸（不影响正确性，只避免转场起点落在 0 尺寸）。 */
private fun coordsSize() = IntSize(width = 320, height = 120)

/** [androidx.compose.ui.geometry.Size] → [IntSize]：RevealOrigin 需要整数尺寸。 */
private fun androidx.compose.ui.geometry.Size.toIntSize(): IntSize =
    IntSize(width = width.toInt(), height = height.toInt())
