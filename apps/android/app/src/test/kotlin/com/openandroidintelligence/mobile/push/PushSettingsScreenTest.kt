package com.openandroidintelligence.mobile.push

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.kernel.SmsScopeMode
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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

    @Test fun loadingKeepsBothTitlesWithProgressAndNoTogglesOrEditors() {
        compose.setContent {
            val settings = PushSettingsState(PushConfigurationLoad.Loading, saving = false,
                save = { error("读取完成前不应保存") }, failedControl = null,
            )
            MaterialTheme {
                Column {
                    PushConfigurationSection(PushKind.NOTIFICATION, settings, directory)
                    PushConfigurationSection(PushKind.SMS, settings, directory)
                }
            }
        }
        assertPushTitles()
        val progress = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)
        compose.onAllNodes(progress, useUnmergedTree = true).assertCountEquals(2)
        assertNoPushControls()
        assertEquals(0, directory.subscriptions.get())
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-160dpi")
    fun pushToggleAnnouncesWriteFailureAndOffersOneRetryAction() {
        var calls = 0
        compose.setContent {
            MaterialTheme {
                SmsPushSection(configuration.value, directory, saving = false, saveFailed = true,
                    onConfigurationChange = { calls++; configuration.value = it },
                )
            }
        }
        val toggle = node("push-sms-enabled").assertIsOff()
        toggle.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        assertTrue(toggle.fetchSemanticsNode().touchBoundsInRoot.height >= 48f)
        compose.onNodeWithText(label(UiR.string.settings_audit_failed))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        toggle.performClick().assertIsOn()
        compose.runOnIdle { assertEquals(1, calls) }
    }

    @Test fun anUnreadableJournalAfterWritingReplacesTheSwitchesWithUnavailable() {
        val persistence = UncertainWritePersistence()
        val runtime = DevicePushRuntime(
            EncryptedPushStateStore("push-settings-unreadable", persistence, SecretKeySpec(ByteArray(32) { 3 }, "AES")),
            PushSystemAccess { true },
        )
        runtime.configure(PushConfiguration(sms = SmsPushSettings(enabled = true)))
        compose.setContent { MaterialTheme { PushSectionsTestContent(runtime, directory) } }
        val toggle = node("push-sms-enabled")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("push-sms-enabled").fetchSemanticsNodes().size == 1 }

        persistence.failWrites.set(true)
        toggle.performScrollTo().assertIsOn().performClick()

        assertPushUnavailable()
        compose.onNodeWithText(label(UiR.string.settings_audit_failed)).assertDoesNotExist()
        assertEquals(1, persistence.failedWrites.get())
    }

    @Test fun backgroundMaintenanceClosingTheJournalRemovesBothPushEditors() {
        val persistence = InMemoryOutboxPersistence()
        val clock = TestPushClock()
        val runtime = DevicePushRuntime(
            EncryptedPushStateStore("push-settings-maintenance", persistence, SecretKeySpec(ByteArray(32) { 3 }, "AES")),
            PushSystemAccess { true }, clock,
        )
        runtime.configure(PushConfiguration(
            notifications = NotificationPushSettings(enabled = true),
            sms = SmsPushSettings(enabled = true, scope = SmsPushScope(mode = SmsScopeMode.KEYWORDS)),
        ))
        val account = RemoteActiveAccount("https://remote.example", "owner", 3)
        val hosts = PushTargetHosts(account, listOf(PushTargetHost(account, "host", "Test Host", online = true)))
        val activeDirectory = TestDirectory(hosts)
        compose.setContent { MaterialTheme { PushSectionsTestContent(runtime, activeDirectory) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("push-sms-enabled").fetchSemanticsNodes().size == 1 }
        node("push-notification-enabled").assertIsOn()
        node("push-sms-enabled").assertIsOn()
        node("push-notification-input").assertExists()
        node("push-sms-input").assertExists()
        compose.onAllNodesWithText(label(UiR.string.capability_push_targets)).assertCountEquals(2)

        // 让真实维护路径重新读取密文，页面不发起写入。
        val original = checkNotNull(persistence.read())
        persistence.write(byteArrayOf(1))
        clock.elapsed += 1
        assertThrows(PushStateUnavailable::class.java) { runtime.maintain() }
        assertPushUnavailable()

        persistence.write(original)
        assertThrows(PushStateUnavailable::class.java) { runtime.configure(PushConfiguration()) }
        assertPushUnavailable()
    }

    @Test fun aVerifiedWriteFailureKeepsTheSavedSettingsUntilRetrySucceeds() {
        val persistence = UncertainWritePersistence(corruptOnFailure = false)
        val runtime = DevicePushRuntime(
            EncryptedPushStateStore("push-settings-retry", persistence, SecretKeySpec(ByteArray(32) { 3 }, "AES")),
            PushSystemAccess { true },
        )
        runtime.configure(PushConfiguration(sms = SmsPushSettings(enabled = true)))
        compose.setContent { MaterialTheme { PushSectionsTestContent(runtime, directory) } }
        val toggle = node("push-sms-enabled")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("push-sms-enabled").fetchSemanticsNodes().size == 1 }

        persistence.failWrites.set(true)
        toggle.performScrollTo().performClick()
        val failure = label(UiR.string.settings_audit_failed)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(failure).fetchSemanticsNodes().size == 1 }
        toggle.assertIsOn()
        node("push-sms-mode-keywords").assertExists()
        assertThrows(PushStateUnavailable::class.java) { runtime.maintain() }
        compose.onAllNodesWithText(label(UiR.string.capability_app_unavailable)).assertCountEquals(0)

        persistence.failWrites.set(false)
        val enabled = hasTestTag("push-sms-enabled") and isEnabled()
        compose.waitUntil(5_000) { compose.onAllNodes(enabled).fetchSemanticsNodes().size == 1 }
        toggle.performClick()
        compose.waitUntil(5_000) { !runtime.snapshot().configuration.sms.enabled }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(failure).fetchSemanticsNodes().isEmpty() }
        toggle.assertIsOff()
        node("push-sms-mode-keywords").assertDoesNotExist()
    }

    private fun assertPushUnavailable() {
        val unavailable = label(UiR.string.capability_app_unavailable)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(unavailable).fetchSemanticsNodes().size == 2 }
        assertPushTitles()
        assertNoPushControls()
    }

    private fun assertPushTitles() {
        compose.onNodeWithText(label(UiR.string.capability_notification_push)).assertExists()
        compose.onNodeWithText(label(UiR.string.capability_sms_push)).assertExists()
    }

    private fun assertNoPushControls() {
        node("push-notification-enabled").assertDoesNotExist()
        node("push-sms-enabled").assertDoesNotExist()
        node("push-notification-input").assertDoesNotExist()
        node("notification-select-apps").assertDoesNotExist()
        node("push-sms-mode-keywords").assertDoesNotExist()
        node("push-sms-input").assertDoesNotExist()
        compose.onNodeWithText(label(UiR.string.capability_push_targets)).assertDoesNotExist()
    }

    private fun label(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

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
        node("push-sms-input").performTextReplacement("未添加")
        assertEquals(setOf("Code"), configuration.value.sms.scope.keywords)
        chooseSmsMode("phone_numbers", SmsScopeMode.PHONE_NUMBERS)
        node("push-sms-input").assertTextContains("")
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

    @Test fun draftStaysReadOnlyWhileSavingAndCannotMoveToAnotherEditor() {
        val prefix = mutableStateOf("push-sms")
        val enabled = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                PushFilterEditor(
                    UiR.string.capability_push_keywords_hint, emptySet(), enabled.value, prefix.value,
                    onChange = { error("未点击可用的添加按钮时不能写入") },
                )
            }
        }
        node("push-sms-input").performTextReplacement("快递")
        compose.runOnIdle { enabled.value = false }
        node("push-sms-input").assertIsNotEnabled().assertTextContains("快递")
        node("push-sms-add").assertIsNotEnabled().performClick()
        compose.runOnIdle { enabled.value = true }
        node("push-sms-input").assertTextContains("快递")
        compose.runOnIdle { prefix.value = "push-notification" }
        node("push-notification-input").assertTextContains("")
        node("push-notification-add").assertIsNotEnabled()
    }

    @Test fun restoredDraftBelongsOnlyToTheEditorThatSavedIt() {
        val restoration = StateRestorationTester(compose)
        var prefix = "push-sms"
        restoration.setContent {
            MaterialTheme {
                PushFilterEditor(
                    UiR.string.capability_push_keywords_hint, emptySet(), true, prefix,
                    onChange = { error("恢复草稿时不能写入") },
                )
            }
        }
        node("push-sms-input").performTextReplacement("快递")
        // 模拟重建后同一位置承载了另一类筛选器。
        prefix = "push-notification"
        restoration.emulateSavedInstanceStateRestore()
        node("push-notification-input").assertTextContains("")
        node("push-notification-add").assertIsNotEnabled()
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

    @Test
    @Config(qualifiers = "w320dp-h640dp-160dpi")
    fun adjacentPushTargetsKeepIndependent48dpTouchBounds() {
        val account = RemoteActiveAccount("https://remote.example", "owner", 3)
        val hosts = PushTargetHosts(
            account,
            listOf(
                PushTargetHost(account, "host-1", "Host One", online = true),
                PushTargetHost(account, "host-2", "Host Two", online = true),
            ),
        )
        val activeDirectory = TestDirectory(hosts)
        compose.setContent {
            MaterialTheme {
                PushTargetTree(activeDirectory, selected = emptySet(), enabled = true, onChange = {})
            }
        }
        val nodes = compose.onAllNodesWithTag("push-target-host").fetchSemanticsNodes()
        assertEquals(2, nodes.size)
        val first = nodes[0].touchBoundsInRoot
        val second = nodes[1].touchBoundsInRoot
        assertTrue("首行触摸高度应至少 48dp: $first", first.height >= 48f - 0.5f)
        assertTrue("次行触摸高度应至少 48dp: $second", second.height >= 48f - 0.5f)
        assertTrue("相邻推送目标触摸热区不应重叠: first=$first second=$second", second.top >= first.bottom - 0.5f)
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

    private class UncertainWritePersistence(
        private val corruptOnFailure: Boolean = true,
        private val backing: InMemoryOutboxPersistence = InMemoryOutboxPersistence(),
    ) : EncryptedOutboxPersistence by backing {
        val failWrites = AtomicBoolean(false)
        val failedWrites = AtomicInteger()

        override fun write(ciphertext: ByteArray) {
            if (!failWrites.get()) {
                backing.write(ciphertext)
                return
            }
            // 按用例决定原密文能否在写入失败后通过验证。
            if (corruptOnFailure) backing.write(byteArrayOf(1))
            failedWrites.incrementAndGet()
            throw IOException("模拟账本写入失败")
        }
    }

    private class TestDirectory(private val snapshot: PushTargetHosts = PushTargetHosts(null)) : PushTargetDirectory {
        val subscriptions = AtomicInteger()
        override fun currentHosts() = snapshot
        override val hosts = flow {
            subscriptions.incrementAndGet()
            emit(currentHosts())
        }
        override suspend fun agents(host: PushTargetHost): List<PushTargetAgent> = error("未展开主机")
        override suspend fun workspaces(agent: PushTargetAgent): List<PushTargetWorkspace> = error("未展开 Agent")
        override suspend fun sessions(workspace: PushTargetWorkspace): List<RemotePushTarget> = error("未展开工作区")
    }
}
