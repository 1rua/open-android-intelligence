package com.openandroidintelligence.policy

import com.openandroidintelligence.core.model.NotificationCollectionPolicyV1
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.core.model.NotificationRuleMode
import com.openandroidintelligence.core.model.PolicyRevisionRace
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentNotificationPolicyAuthorityTest {
    @Test fun persistsOnlyReadPolicyAndRestoresIt() {
        val persistence = InMemoryNotificationPolicyPersistence()
        val policy = readPolicy()
        PersistentNotificationPolicyAuthority(persistence).localController().apply(policy, 7u, true)

        assertArrayEquals(readPolicyBytes(), persistence.read())
        val restored = PersistentNotificationPolicyAuthority(persistence).snapshot()
        assertEquals(7uL, restored.authorizationRevision)
        assertTrue(restored.granted)
        assertEquals(policy, restored.policy)
    }

    @Test fun fieldAccessIsFixedByTheAuthorityAndCannotBeWrittenAsAPreference() {
        val persistence = InMemoryNotificationPolicyPersistence()
        val authority = PersistentNotificationPolicyAuthority(persistence)
        assertThrows(IllegalArgumentException::class.java) {
            authority.localController().apply(readPolicy().copy(fieldAccess = NotificationFieldAccess.METADATA), 7u, true)
        }
        assertFalse(authority.snapshot().granted)
        assertEquals(NotificationFieldAccess.CONTENT, authority.snapshot().policy.fieldAccess)
    }

    @Test fun changingTheAllowlistRequiresAnAuthorizationRevision() {
        val authority = PersistentNotificationPolicyAuthority(InMemoryNotificationPolicyPersistence())
        val controller = authority.localController()
        controller.apply(readPolicy(), 7u, true)

        assertThrows(PolicyRevisionRace::class.java) {
            controller.apply(readPolicy().copy(packageIds = listOf("chat"), policyRevision = 4u), 7u, true)
        }
        assertEquals(listOf("mail"), authority.snapshot().policy.packageIds)
    }

    @Test fun unreadablePolicyBytesDenyAccess() {
        val samples = listOf(
            readPolicyBytes(ruleMode = NotificationRuleMode.entries.size),
            readPolicyBytes(grantedByte = 2),
            readPolicyBytes(packageBytes = byteArrayOf(0xC3.toByte(), 0x28)),
            readPolicyBytes(trailingBytes = byteArrayOf(1)),
            readPolicyBytes(magic = "OPEN_ANDROID_INTELLIGENCE_NOTIFICATION_AUTHORITY_V2"),
        )
        samples.forEach { bytes ->
            val persistence = InMemoryNotificationPolicyPersistence().apply { write(bytes) }
            val restored = PersistentNotificationPolicyAuthority(persistence).snapshot()
            assertFalse(restored.granted)
            assertTrue(restored.corrupted)
            assertTrue(restored.policy.packageIds.isEmpty())
            assertArrayEquals(bytes, persistence.read())
        }
    }

    private fun readPolicy() = NotificationCollectionPolicyV1(
        NotificationRuleMode.ALLOWLIST, listOf("mail"), NotificationFieldAccess.CONTENT, 3u,
    )

    private fun readPolicyBytes(
        magic: String = "OPEN_ANDROID_INTELLIGENCE_NOTIFICATION_READ_POLICY_V1",
        grantedByte: Int = 1,
        ruleMode: Int = NotificationRuleMode.ALLOWLIST.ordinal,
        packageBytes: ByteArray = "mail".encodeToByteArray(),
        trailingBytes: ByteArray = byteArrayOf(),
    ): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeBlob(magic.encodeToByteArray())
            output.writeLong(7L)
            output.writeByte(grantedByte)
            output.writeByte(ruleMode)
            output.writeLong(3L)
            output.writeInt(1)
            output.writeBlob(packageBytes)
            output.write(trailingBytes)
        }
        bytes.toByteArray()
    }

    private fun DataOutputStream.writeBlob(value: ByteArray) {
        writeInt(value.size)
        write(value)
    }
}
