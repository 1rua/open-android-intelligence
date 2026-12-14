package com.openandroidintelligence.mobile.onboarding.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.design.components.PrimaryAction
import com.openandroidintelligence.mobile.R
import com.openandroidintelligence.ui.resources.R as UiR

/** 大字与横屏可以滚动介绍，开始按钮保留在系统导航栏之上。 */
@Composable
fun WelcomeScreen(onStart: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().testTag("onboarding-welcome").statusBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(Modifier.weight(1f).widthIn(max = Dimensions.FormWidth).fillMaxWidth()) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                    .padding(horizontal = Dimensions.SpaceLarge, vertical = Dimensions.SpaceLarge),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceEvenly,
            ) {
                ConnectionIllustration()
                WelcomeIntroduction()
                PermissionNote()
            }
        }
        OnboardingNextAction(stringResource(UiR.string.common_action_start), "onboarding-welcome-start", onStart)
    }
}

@Composable
private fun WelcomeIntroduction() {
    Column(
        modifier = Modifier.padding(vertical = Dimensions.SpaceXLarge),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceMedium),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(UiR.string.conn_onboarding_welcome_hero_title),
            style = MaterialTheme.typography.headlineLarge,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(UiR.string.conn_onboarding_welcome_hero_desc_1) +
                stringResource(UiR.string.conn_onboarding_welcome_hero_desc_2),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** 首屏与登录转场共用同一枚应用标志。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun OnboardingMark(modifier: Modifier = Modifier) {
    Icon(
        painterResource(R.drawable.ic_launcher_foreground),
        contentDescription = null,
        modifier = modifier.background(MaterialTheme.colorScheme.primaryContainer, MaterialShapes.Cookie12Sided.toShape()),
        tint = MaterialTheme.colorScheme.onPrimaryContainer,
    )
}

/** 手机和电脑随可用宽度缩放，小屏留出中央标志的位置。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConnectionIllustration() {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val size = minOf(maxWidth * 0.68f, 248.dp)
        OnboardingMark(Modifier.size(size))
        Box(
            Modifier.align(Alignment.BottomStart).size(size * 0.36f)
                .background(colors.tertiaryContainer, MaterialShapes.Gem.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.PhoneAndroid, null, Modifier.size(size * 0.16f), tint = colors.onTertiaryContainer)
        }
        Box(
            Modifier.align(Alignment.TopEnd).size(size * 0.38f)
                .background(colors.primary, MaterialShapes.Square.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Computer, null, Modifier.size(size * 0.19f), tint = colors.onPrimary)
        }
    }
}

@Composable
private fun PermissionNote() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Icon(Icons.Rounded.Tune, null, Modifier.size(Dimensions.Icon), tint = MaterialTheme.colorScheme.primary)
        Text(
            text = stringResource(UiR.string.conn_onboarding_welcome_pill_permissions),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun StepIntroduction(title: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
        Text(
            title,
            style = MaterialTheme.typography.headlineLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )
        Text(description, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun OnboardingNextAction(
    label: String,
    tag: String,
    onNext: () -> Unit,
    buttonModifier: Modifier = Modifier,
    secondary: @Composable () -> Unit = {},
) {
    Column(
        Modifier.widthIn(max = Dimensions.FormWidth).fillMaxWidth().navigationBarsPadding()
            .padding(horizontal = Dimensions.SpaceLarge, vertical = Dimensions.SpaceMedium),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PrimaryAction(
            onClick = onNext,
            modifier = buttonModifier.fillMaxWidth().heightIn(min = Dimensions.MinimumTouchTarget + Dimensions.SpaceSmall)
                .testTag(tag),
        ) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.width(Dimensions.SpaceSmall))
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null)
        }
        secondary()
    }
}
