package com.openandroidintelligence.mobile.push

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.notifications.InstalledNotificationAppCache
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationPushScopeSettingsTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val mail = "com.example.pushmail"

    @After fun clearApps() = InstalledNotificationAppCache.clear()

    @Test fun sidebarShowsOnlyTheCountAndPickerWritesEachAppChangeImmediately() {
        installMail()
        val config = mutableStateOf(PushConfiguration(notifications = NotificationPushSettings(enabled = true)))
        compose.setContent {
            MaterialTheme {
                NotificationPushSection(config.value, null, false, { config.value = it }, SettingsPresentation.SIDEBAR)
            }
        }
        compose.onNodeWithText("示例邮件").assertDoesNotExist()
        compose.onNodeWithTag("notification-select-apps").performClick()
        compose.onNodeWithTag("notification-app-save").assertDoesNotExist()
        compose.onNodeWithTag("notification-app-search").performTextReplacement("示例邮件")
        val appTag = "notification-app-$mail"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(appTag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("notification-app-list").performScrollToNode(hasTestTag(appTag))
        val row = compose.onNodeWithTag(appTag)
        row.assertIsOff().performClick().assertIsOn()
        assertEquals(setOf(mail), config.value.notifications.scope.packageIds)
        compose.onNodeWithContentDescription(context.getString(UiR.string.capability_apps_close)).performClick()
        compose.onNodeWithText("示例邮件").assertDoesNotExist()
        compose.onNodeWithText(context.getString(UiR.string.capability_notification_select_apps, 1), substring = true).assertExists()
        compose.onNodeWithTag("notification-select-apps").performClick()
        compose.onNodeWithTag("notification-app-search").performTextReplacement("示例邮件")
        row.assertIsOn().performClick().assertIsOff()
        assertEquals(emptySet<String>(), config.value.notifications.scope.packageIds)
    }

    private fun installMail() {
        val manager = context.packageManager
        shadowOf(manager).installPackage(PackageInfo().apply {
            packageName = mail
            applicationInfo = ApplicationInfo().apply {
                packageName = mail
                nonLocalizedLabel = "示例邮件"
                flags = ApplicationInfo.FLAG_INSTALLED
                enabled = true
            }
        })
        shadowOf(manager).setApplicationIcon(mail, manager.defaultActivityIcon)
    }
}
