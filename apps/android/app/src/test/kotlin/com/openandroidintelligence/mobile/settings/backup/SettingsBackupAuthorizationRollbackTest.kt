package com.openandroidintelligence.mobile.settings.backup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.phone.CapabilityAuthorizationMode
import com.openandroidintelligence.mobile.phone.CapabilityPolicy
import com.openandroidintelligence.mobile.phone.PhoneSettings
import com.openandroidintelligence.mobile.AppearancePreferences
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.LocalProfileStore
import com.openandroidintelligence.mobile.updates.AppUpdateChannel
import com.openandroidintelligence.mobile.updates.AppUpdatePreferences
import com.openandroidintelligence.mobile.phone.NotificationSelection
import com.openandroidintelligence.mobile.phone.NotificationPolicySnapshot
import com.openandroidintelligence.mobile.phone.NotificationPolicyUpdate
import com.openandroidintelligence.mobile.phone.NotificationPolicyUpdateOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsBackupAuthorizationRollbackTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val grants = PhoneSettings(context)
    private val notification = VersionedNotificationPort()

    @Test
    fun 导入含短信模式的完整备份时保留外观且只在支持的版本恢复模式() {
        val before = grants.state.value
        val sections = SettingsBackupSections(
            appearance = AppearanceSection(ThemeValue.SYSTEM, false, false, "EMBER", false, streamingHapticFeedback = true),
            capabilities = CapabilitiesSection(mapOf(MAIL to CapabilityPolicyValue(CapabilityAuthorizationMode.AUTOMATIC))),
        )
        val text = SettingsBackupCodec.encode(sections.encode(), "1.0.0", 1, "2026-12-05T00:00:00Z")

        val outcome = coordinator(grants.notificationScope).import(text).getOrThrow()

        assertTrue(AppearancePreferences(context).settings.value.streamingHapticFeedback)
        assertFalse(grants.state.value.capabilityPolicy(MAIL).enabled)
        if (BuildConfig.ALLOW_PHONE_CONTROL) {
            assertEquals(CapabilityAuthorizationMode.AUTOMATIC, grants.state.value.capabilityPolicy(MAIL).mode)
            assertTrue(outcome.skipped.isEmpty())
        } else {
            assertEquals(before, grants.state.value)
            assertTrue(outcome.skipped.single().contains("设备能力策略未导入"))
        }
    }

    @Test
    fun 导入通知读取范围时不支持的版本跳过并保留本机名单() {
        val local = "com.example.mail"
        val incoming = "com.example.chat"
        val prefs = context.getSharedPreferences("phone_notification_scope", 0)
        assertTrue(prefs.edit().putLong("revision", 7L).putStringSet("packages", setOf(local)).commit())
        val selection = PhoneSettings(context).notificationScope
        val sections = SettingsBackupSections(notificationCollection = NotificationCollectionSection(listOf(incoming)))
        val text = SettingsBackupCodec.encode(sections.encode(), "1.0.0", 1, "2026-12-05T00:00:00Z")

        val outcome = coordinator(selection).import(text).getOrThrow()

        val restored = PhoneSettings(context).notificationScope.snapshot()
        if (BuildConfig.ALLOW_PHONE_CONTROL) {
            assertEquals(listOf(incoming), restored.packageIds)
            assertEquals(8L, restored.revision)
            assertTrue(outcome.skipped.isEmpty())
        } else {
            assertEquals(listOf(local), restored.packageIds)
            assertEquals(7L, restored.revision)
            assertTrue(outcome.appliedSummaries.isEmpty())
            assertTrue(outcome.skipped.single().contains("通知采集范围未导入"))
        }
    }

    @Test
    fun importRejectedAfterConcurrentRemovalDoesNotWriteTheOldAllowlist() {
        notification.beforeNextWrite = { notification.removeAll() }

        val result = coordinator().import(backup())

        assertTrue(result.isFailure)
        assertEquals(listOf(NotificationPolicyUpdate(7L, packageIds = listOf(CHAT))), notification.writes)
        assertEquals(8L, notification.snapshot().revision)
        assertTrue(notification.snapshot().packageIds.isEmpty())
    }

    @Test
    fun capabilityRollbackRestoresOnlyImportedKeysAndRemovesNewEntries() {
        if (restricted()) return
        val before = update(MAIL to MANUAL, OTHER to CapabilityPolicy(false, CapabilityAuthorizationMode.READ_ONLY))
        val writes = SettingsBackupAuthorizationWrites(notification, grants)
        assertTrue(writes.commitCapabilities(before, mapOf(MAIL to AUTOMATIC, CHAT to MANUAL)))

        assertTrue(writes.restoreCapabilities())

        val restored = checkNotNull(grants.state.value)
        assertEquals(mapOf(MAIL to MANUAL, OTHER to CapabilityPolicy(false, CapabilityAuthorizationMode.READ_ONLY)), restored.capabilityPolicies)
        assertEquals(before.revision + 2, restored.revision)
    }

    @Test
    fun rejectedCapabilityImportDoesNotRollBackAConcurrentChange() {
        if (restricted()) return
        val before = update(MAIL to MANUAL)
        val writes = SettingsBackupAuthorizationWrites(notification, grants)
        val revoked = update(MAIL to MANUAL.copy(enabled = false))

        assertFalse(writes.commitCapabilities(before, mapOf(MAIL to AUTOMATIC)))
        assertTrue(writes.restoreCapabilities())

        val current = checkNotNull(grants.state.value)
        assertEquals(revoked.revision, current.revision)
        assertFalse(current.capabilityPolicy(MAIL).enabled)
    }

    @Test
    fun capabilityRollbackRejectsEvenAnUnrelatedChangeAfterTheImportCommit() {
        if (restricted()) return
        val before = update(MAIL to MANUAL)
        val writes = SettingsBackupAuthorizationWrites(notification, grants)
        assertTrue(writes.commitCapabilities(before, mapOf(MAIL to AUTOMATIC)))
        val concurrent = update(CHAT to MANUAL)

        assertFalse(writes.restoreCapabilities())

        val current = checkNotNull(grants.state.value)
        assertEquals(concurrent.revision, current.revision)
        assertEquals(mapOf(MAIL to AUTOMATIC, CHAT to MANUAL), current.capabilityPolicies)
    }

    private fun restricted(): Boolean {
        if (com.openandroidintelligence.mobile.BuildConfig.ALLOW_PHONE_CONTROL) return false
        val before = grants.state.value
        val writes = SettingsBackupAuthorizationWrites(notification, grants)
        assertFalse(writes.commitCapabilities(before, mapOf(MAIL to AUTOMATIC)))
        assertEquals(before, grants.state.value)
        return true
    }

    private fun update(vararg entries: Pair<String, CapabilityPolicy>) =
        checkNotNull(grants.compareAndSetCapabilityPolicies(grants.state.value.revision, entries.toMap()))

    private fun coordinator(policy: NotificationSelection = notification) = SettingsBackupCoordinator(
        context = context,
        appearance = AppearancePreferences(context),
        profiles = LocalProfileStore(context),
        grants = grants,
        replyNotifications = null,
        runtime = null,
        appUpdates = AppUpdatePreferences(context, AppUpdateChannel.PREVIEW),
        notificationPolicy = policy,
    )

    private fun backup(): String {
        val sections = SettingsBackupSections(
            notificationCollection = NotificationCollectionSection(listOf(CHAT)),
        )
        return SettingsBackupCodec.encode(sections.encode(), "1.0.0", 1, "2026-12-05T00:00:00Z")
    }

    private class VersionedNotificationPort : NotificationSelection {
        private var current = NotificationPolicySnapshot(7L, listOf(MAIL))
        val writes = mutableListOf<NotificationPolicyUpdate>()
        var beforeNextWrite: (() -> Unit)? = null

        override fun snapshot() = current

        override fun update(request: NotificationPolicyUpdate): NotificationPolicyUpdateOutcome {
            writes += request
            val beforeWrite = beforeNextWrite
            beforeNextWrite = null
            beforeWrite?.invoke()
            if (current.revision != request.expectedRevision) return NotificationPolicyUpdateOutcome.Rejected("REVISION_STALE")
            current = current.copy(packageIds = request.packageIds ?: current.packageIds, revision = current.revision + 1L)
            return NotificationPolicyUpdateOutcome.Accepted(current)
        }

        fun removeAll() {
            current = current.copy(packageIds = emptyList(), revision = current.revision + 1L)
        }
    }

    private companion object {
        const val MAIL = "built-in-device:sms"
        const val CHAT = "built-in-device:screen"
        const val OTHER = "built-in-device:call"
        val MANUAL = CapabilityPolicy(enabled = true, mode = CapabilityAuthorizationMode.MANUAL)
        val AUTOMATIC = CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC)
    }
}
