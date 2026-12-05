package com.openandroidintelligence.mobile.push

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.openandroidintelligence.kernel.SmsScopeMode
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PushSettingsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val configuration = mutableStateOf(PushConfiguration())
    private val directory = TestDirectory()

    @Test fun disabledPushUnmountsBothConfigurationSubtreesAndKeepsSavedChoices() {
        val endpoint = testPushEndpoint("first-host")
        configuration.value = PushConfiguration(
            notifications = NotificationPushSettings(scope = NotificationPushScope(setOf("com.example.mail"), setOf("提醒")), endpoints = setOf(endpoint)),
            sms = SmsPushSettings(scope = SmsPushScope(mode = SmsScopeMode.KEYWORDS, keywords = setOf("验证码")), endpoints = setOf(endpoint)),
        )
        showControls()
        node("notification-select-apps").assertDoesNotExist()
        node("push-notification-input").assertDoesNotExist()
        node("push-sms-mode-keywords").assertDoesNotExist()
        assertEquals(0, directory.subscriptions.get())
        node("push-notification-enabled").assertIsOff().performClick()
        node("push-notification-chip-提醒").assertExists()
        compose.waitUntil(5_000) { directory.subscriptions.get() == 1 }
        node("push-notification-enabled").assertIsOn().performClick()
        node("push-notification-chip-提醒").assertDoesNotExist()
        node("notification-select-apps").assertDoesNotExist()
        node("push-sms-enabled").performClick()
        node("push-sms-chip-验证码").assertExists()
        node("push-sms-enabled").performClick()
        node("push-sms-mode-keywords").assertDoesNotExist()
        assertEquals(setOf(endpoint), configuration.value.notifications.endpoints)
        assertEquals(setOf(endpoint), configuration.value.sms.endpoints)
        assertEquals(setOf("验证码"), configuration.value.sms.scope.keywords)
    }

    @Test fun smsModeAndChipsUpdateImmediatelyAndInactiveModesKeepTheirConditions() {
        configuration.value = PushConfiguration(sms = SmsPushSettings(enabled = true))
        showControls()
        node("push-sms-mode-all").assertIsSelected()
        node("push-sms-input").assertDoesNotExist()
        chooseSmsMode("keywords", SmsScopeMode.KEYWORDS)
        node("push-sms-add").assertIsNotEnabled()
        enter("push-sms", "  Code  ")
        enter("push-sms", "code")
        assertEquals(setOf("Code"), configuration.value.sms.scope.keywords)
        chooseSmsMode("phone_numbers", SmsScopeMode.PHONE_NUMBERS)
        node("push-sms-chip-Code").assertDoesNotExist()
        enter("push-sms", " +15550001234 ")
        assertEquals(setOf("+15550001234"), configuration.value.sms.scope.senderAddresses)
        chooseSmsMode("all", SmsScopeMode.ALL)
        node("push-sms-input").assertDoesNotExist()
        chooseSmsMode("keywords", SmsScopeMode.KEYWORDS)
        node("push-sms-chip-Code").performScrollTo().performClick()
        assertEquals(emptySet<String>(), configuration.value.sms.scope.keywords)
        assertEquals(setOf("+15550001234"), configuration.value.sms.scope.senderAddresses)
    }

    @Test fun notificationUsesTheSameSingleEntryEditorAndKeepsSmsDisabled() {
        showControls()
        node("push-notification-enabled").performClick()
        node("push-notification-input").performTextReplacement("   ")
        node("push-notification-add").assertIsNotEnabled()
        enter("push-notification", "  邮件  ")
        enter("push-notification", "邮件")
        assertEquals(setOf("邮件"), configuration.value.notifications.scope.keywords)
        assertFalse(configuration.value.sms.enabled)
        node("push-notification-chip-邮件").performScrollTo().performClick()
        assertEquals(emptySet<String>(), configuration.value.notifications.scope.keywords)
    }

    private fun showControls() = compose.setContent {
        val config = configuration.value
        val change: (PushConfiguration) -> Unit = { configuration.value = it }
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                NotificationPushSection(config, directory, false, change)
                SmsPushSection(config, directory, false, change)
            }
        }
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun chooseSmsMode(tag: String, expected: SmsScopeMode) {
        node("push-sms-mode-$tag").performScrollTo().performClick().assertIsSelected()
        assertEquals(expected, configuration.value.sms.scope.mode)
    }

    private fun enter(prefix: String, value: String) {
        node("$prefix-input").performScrollTo().performTextReplacement(value)
        node("$prefix-add").performScrollTo().performClick()
    }

    private class TestDirectory : PushTargetDirectory {
        val subscriptions = AtomicInteger()
        override fun currentHosts() = PushTargetHosts(null)
        override val hosts = flow {
            subscriptions.incrementAndGet()
            emit(currentHosts())
        }
        override suspend fun agents(host: PushTargetHost): List<PushTargetAgent> = error("未展开主机")
        override suspend fun workspaces(agent: PushTargetAgent): List<PushTargetWorkspace> = error("未展开 Agent")
        override suspend fun sessions(workspace: PushTargetWorkspace): List<RemotePushTarget> = error("未展开工作区")
    }
}
