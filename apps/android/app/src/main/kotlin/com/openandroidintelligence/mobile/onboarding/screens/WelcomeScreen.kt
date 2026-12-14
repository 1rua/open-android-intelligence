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
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.rounded.Lock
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.SignalStitch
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
                    .padding(horizontal = Dimensions.SpaceLarge, vertical = Dimensions.SpaceMedium),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                WelcomeBrand()
                Column {
                    Spacer(Modifier.height(Dimensions.SpaceXLarge))
                    ConnectionIllustration()
                    Spacer(Modifier.height(Dimensions.SpaceXLarge))
                }
                StepIntroduction(
                    stringResource(UiR.string.conn_onboarding_welcome_hero_title),
                    stringResource(UiR.string.conn_onboarding_welcome_hero_desc_1) +
                        stringResource(UiR.string.conn_onboarding_welcome_hero_desc_2),
                )
                PrivacyNotes()
            }
        }
        OnboardingNextAction(stringResource(UiR.string.common_action_start), "onboarding-welcome-start", onStart)
    }
}

@Composable
private fun WelcomeBrand() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        SignalStitch(modifier = Modifier.height(Dimensions.SpaceXLarge))
        Text(stringResource(UiR.string.common_app_name), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun PrivacyNotes() {
    Column(Modifier.padding(vertical = Dimensions.SpaceLarge)) {
        PrivacyNote(Icons.Rounded.Lock, stringResource(UiR.string.conn_onboarding_welcome_pill_keystore))
        Spacer(Modifier.height(Dimensions.SpaceMedium))
        PrivacyNote(Icons.Rounded.Tune, stringResource(UiR.string.conn_onboarding_welcome_pill_permissions))
    }
}

/** 手机与电脑分列品牌标志两侧，插图随主题取色，朗读使用下方的文字说明。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConnectionIllustration() {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().height(184.dp), contentAlignment = Alignment.Center) {
        Icon(
            painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.size(184.dp).background(colors.primaryContainer, MaterialShapes.Cookie12Sided.toShape()),
            tint = colors.onPrimaryContainer,
        )
        Box(
            Modifier.align(Alignment.BottomStart).size(76.dp).background(colors.tertiaryContainer, MaterialShapes.Gem.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.PhoneAndroid, null, Modifier.size(Dimensions.SpaceXLarge), tint = colors.onTertiaryContainer)
        }
        Box(
            Modifier.align(Alignment.TopEnd).size(80.dp).background(colors.primary, MaterialShapes.Square.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Computer, null, Modifier.size(40.dp), tint = colors.onPrimary)
        }
    }
}

@Composable
private fun PrivacyNote(icon: ImageVector, text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        Icon(icon, null, Modifier.size(Dimensions.Icon), tint = MaterialTheme.colorScheme.primary)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
