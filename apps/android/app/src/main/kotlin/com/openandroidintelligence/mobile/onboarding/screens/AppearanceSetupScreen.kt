package com.openandroidintelligence.mobile.onboarding.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.ThemePalette
import com.openandroidintelligence.mobile.AppearanceSettings
import com.openandroidintelligence.mobile.ThemePreference
import com.openandroidintelligence.mobile.onboarding.components.OnboardingStepHeader
import com.openandroidintelligence.mobile.settings.appearance.AppearanceEditorContent
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
fun AppearanceSetupScreen(
    settings: AppearanceSettings,
    onSetTheme: (ThemePreference) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onSetPalette: (ThemePalette) -> Unit,
    onNext: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().testTag("onboarding-appearance"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        OnboardingStepHeader(stringResource(UiR.string.onboarding_appearance_step), 2, 5, onBack)
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())
                .widthIn(max = Dimensions.FormWidth).fillMaxWidth().align(Alignment.CenterHorizontally)
                .padding(Dimensions.ScreenHorizontal),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            StepIntroduction(
                stringResource(UiR.string.common_onboarding_appearance_title),
                stringResource(UiR.string.common_onboarding_appearance_desc),
            )
            Spacer(Modifier.height(Dimensions.SpaceSmall))
            AppearanceEditorContent(
                settings = settings,
                onSetTheme = onSetTheme,
                onSetDynamicColor = onSetDynamicColor,
                onSetPalette = onSetPalette,
                showAdvanced = false,
                allowPaletteWhileDynamic = true,
            )
            Spacer(Modifier.height(Dimensions.SpaceLarge))
        }
        OnboardingNextAction(stringResource(UiR.string.common_action_next), "onboarding-appearance-next", onNext)
    }
}
