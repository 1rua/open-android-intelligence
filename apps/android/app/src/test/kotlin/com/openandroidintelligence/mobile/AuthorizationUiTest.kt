package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.openandroidintelligence.control.ScreenPermission
import com.openandroidintelligence.mobile.notifications.ImmediateNotificationAppPickerEntry
import com.openandroidintelligence.mobile.screen.ScreenCapabilitySection
import com.openandroidintelligence.mobile.screen.ScreenCapabilityUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthorizationUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun unavailableControlCannotJoinConsentAndTheDurationIsExposed() {
        var granted = emptySet<ScreenPermission>()
        var duration = 0L
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ScreenCapabilitySection(
                        ScreenCapabilityUiState(providerAvailable = true, connectionReady = true, accessibilityError = "OFF"),
                        onStartSession = { selected, ttl -> granted = selected; duration = ttl; null },
                        onRevoke = {}, onRequestCaptureAuthorization = {}, onOpenAccessibilitySettings = {},
                    )
                }
            }
        }
        compose.onNodeWithText("开始屏幕会话").performScrollTo().performClick()
        compose.onNodeWithTag("screen-consent-control").performScrollTo().assertIsNotEnabled().assertIsOff()
        compose.onNodeWithTag("screen-consent-ttl-0").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("screen-consent-ttl-1").performClick().assertIsSelected()
        compose.onNodeWithTag("screen-consent-confirm").performClick()
        assertEquals(setOf(ScreenPermission.READ), granted)
        assertEquals(600_000L, duration)
    }

    @Test fun notificationPickerReportsPersistenceFailureToScreenReaders() {
        compose.setContent {
            MaterialTheme {
                ImmediateNotificationAppPickerEntry(emptySet(), true, SettingsPresentation.SCREEN, true, true) {}
            }
        }
        compose.onNodeWithTag("notification-select-apps")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }
}
