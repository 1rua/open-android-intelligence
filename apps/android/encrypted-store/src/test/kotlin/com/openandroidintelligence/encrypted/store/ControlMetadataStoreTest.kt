package com.openandroidintelligence.encrypted.store

import com.openandroidintelligence.control.remote.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class ControlMetadataStoreTest {
    @Test fun 读取共享不可变已提交快照且写入异常不发布() {
        val persistence = InMemoryOutboxPersistence()
        val store = ControlMetadataStore(AesGcmEncryptedBlobStore(persistence, SecretKeySpec(ByteArray(32) { 3 }, "AES")))
        val before = store.read { it }
        assertSame(before, store.read { it })
        val row = ControlRequestMetadata("owner", "request-test-00001", "task", "session.create", "摘要",
            ControlRequestState.COMPLETED, ControlExecutionStatus.SUCCEEDED)
        assertThrows(IllegalStateException::class.java) {
            store.transaction { rows -> rows[row.key] = row; error("事务中断") }
        }
        assertSame(before, store.read { it })
        assertNull(persistence.bytes)
        val mutable = store.transaction { rows -> rows[row.key] = row; rows }
        val committed = store.read { it }
        mutable.clear()
        assertEquals(listOf(row), committed.values.toList())
        assertSame(committed, store.read { it })
        assertThrows(UnsupportedOperationException::class.java) { (committed as MutableMap).clear() }
    }

    @Test fun restartKeepsConfirmedFactsAndConservativelyEndsUnfinishedRequests() {
        val persistence = InMemoryOutboxPersistence()
        fun store() = ControlMetadataStore(AesGcmEncryptedBlobStore(persistence, SecretKeySpec(ByteArray(32) { 3 }, "AES")))
        val first = store()
        val pending = ControlRequestMetadata("owner", "request-pending-0001", "task", "ui.tap", "sha256:" + "a".repeat(64),
            ControlRequestState.AWAITING_CONFIRMATION, ControlExecutionStatus.NOT_STARTED)
        first.transaction { rows ->
            rows[pending.key] = pending
            rows["owner:fenced"] = pending.copy(requestId = "fenced", state = ControlRequestState.RUNNING, executionFence = true)
            rows["owner:screen-confirmed"] = pending.copy(requestId = "screen-confirmed", state = ControlRequestState.RUNNING,
                executionFence = true, screenEffectConfirmed = true)
            rows["owner:completed"] = pending.copy(requestId = "completed", state = ControlRequestState.COMPLETED, execution = ControlExecutionStatus.SUCCEEDED, executionFence = true)
        }
        val recovered = store().transaction { it.toMap() }
        assertEquals(ControlRequestState.CANCELLED, recovered.getValue(pending.key).state)
        assertEquals(ControlRequestState.OUTCOME_UNKNOWN, recovered.getValue("owner:fenced").state)
        assertEquals(ControlExecutionStatus.UNKNOWN, recovered.getValue("owner:fenced").execution)
        val confirmed = recovered.getValue("owner:screen-confirmed")
        assertEquals(ControlRequestState.COMPLETED, confirmed.state)
        assertEquals(ControlExecutionStatus.SUCCEEDED, confirmed.execution)
        assertTrue(confirmed.screenEffectConfirmed)
        assertNull(confirmed.errorCode)
        assertEquals(confirmed, store().transaction { it.getValue(confirmed.key) })
        assertEquals(ControlRequestState.COMPLETED, recovered.getValue("owner:completed").state)
        assertFalse(persistence.bytes!!.decodeToString().contains("ui.tap"))
    }

    @Test fun 旧账本没有动作确认字段时保留保守结算() {
        val persistence = InMemoryOutboxPersistence()
        val encrypted = AesGcmEncryptedBlobStore(persistence, SecretKeySpec(ByteArray(32) { 3 }, "AES"))
        val original = ByteArrayOutputStream()
        DataOutputStream(original).use { out ->
            out.writeUTF("OAI_CONTROL_METADATA_V1")
            out.writeInt(1)
            listOf("owner", "old-request", "task", "ui.tap", "digest", "RUNNING", "NOT_STARTED").forEach(out::writeUTF)
            out.writeBoolean(true)
            out.writeUTF("")
            out.writeUTF("")
        }
        encrypted.writePlaintext(original.toByteArray())

        val restored = ControlMetadataStore(encrypted).transaction { it.getValue("owner:old-request") }
        assertTrue(restored.executionFence)
        assertFalse(restored.screenEffectConfirmed)
        assertEquals(ControlRequestState.OUTCOME_UNKNOWN, restored.state)
        assertEquals("PROCESS_RESTARTED", restored.errorCode)
        assertEquals(restored, ControlMetadataStore(encrypted).transaction { it.getValue(restored.key) })
    }
}
