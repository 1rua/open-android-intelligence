package com.openandroidintelligence.mobile.settings.backup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.SmsScopeMode
import com.openandroidintelligence.mobile.AppearancePreferences
import com.openandroidintelligence.mobile.LocalProfileStore
import com.openandroidintelligence.mobile.push.DevicePushRuntime
import com.openandroidintelligence.mobile.push.EncryptedPushStateStore
import com.openandroidintelligence.mobile.push.PushSystemAccess
import com.openandroidintelligence.mobile.updates.AppUpdateChannel
import com.openandroidintelligence.mobile.updates.AppUpdatePreferences
import com.openandroidintelligence.notification.control.NotificationPolicyPort
import com.openandroidintelligence.notification.control.NotificationPolicySnapshot
import com.openandroidintelligence.notification.control.NotificationPolicyUpdate
import com.openandroidintelligence.notification.control.NotificationPolicyUpdateOutcome
import java.io.IOException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.flowOf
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
    private val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), AndroidAuditStore())
    private val notification = VersionedNotificationPort()

    @Test
    fun importRejectedAfterConcurrentRemovalDoesNotWriteTheOldAllowlist() {
        notification.beforeNextWrite = { notification.removeAll() }

        val result = coordinator().import(backup())

        assertTrue(result.isFailure)
        assertEquals(listOf(NotificationPolicyUpdate(7uL, packageIds = listOf(CHAT))), notification.writes)
        assertEquals(8uL, notification.snapshot().revision)
        assertTrue(notification.snapshot().packageIds.isEmpty())
    }

    @Test
    fun laterImportFailureRestoresTheAllowlistUsingItsOwnCommittedVersion() {
        val push = pushFailingOnWrite()

        val result = coordinator(push).import(backup(includePush = true))

        assertTrue(result.isFailure)
        assertEquals(listOf(
            NotificationPolicyUpdate(7uL, packageIds = listOf(CHAT)),
            NotificationPolicyUpdate(8uL, packageIds = listOf(MAIL)),
        ), notification.writes)
        assertEquals(9uL, notification.snapshot().revision)
        assertEquals(listOf(MAIL), notification.snapshot().packageIds)
        assertTrue(notification.snapshot().granted)
    }

    @Test
    fun laterImportFailureKeepsConcurrentAllowlistAndSystemAccessRevocation() {
        val push = pushFailingOnWrite { notification.removeAll(granted = false) }

        val failure = coordinator(push).import(backup(includePush = true)).exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("通知采集范围"))
        assertEquals(NotificationPolicyUpdate(8uL, packageIds = listOf(MAIL)), notification.writes.last())
        assertEquals(9uL, notification.snapshot().revision)
        assertFalse(notification.snapshot().granted)
        assertTrue(notification.snapshot().packageIds.isEmpty())
    }

    @Test
    fun capabilityRollbackRestoresOnlyImportedKeysAndRemovesNewEntries() {
        val before = grants.updateCapabilityPolicies(mapOf(MAIL to MANUAL, OTHER to AUTOMATIC))
        val writes = SettingsBackupAuthorizationWrites(notification, grants)
        assertTrue(writes.commitCapabilities(before, mapOf(MAIL to AUTOMATIC, CHAT to MANUAL)))

        assertTrue(writes.restoreCapabilities())

        val restored = checkNotNull(grants.state.value)
        assertEquals(mapOf(MAIL to MANUAL, OTHER to AUTOMATIC), restored.capabilityPolicies)
        assertEquals(before.revision + 2, restored.revision)
    }

    @Test
    fun rejectedCapabilityImportDoesNotRollBackAConcurrentChange() {
        val before = grants.updateCapabilityPolicy(MAIL, MANUAL)
        val writes = SettingsBackupAuthorizationWrites(notification, grants)
        val revoked = grants.updateCapabilityPolicy(MAIL, MANUAL.copy(enabled = false))

        assertFalse(writes.commitCapabilities(before, mapOf(MAIL to AUTOMATIC)))
        assertTrue(writes.restoreCapabilities())

        val current = checkNotNull(grants.state.value)
        assertEquals(revoked.revision, current.revision)
        assertFalse(current.capabilityPolicy(MAIL).enabled)
    }

    @Test
    fun capabilityRollbackRejectsEvenAnUnrelatedChangeAfterTheImportCommit() {
        val before = grants.updateCapabilityPolicy(MAIL, MANUAL)
        val writes = SettingsBackupAuthorizationWrites(notification, grants)
        assertTrue(writes.commitCapabilities(before, mapOf(MAIL to AUTOMATIC)))
        val concurrent = grants.updateCapabilityPolicy(CHAT, MANUAL)

        assertFalse(writes.restoreCapabilities())

        val current = checkNotNull(grants.state.value)
        assertEquals(concurrent.revision, current.revision)
        assertEquals(mapOf(MAIL to AUTOMATIC, CHAT to MANUAL), current.capabilityPolicies)
    }

    private fun coordinator(push: DevicePushRuntime? = null) = SettingsBackupCoordinator(
        context = context,
        appearance = AppearancePreferences(context),
        profiles = LocalProfileStore(context),
        grants = grants,
        pluginHost = null,
        replyNotifications = null,
        runtime = null,
        devicePush = push,
        appUpdates = AppUpdatePreferences(context, AppUpdateChannel.PREVIEW),
        notificationPolicy = notification,
    )

    private fun backup(includePush: Boolean = false): String {
        val scope = PushScopeValue(emptyList(), emptyList(), emptyList(), SmsScopeMode.ALL.name, emptyList())
        val sections = SettingsBackupSections(
            notificationCollection = NotificationCollectionSection(listOf(CHAT)),
            devicePush = if (includePush) DevicePushSection(scope, 24, 1_000, 4 * 1_024 * 1_024) else null,
        )
        return SettingsBackupCodec.encode(sections.encode(), "1.0.0", 1, "2026-12-05T00:00:00Z")
    }

    private fun pushFailingOnWrite(beforeFailure: () -> Unit = {}): DevicePushRuntime {
        val persistence = FailingPersistence()
        val store = EncryptedPushStateStore("backup-rollback-test", persistence, SecretKeySpec(ByteArray(32), "AES"))
        val push = DevicePushRuntime(store, PushSystemAccess { true })
        persistence.failWrite = beforeFailure
        return push
    }

    private class FailingPersistence : EncryptedOutboxPersistence {
        var failWrite: (() -> Unit)? = null
        private val delegate = InMemoryOutboxPersistence()

        override fun read() = delegate.read()

        override fun write(ciphertext: ByteArray) {
            failWrite?.let {
                it()
                throw IOException("测试模拟备份后半段写盘失败")
            }
            delegate.write(ciphertext)
        }

        override fun clear() = delegate.clear()
    }

    private class VersionedNotificationPort : NotificationPolicyPort {
        private var current = NotificationPolicySnapshot(true, true, listOf(MAIL), NotificationFieldAccess.CONTENT, 7uL)
        val writes = mutableListOf<NotificationPolicyUpdate>()
        var beforeNextWrite: (() -> Unit)? = null

        override fun snapshot() = current
        override fun observe() = flowOf(current)

        override fun update(request: NotificationPolicyUpdate): NotificationPolicyUpdateOutcome {
            writes += request
            val beforeWrite = beforeNextWrite
            beforeNextWrite = null
            beforeWrite?.invoke()
            if (current.revision != request.expectedRevision) return NotificationPolicyUpdateOutcome.Rejected("REVISION_STALE")
            current = current.copy(packageIds = request.packageIds ?: current.packageIds, revision = current.revision + 1uL)
            return NotificationPolicyUpdateOutcome.Accepted(current)
        }

        fun removeAll(granted: Boolean = current.granted) {
            current = current.copy(granted = granted, packageIds = emptyList(), revision = current.revision + 1uL)
        }
    }

    private companion object {
        const val MAIL = "com.example.mail"
        const val CHAT = "com.example.chat"
        const val OTHER = "com.example.other"
        val MANUAL = CapabilityPolicy(mode = CapabilityAuthorizationMode.MANUAL)
        val AUTOMATIC = CapabilityPolicy(mode = CapabilityAuthorizationMode.AUTOMATIC)
    }
}
