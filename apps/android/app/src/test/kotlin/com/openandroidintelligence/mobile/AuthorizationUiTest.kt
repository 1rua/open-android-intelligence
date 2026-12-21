package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.openandroidintelligence.mobile.notifications.ImmediateNotificationAppPickerEntry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthorizationUiTest {
    @get:Rule val compose = createComposeRule()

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
