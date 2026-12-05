package com.openandroidintelligence.mobile.notifications

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.notification.control.NotificationPolicyPort
import com.openandroidintelligence.notification.control.NotificationPolicySnapshot
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome
import com.openandroidintelligence.mobile.settings.capabilities.NotificationReadConfiguration
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplicationPackageManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationReadConfigurationTest {
    @get:Rule val compose = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val initialPolicy = NotificationControlRegistry.policyPort()
    private val binding = NotificationControlRegistry.bindingPort()
    private lateinit var policy: RecordingNotificationPolicy

    @After fun restorePorts() {
        NotificationControlRegistry.install(initialPolicy, binding)
        InstalledNotificationAppCache.clear()
        failAppQuery.set(false)
    }

    @Test fun detailShowsCountAndCheckboxImmediatelyUpdatesOnlyTheAllowlist() {
        installApp(MAIL, "示例邮件")
        render()
        assertSummary(0)
        compose.onNodeWithText("示例邮件").assertDoesNotExist()

        openPicker()
        val mail = findApp(MAIL)
        mail.assertIsOff().performClick()
        awaitSelection(MAIL)
        mail.assertIsOn()
        assertEquals(listOf(NotificationPolicyUpdate(5uL, packageIds = listOf(MAIL))), policy.updates)
        closePicker()

        assertSummary(1)
        compose.onNodeWithText("示例邮件").assertDoesNotExist()
        openPicker()
        findApp(MAIL).assertIsOn().performClick()
        awaitSelection()
        assertEquals(NotificationPolicyUpdate(6uL, packageIds = emptyList()), policy.updates.last())
        closePicker()
        assertSummary(0)
    }

    @Test fun uncheckingOneAppKeepsConcurrentAllowlistAndSystemAccessChanges() {
        installApp(MAIL, "示例邮件")
        render(MAIL, CHAT)
        openPicker()
        policy.beforeNextWrite = { current ->
            current.copy(granted = false, packageIds = listOf(OTHER_MAIL, MAIL), revision = current.revision + 1uL)
        }

        findApp(MAIL).assertIsOn().performClick()

        awaitSelection(OTHER_MAIL)
        findApp(MAIL).assertIsOff()
        assertEquals(false, policy.snapshot().granted)
        assertEquals(NotificationPolicyUpdate(6uL, packageIds = listOf(OTHER_MAIL)), policy.updates.single())
        closePicker()
        assertSummary(1)
    }

    @Test
    @Config(qualifiers = "en")
    fun writeFailureShowsFeedbackAndKeepsThePersistedSelectionUntilRetry() {
        installApp(MAIL, "示例邮件")
        render(CHAT)
        openPicker()
        val status = context.getString(UiR.string.settings_audit_failed)
        assertEquals("Failed", status)
        policy.failNextWrite = true

        findApp(MAIL).assertIsOff().performClick()

        compose.waitUntil(5_000) { compose.onAllNodes(hasText(status)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(status).assertIsDisplayed()
        findApp(MAIL).assertIsOff()
        assertEquals(listOf(CHAT), policy.snapshot().packageIds)

        findApp(MAIL).performClick()
        awaitSelection(CHAT, MAIL)
        // 持久化和 Compose 收到白名单更新各自完成，等待行真实显示勾选。
        findApp(MAIL)
        val checked = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On)
        val selected = compose.onAllNodes(hasTestTag(appTag(MAIL)) and checked)
        compose.waitUntil(5_000) { selected.fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(status).assertDoesNotExist()
    }

    @Test fun bulkActionsAffectOnlyMatchingAppsAndKeepSameNamePackagesDistinct() {
        installApp(MAIL, "示例邮件")
        installApp(OTHER_MAIL, "示例邮件")
        installApp(CHAT, "示例聊天")
        render(MAIL, CHAT)
        openPicker()
        search("示例邮件")
        findApp(MAIL).assertIsOn()
        findApp(OTHER_MAIL).assertIsOff()
        compose.onNodeWithTag(appTag(CHAT)).assertDoesNotExist()

        clickPickerAction("notification-app-invert-selection")
        awaitSelection(CHAT, OTHER_MAIL)
        clickPickerAction("notification-app-select-all")
        awaitSelection(CHAT, MAIL, OTHER_MAIL)
        clickPickerAction("notification-app-select-all")
        awaitSelection(CHAT)
    }

    @Test fun packageSearchAndEmptyResultsUseTheSameAppDirectory() {
        installApp(MAIL, "示例邮件")
        installApp(OTHER_MAIL, "示例邮件")
        render()
        openPicker()
        search(OTHER_MAIL.uppercase())
        findApp(OTHER_MAIL).assertIsOff()
        compose.onNodeWithTag(appTag(MAIL)).assertDoesNotExist()

        search("com.example.picker.no_match")
        val emptyLabel = context.getString(UiR.string.capability_apps_empty)
        scrollPickerTo(hasText(emptyLabel))
        compose.onNodeWithText(emptyLabel).assertIsDisplayed()
        compose.onNodeWithTag("notification-app-select-all").assertDoesNotExist()
        compose.onNodeWithTag("notification-app-invert-selection").assertDoesNotExist()
        assertTrue(policy.updates.isEmpty())
    }

    @Test fun anUnavailableAppStaysSelectedUntilExplicitlyRemoved() {
        render(MAIL)
        openPicker()
        search(MAIL)
        findApp(MAIL).assertIsOn()
        compose.onNodeWithText(context.getString(UiR.string.capability_app_unavailable)).assertIsDisplayed()
        closePicker()
        assertSummary(1)
        assertTrue(policy.updates.isEmpty())

        openPicker()
        search(MAIL)
        findApp(MAIL).assertIsOn().performClick()
        awaitSelection()
        closePicker()
        assertSummary(0)
    }

    @Test fun searchAndCommittedSelectionSurviveStateRestoration() {
        installApp(MAIL, "示例邮件")
        installApp(CHAT, "示例聊天")
        setPolicy(CHAT)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Content(SettingsPresentation.SCREEN) }
        openPicker()
        search("示例邮件")
        findApp(MAIL).performClick()
        awaitSelection(MAIL, CHAT)

        restoration.emulateSavedInstanceStateRestore()
        findApp(MAIL).assertIsOn()
        compose.onNodeWithTag(appTag(CHAT)).assertDoesNotExist()
        closePicker()
        assertSummary(2)
        assertEquals(1, policy.updates.size)
    }

    @Test
    @Config(qualifiers = "en-w320dp-h320dp", shadows = [RetryAppsShadow::class])
    fun sidebarRetryKeepsSearchAndSelectionInAShortWindow() {
        installApp(MAIL, "示例邮件")
        installApp(CHAT, "示例聊天")
        failAppQuery.set(true)
        render(CHAT, presentation = SettingsPresentation.SIDEBAR)
        openPicker()
        compose.onNodeWithTag("notification-picker-sidebar").assertIsDisplayed()
        val retry = context.getString(UiR.string.capability_apps_retry)
        assertEquals("Retry", retry)
        scrollPickerTo(hasText(retry))
        search("示例邮件")
        assertTrue(policy.updates.isEmpty())

        failAppQuery.set(false)
        scrollPickerTo(hasText(retry))
        compose.onNodeWithText(retry).performClick()
        findApp(MAIL).assertIsOff().performClick()
        awaitSelection(MAIL, CHAT)
        compose.onNodeWithTag(appTag(CHAT)).assertDoesNotExist()
        closePicker()
        assertSummary(2)
    }

    private fun render(vararg packages: String, presentation: SettingsPresentation = SettingsPresentation.SCREEN) {
        setPolicy(*packages)
        compose.setContent { Content(presentation) }
    }

    @Composable
    private fun Content(presentation: SettingsPresentation) {
        MaterialTheme { Column { NotificationReadConfiguration(presentation) } }
    }

    private fun setPolicy(vararg packages: String) {
        policy = RecordingNotificationPolicy(packages.sorted())
        NotificationControlRegistry.install(policy, binding)
    }

    private fun installApp(packageId: String, label: String) {
        val manager = context.packageManager
        shadowOf(manager).installPackage(PackageInfo().apply {
            packageName = packageId
            applicationInfo = ApplicationInfo().apply {
                packageName = packageId
                nonLocalizedLabel = label
                flags = ApplicationInfo.FLAG_INSTALLED
                enabled = true
            }
        })
        shadowOf(manager).setApplicationIcon(packageId, manager.defaultActivityIcon)
    }

    private fun assertSummary(count: Int) {
        compose.onNodeWithText(context.getString(UiR.string.capability_notification_select_apps, count), substring = true)
            .assertIsDisplayed()
    }

    private fun openPicker() {
        compose.onNodeWithTag("notification-select-apps").performClick()
        compose.onNodeWithTag("notification-app-picker").assertIsDisplayed()
        compose.onNodeWithText(context.getString(UiR.string.common_action_save)).assertDoesNotExist()
    }

    private fun closePicker() {
        compose.onNodeWithContentDescription(context.getString(UiR.string.capability_apps_close)).performClick()
        compose.onNodeWithTag("notification-app-picker").assertDoesNotExist()
    }

    private fun search(query: String) {
        val tag = "notification-app-search"
        scrollPickerTo(hasTestTag(tag))
        compose.onNodeWithTag(tag).performTextReplacement(query)
    }

    private fun clickPickerAction(tag: String) {
        scrollPickerTo(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
    }

    private fun findApp(packageId: String) = compose.onNodeWithTag(appTag(packageId)).also {
        scrollPickerTo(hasTestTag(appTag(packageId)))
    }

    private fun appTag(packageId: String) = "notification-app-$packageId"

    /** 等待应用目录和策略写入这两个独立的后台任务。 */
    private fun scrollPickerTo(matcher: SemanticsMatcher) {
        compose.waitUntil(5_000) {
            runCatching {
                compose.onNodeWithTag("notification-app-list").performScrollToNode(matcher)
                compose.onNode(matcher).assertIsDisplayed()
            }.isSuccess
        }
    }

    private fun awaitSelection(vararg packages: String) {
        compose.waitUntil(5_000) { policy.snapshot().packageIds == packages.sorted() }
        val close = hasContentDescription(context.getString(UiR.string.capability_apps_close))
        compose.waitUntil(5_000) { compose.onAllNodes(close and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }

    private class RecordingNotificationPolicy(packages: List<String>) : NotificationPolicyPort {
        private val state = MutableStateFlow(NotificationPolicySnapshot(
            installed = true, granted = true, packageIds = packages,
            fieldAccess = NotificationFieldAccess.CONTENT, revision = 5uL,
        ))
        val updates = CopyOnWriteArrayList<NotificationPolicyUpdate>()
        @Volatile var beforeNextWrite: ((NotificationPolicySnapshot) -> NotificationPolicySnapshot)? = null
        @Volatile var failNextWrite = false

        override fun snapshot() = state.value
        override fun observe() = state

        override fun update(request: NotificationPolicyUpdate): NotificationPolicyUpdateOutcome {
            beforeNextWrite?.let { change ->
                beforeNextWrite = null
                state.value = change(state.value)
            }
            if (failNextWrite) {
                failNextWrite = false
                throw IOException("测试模拟白名单写盘失败")
            }
            val current = state.value
            if (current.revision != request.expectedRevision) return NotificationPolicyUpdateOutcome.Rejected("REVISION_STALE")
            updates += request
            val next = current.copy(packageIds = request.packageIds ?: current.packageIds, revision = current.revision + 1uL)
            state.value = next
            return NotificationPolicyUpdateOutcome.Accepted(next)
        }
    }

    @Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    class RetryAppsShadow : ShadowApplicationPackageManager() {
        @Implementation
        override fun getInstalledApplications(flags: Int): List<ApplicationInfo> {
            if (failAppQuery.get()) throw SecurityException("测试暂时拒绝枚举应用")
            return super.getInstalledApplications(flags)
        }
    }

    private companion object {
        const val CHAT = "com.example.picker.chat"
        const val MAIL = "com.example.picker.primarymail"
        const val OTHER_MAIL = "com.example.picker.othermail"
        val failAppQuery = AtomicBoolean(false)
    }
}
