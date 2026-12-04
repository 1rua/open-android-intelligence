package com.openandroidintelligence.kernel

import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuditSummarySnapshotTest {
    @get:Rule val directory = TemporaryFolder()

    private val now = Instant.parse("2026-12-04T00:00:00Z")

    @Test
    fun recordsAndIntegrityReflectTheSameDamagedFileWithoutChangingIt() {
        val file = directory.root.resolve("audit-events.log")
        val sink = PersistentAuditSink(file, clock = { now })
        val store = AndroidAuditStore(sink, clock = { now })
        store.recordPlatformAction("capability.policy.changed")
        store.recordPlatformAction("capability.policy.recovered")
        store.recordPlatformAction("emergency.stop")
        val lines = file.readLines()
        file.writeText("${lines[0]}\n\nmalformed\n${lines[2]}\n")
        val evidence = file.readBytes()

        val summary = store.readSummary()

        assertEquals(AuditSummaryStatus.BROKEN, summary.status)
        assertEquals(1, summary.verifiedRecords)
        assertEquals(2, summary.firstBrokenRecord)
        assertEquals(listOf("capability.policy.changed", "emergency.stop"), summary.records.map { it.action })
        assertArrayEquals(evidence, file.readBytes())
        assertEquals(3, sink.events().size)
    }

    @Test
    fun realPolicyChangeCanBeReadFromTheVerifiedFileAfterRestart() {
        val file = directory.root.resolve("audit-events.log")
        val store = AndroidAuditStore(PersistentAuditSink(file, clock = { now }), clock = { now })
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), store)

        grants.updatePrimitive("kernel.sms.read", true)
        val evidence = file.readBytes()
        val reopened = AndroidAuditStore(PersistentAuditSink(file, clock = { now }))

        assertEquals(
            AuditSummarySnapshot(
                records = listOf(AuditEventSummary(now, AuditSummarySource.PLATFORM, "capability.policy.changed", AuditOutcome.ALLOWED)),
                status = AuditSummaryStatus.INTACT,
                verifiedRecords = 1,
                firstBrokenRecord = null,
            ),
            reopened.readSummary(),
        )
        assertArrayEquals(evidence, file.readBytes())
    }

    @Test
    fun missingAndBlankFilesAreEmptyIntactSnapshots() {
        val file = directory.root.resolve("audit-events.log")
        val store = AndroidAuditStore(PersistentAuditSink(file, clock = { now }))
        val empty = AuditSummarySnapshot(emptyList(), AuditSummaryStatus.INTACT, 0, null)

        assertEquals(empty, store.readSummary())
        assertFalse(file.exists())

        file.writeText(" \n\n")
        assertEquals(empty, store.readSummary())
        assertEquals(" \n\n", file.readText())
    }

    @Test
    fun unreadableFileDoesNotReturnPreviouslyCachedRecordsOrAnIntactStatus() {
        val file = directory.root.resolve("audit-events.log")
        val sink = PersistentAuditSink(file, clock = { now })
        val store = AndroidAuditStore(sink, clock = { now })
        store.recordPlatformAction("emergency.stop")
        Files.move(file.toPath(), directory.root.resolve("audit-events-previous.log").toPath())
        assertTrue(file.mkdir())

        assertEquals(AuditSummarySnapshot(emptyList(), AuditSummaryStatus.UNREADABLE, 0, null), store.readSummary())
        assertEquals(1, sink.events().size)
        assertTrue(file.isDirectory)
    }

    @Test
    fun legacyPrefixIsVisibleButOnlyChainedRowsAreVerified() {
        val file = directory.root.resolve("audit-events.log")
        val clock = AtomicReference(now)
        val fields = listOf(
            "platform", "historic-account", "historic-pairing", "emergency.stop",
            "ALLOWED", "historic-request", "2026-12-03T00:00:00.000Z",
        )
        val encoder = Base64.getUrlEncoder().withoutPadding()
        file.writeText("v1|" + fields.joinToString("|") { encoder.encodeToString(it.encodeToByteArray()) } + "\n")
        val store = AndroidAuditStore(PersistentAuditSink(file, clock::get), clock::get)
        store.recordPlatformAction("capability.policy.changed")
        val evidence = file.readBytes()

        val summary = store.readSummary()
        assertEquals(AuditSummaryStatus.LEGACY_UNCHAINED, summary.status)
        assertEquals(1, summary.verifiedRecords)
        assertEquals(null, summary.firstBrokenRecord)
        assertEquals(listOf("emergency.stop", "capability.policy.changed"), summary.records.map { it.action })

        clock.set(now.plus(31, ChronoUnit.DAYS))
        assertEquals(AuditSummarySnapshot(emptyList(), AuditSummaryStatus.LEGACY_UNCHAINED, 1, null), store.readSummary())
        assertArrayEquals(evidence, file.readBytes())
    }

    @Test
    fun readHidesExpiredRecordsWithoutCompactingTheChain() {
        val file = directory.root.resolve("audit-events.log")
        val clock = AtomicReference(now)
        val store = AndroidAuditStore(PersistentAuditSink(file, clock::get), clock::get)
        store.recordPlatformAction("emergency.stop")
        val evidence = file.readBytes()
        clock.set(now.plus(31, ChronoUnit.DAYS))

        assertEquals(AuditSummarySnapshot(emptyList(), AuditSummaryStatus.INTACT, 1, null), store.readSummary())
        assertArrayEquals(evidence, file.readBytes())

        val reopened = AndroidAuditStore(PersistentAuditSink(file, clock::get))
        assertEquals(AuditSummarySnapshot(emptyList(), AuditSummaryStatus.INTACT, 0, null), reopened.readSummary())
        file.appendText("malformed\n")
        assertEquals(AuditSummarySnapshot(emptyList(), AuditSummaryStatus.BROKEN, 0, 2), reopened.readSummary())
    }

    @Test
    fun readHidesInvalidTimestampsWithoutChangingTheChain() {
        val file = directory.root.resolve("audit-events.log")
        val sink = PersistentAuditSink(file, clock = { now })
        val store = AndroidAuditStore(sink, clock = { now })
        val first = store.recordPlatformAction("capability.policy.changed")
        // 模拟链中已有的历史记录：哈希有效，时间无法解析。
        sink.write(first.copy(action = "emergency.stop", timestampUtc = "invalid-date"))
        store.recordPlatformAction("capability.policy.recovered")
        val evidence = file.readBytes()

        val summary = store.readSummary()

        assertEquals(
            listOf("capability.policy.changed", "capability.policy.recovered"),
            summary.records.map { it.action },
        )
        assertEquals(AuditSummaryStatus.INTACT, summary.status)
        assertEquals(3, summary.verifiedRecords)
        assertEquals(null, summary.firstBrokenRecord)
        assertArrayEquals(evidence, file.readBytes())
    }

    @Test
    fun persistedSummaryAndRendererExposeOnlyAllowlistedMetadata() {
        val file = directory.root.resolve("audit-events.log")
        val sink = PersistentAuditSink(file, clock = { now })
        val store = AndroidAuditStore(sink, clock = { now })
        store.record(
            "org.openandroidintelligence.sms", "account-test", "pairing-test",
            "kernel.sms.read", AuditOutcome.ALLOWED, "request-test",
        )
        val historic = AuditEvent(
            pluginId = "org.openandroidintelligence.sms-extra",
            accountId = "Authorization: Bearer fixture-token",
            pairingId = "Cookie: fixture=session",
            action = "kernel.sms.read.fixture-secret",
            outcome = AuditOutcome.DENIED,
            correlationId = "对话原文\n短信原文\n通知原文",
            timestampUtc = now.toString(),
        )
        // 模拟已存在的历史原始记录，验证安全边界覆盖直接读取持久化数据。
        sink.write(historic)

        assertEquals(
            AuditSummarySnapshot(
                records = listOf(
                    AuditEventSummary(now, AuditSummarySource.BUILT_IN, "kernel.sms.read", AuditOutcome.ALLOWED),
                    AuditEventSummary(now, AuditSummarySource.PLUGIN, "unknown", AuditOutcome.DENIED),
                ),
                status = AuditSummaryStatus.INTACT,
                verifiedRecords = 2,
                firstBrokenRecord = null,
            ),
            store.readSummary(),
        )
        assertEquals(
            "ts=unknown source=PLUGIN action=unknown outcome=DENIED",
            store.render(historic.copy(timestampUtc = "invalid date\nfixture-private-key")),
        )
    }

    @Test
    fun inMemoryRecordsHaveSafeSummariesAndNoVerifiedChain() {
        val sink = InMemoryAuditSink()
        val store = AndroidAuditStore(sink, clock = { now })
        store.record(
            "unknown-id\nfixture-header", "account-test", "pairing-test",
            "fixture.valid-looking-secret", AuditOutcome.FAILED, "request-test",
        )

        assertEquals(
            AuditSummarySnapshot(
                records = listOf(AuditEventSummary(now, AuditSummarySource.UNKNOWN, "unknown", AuditOutcome.FAILED)),
                status = AuditSummaryStatus.UNAVAILABLE,
                verifiedRecords = 0,
                firstBrokenRecord = null,
            ),
            store.readSummary(),
        )
    }

    @Test
    fun parallelAppendsAndReadsAlwaysObserveOneCompletePrefix() {
        val file = directory.root.resolve("audit-events.log")
        val sink = PersistentAuditSink(file, clock = { now })
        val nextSecond = AtomicInteger()
        val store = AndroidAuditStore(sink, clock = { now.plusSeconds(nextSecond.getAndIncrement().toLong()) })
        val workers = Executors.newFixedThreadPool(2)
        val phase = CyclicBarrier(2)
        val rounds = 32
        try {
            val writer = workers.submit {
                repeat(rounds) {
                    phase.await(5, SECONDS)
                    store.recordPlatformAction("emergency.stop")
                    phase.await(5, SECONDS)
                }
            }
            val reader = workers.submit {
                repeat(rounds) { round ->
                    phase.await(5, SECONDS)
                    val summary = store.readSummary()
                    assertEquals(AuditSummaryStatus.INTACT, summary.status)
                    assertEquals(summary.records.size, summary.verifiedRecords)
                    assertTrue(summary.verifiedRecords in round..(round + 1))
                    assertEquals(
                        (0 until summary.verifiedRecords).map { now.plusSeconds(it.toLong()) },
                        summary.records.map { it.timestamp },
                    )
                    phase.await(5, SECONDS)
                }
            }
            reader.get(20, SECONDS)
            writer.get(20, SECONDS)
            assertEquals(rounds, store.readSummary().verifiedRecords)
        } finally {
            workers.shutdownNow()
        }
    }

    private fun AndroidAuditStore.recordPlatformAction(action: String) = record(
        pluginId = "platform",
        accountId = "account-test",
        pairingId = "pairing-test",
        action = action,
        outcome = AuditOutcome.ALLOWED,
        correlationId = "request-test",
    )
}
