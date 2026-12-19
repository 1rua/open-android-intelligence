package com.openandroidintelligence.mobile.settings.logs

import com.openandroidintelligence.mobile.diagnostics.AuditEventSummary
import com.openandroidintelligence.mobile.diagnostics.AuditOutcome
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySnapshot
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySource
import com.openandroidintelligence.mobile.diagnostics.AuditSummaryStatus
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsLogExportStoreTest {
    @get:Rule val files = TemporaryFolder()

    private val noBackup get() = File(files.root, "no-backup")
    private val now = Instant.parse("2026-12-04T10:00:00Z")
    private val appInfo = SettingsLogAppInfo.from(null, "OEM", "Device", "14", 34)

    @Test
    fun largeAuditKeepsAllRecordsAndCanBeSavedOnlyOnce() {
        val store = store()
        val id = SettingsLogExportId.create()
        val entry = AuditEventSummary(now, AuditSummarySource.PLATFORM, "kernel.notifications.read", AuditOutcome.DENIED)
        val records = List(90_000) { entry }
        assertTrue(stage(store, id, records))
        val exported = requireNotNull(save(store, id))
        assertTrue(exported.size > 4 * 1024 * 1024)
        assertEquals(records.size, exported.decodeToString().lineSequence().count { it.contains("DENIED") })
        assertTrue(stagedFiles().isEmpty())
        assertNull(save(store, id))
    }

    @Test
    fun expirySweepRemovesAnOrphanAndAnInterruptedWrite() {
        val id = SettingsLogExportId.create()
        assertTrue(stage(store(), id))
        val snapshot = stagedFiles().single()
        File(snapshot.parentFile, "staging.tmp").writeText("partial fixture")
        val later = store(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(16)))
        assertTrue(later.pruneAndCheck(null))
        assertTrue(stagedFiles().isEmpty())
        assertNull(save(later, id))
    }

    @Test
    fun twoStoreInstancesCanConsumeOneSnapshotOnlyOnce() {
        val first = store()
        val id = SettingsLogExportId.create()
        assertTrue(stage(first, id))
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val results = listOf(first, store()).map { instance ->
                workers.submit<ByteArray?> {
                    check(start.await(5, TimeUnit.SECONDS))
                    save(instance, id)
                }
            }
            start.countDown()
            val taken = results.mapNotNull { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, taken.size)
            assertTrue(taken.single().decodeToString().startsWith("log_type=audit\n"))
            assertTrue(stagedFiles().isEmpty())
        } finally {
            workers.shutdownNow()
        }
    }

    private fun save(store: SettingsLogExportStore, id: SettingsLogExportId): ByteArray? {
        val output = ByteArrayOutputStream()
        return if (store.save(id) { output }) output.toByteArray() else null
    }

    private fun stage(
        store: SettingsLogExportStore,
        id: SettingsLogExportId,
        records: List<AuditEventSummary> = emptyList(),
    ): Boolean {
        val snapshot = AuditSummarySnapshot(records, AuditSummaryStatus.INTACT, records.size, null)
        val document = SettingsLogDocument.freeze(SettingsLogPayload.Audit(snapshot), now)
        return store.stage(id, document) { appInfo }
    }

    private fun store(clock: Clock = Clock.systemUTC()) = SettingsLogExportStore({ noBackup }, clock)

    private fun stagedFiles(): List<File> = noBackup.walkTopDown().filter(File::isFile).toList()
}
