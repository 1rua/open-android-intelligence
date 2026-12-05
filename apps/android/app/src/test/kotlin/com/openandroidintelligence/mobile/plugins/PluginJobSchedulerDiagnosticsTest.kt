package com.openandroidintelligence.mobile.plugins

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.TestDocumentKeys
import com.openandroidintelligence.mobile.diagnostics.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val PRIVATE_RECORD = "private-scheduled-record"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PluginJobSchedulerDiagnosticsTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun completedReadRecordsOneDispatchAndOneResultAcrossRepeatedDelivery() = withSchedulerDiagnosticsHost { host ->
        val job = job(host)
        assertFalse(job.run())
        assertEquals("succeeded", job.state())
        assertTrue(Json.canonical(job.field("result")!!).contains(PRIVATE_RECORD))
        assertFalse(job.run())
        assertEquals(1, host.reads())
        assertEquals(listOf(
            dispatch(),
            result(RuntimeLogLevel.INFO, RuntimeLogCode.SUCCESS),
        ), job.logs())
        job.assertSafeBytes()
    }

    @Test fun authorizationWaitIsSilentAndRevocationRecordsOnlyDenial() = withSchedulerDiagnosticsHost { host ->
        val job = job(host)
        val waiting = RemoteBackgroundAuthority { RemoteBackgroundAdmission.Waiting(PRIVATE_CODE) }
        assertTrue(job.run(waiting))
        assertEquals("authorization_unavailable", job.state())
        assertTrue(job.logs().isEmpty())
        val revoked = RemoteBackgroundAuthority { RemoteBackgroundAdmission.Denied(PRIVATE_CODE) }
        assertFalse(job.run(revoked))
        assertEquals("authorization_expired", job.state())
        assertFalse(job.run(revoked))
        assertEquals(0, host.reads())
        assertEquals(listOf(result(RuntimeLogLevel.WARN, RuntimeLogCode.DENIED)), job.logs())
        job.assertSafeBytes()
    }

    @Test fun expiryMissingTargetAndRecoveryKeepDistinctResultsWithoutDispatch() = withSchedulerDiagnosticsHost { host ->
        val job = job(host, expiresAt = 1_000L)
        assertFalse(job.run())
        assertEquals("expired", job.state())
        job.persist(targetVersion = "9.0.0")
        assertFalse(job.run())
        assertEquals("target_unavailable", job.state())
        job.persist(state = "executing")
        assertFalse(job.run())
        assertEquals("outcome_unknown", job.state())
        assertFalse(job.run())
        assertEquals(0, host.reads())
        assertEquals(listOf(
            result(RuntimeLogLevel.WARN, RuntimeLogCode.TIMEOUT),
            result(RuntimeLogLevel.WARN, RuntimeLogCode.FAILED),
            result(RuntimeLogLevel.WARN, RuntimeLogCode.UNKNOWN),
        ), job.logs())
        job.assertSafeBytes()
    }

    @Test fun maintenanceCancelsAndDeletesExpiredPendingJobsAndRecordsEachTimeoutOnce() = withSchedulerDiagnosticsHost { host ->
        val job = job(host, expiresAt = 1_000L)
        val timeout = result(RuntimeLogLevel.WARN, RuntimeLogCode.TIMEOUT)
        listOf("scheduled", "authorization_unavailable").forEachIndexed { index, state ->
            job.persist(expiresAt = 1_000L, state = state)
            job.scheduleOsJob()
            assertEquals(state, job.state())
            assertTrue(job.hasPendingOsJob())

            job.maintain(nowMillis = 1_000L)
            assertNull(job.persistedBytes())
            assertFalse(job.hasPendingOsJob())
            assertFalse(job.run())
            job.maintain(nowMillis = 1_000L)
            assertEquals(List(index + 1) { timeout }, job.logs())
        }
        assertEquals(0, host.reads())
        job.assertSafeBytes()
    }

    @Test fun maintenanceDoesNotRelogExpiryAlreadySettledByExecution() = withSchedulerDiagnosticsHost { host ->
        val job = job(host, expiresAt = 1_000L)
        job.scheduleOsJob()
        assertFalse(job.run())
        assertEquals("expired", job.state())
        assertNull(job.field("query"))
        val retentionEnd = requireNotNull(job.retentionEnd())
        val timeout = result(RuntimeLogLevel.WARN, RuntimeLogCode.TIMEOUT)
        assertEquals(listOf(timeout), job.logs())

        job.maintain(nowMillis = retentionEnd - 1)
        assertEquals("expired", job.state())
        assertTrue(job.hasPendingOsJob())

        job.maintain(nowMillis = retentionEnd)
        assertNull(job.persistedBytes())
        assertFalse(job.hasPendingOsJob())
        assertEquals(listOf(timeout), job.logs())
        assertEquals(0, host.reads())
    }

    @Test fun interruptionAfterCheckpointButBeforeStartRestoresRetryWithoutPhantomDispatch() = withSchedulerDiagnosticsHost { host ->
        val job = job(host)
        val original = job.bytes()
        val authority = RemoteBackgroundAuthority {
            if (job.state() != "executing") RemoteBackgroundAdmission.Ready
            else {
                // 内核还未启动时模拟系统抢占，验证任务可安全重排。
                Thread.currentThread().interrupt()
                RemoteBackgroundAdmission.Denied(PRIVATE_CODE)
            }
        }
        try {
            assertTrue(job.run(authority))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertArrayEquals(original, job.bytes())
        assertEquals(0, host.reads())
        assertTrue(job.logs().isEmpty())
    }

    @Test fun recordsDispatchBeforeRuntimeFailureAndPreservesUnknownWithoutReplay() {
        lateinit var job: StoredTestJob
        val beforeRead = {
            assertEquals("executing", job.state())
            assertEquals(listOf(dispatch()), job.logs())
            throw IllegalStateException(PRIVATE_FAILURE)
        }
        withSchedulerDiagnosticsHost(beforeRead = beforeRead) { host ->
            job = job(host)
            assertFalse(job.run())
            assertEquals("outcome_unknown", job.state())
            assertFalse(job.run())
            assertEquals(1, host.reads())
            assertEquals(listOf(dispatch(), result(RuntimeLogLevel.WARN, RuntimeLogCode.UNKNOWN)), job.logs())
            job.assertSafeBytes()
        }
    }

    @Test fun cancellationAfterReadPropagatesAndPersistsUnknownWithoutReplay() = withSchedulerDiagnosticsHost { host ->
        val cancelled = CancellationException(PRIVATE_FAILURE)
        val cancelledOnce = AtomicBoolean()
        val keys = object : AesGcmKeyProvider by TestDocumentKeys {
            override fun getOrCreate() = TestDocumentKeys.getOrCreate().also {
                // 插件查询已返回时，取消第一次任务结果的落盘。
                if (host.reads() > 0 && cancelledOnce.compareAndSet(false, true)) throw cancelled
            }
        }
        val job = job(host, keys = keys)
        assertSame(cancelled, runCatching { job.run() }.exceptionOrNull())
        assertEquals("outcome_unknown", job.state())
        assertNull(job.field("result"))
        assertFalse(job.run())
        assertEquals(1, host.reads())
        assertEquals(listOf(dispatch(), result(RuntimeLogLevel.WARN, RuntimeLogCode.UNKNOWN)), job.logs())
        job.assertSafeBytes()
    }

    private fun dispatch() = Triple(RuntimeLogLevel.INFO, RuntimeLogEvent.CAPABILITY_DISPATCHED, RuntimeLogCode.PLUGIN_INVOKE)

    private fun result(level: RuntimeLogLevel, code: RuntimeLogCode) = Triple(level, RuntimeLogEvent.CAPABILITY_RESULT, code)

    private fun job(host: PluginDiagnosticsHost, expiresAt: Long = 2_000L, keys: AesGcmKeyProvider = TestDocumentKeys): StoredTestJob {
        host.host.setBackgroundEnabled(BackgroundCapabilityTestPackage.ID, true)
        val subject = testBackgroundSubject(host.grants.state.value!!.revision, PRIVATE_ACCOUNT)
        host.grants.unbind()
        return StoredTestJob(host, subject, directory.root, keys).also { it.persist(expiresAt = expiresAt) }
    }

    private class StoredTestJob(private val fixture: PluginDiagnosticsHost, private val subject: RemoteBackgroundSubject,
        private val directory: File, keys: AesGcmKeyProvider) {
        private val docs = EncryptedDocuments(fixture.app, "diagnostics-scheduled-query", keys)
        private val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        private val diagnostics = RuntimeDiagnostics(store)
        private val scheduler = fixture.app.getSystemService(JobScheduler::class.java)

        fun persist(expiresAt: Long = 2_000L, state: String = "scheduled", targetVersion: String = fixture.entry.version) {
            val entry = fixture.entry
            val content = Json.of(mapOf(
                "jobId" to PRIVATE_JOB, "osId" to OS_JOB, "state" to state, "pluginId" to entry.identity.pluginId,
                "author" to entry.identity.authorKeyFingerprint, "version" to entry.identity.version,
                "accountId" to subject.principal.accountId, "grantRevision" to subject.localGrantRevision,
                "remoteSubject" to subject.encode(), "capabilityId" to entry.id, "capabilityVersion" to targetVersion,
                "schemaSha256" to Json.sha256(entry.schema), "expiresAt" to expiresAt,
                "query" to mapOf("limit" to 1, "query" to PRIVATE_QUERY),
            ))
            docs.write(PRIVATE_JOB, Json.canonical(content).encodeToByteArray())
        }

        fun run(authority: RemoteBackgroundAuthority = RemoteBackgroundAuthority { RemoteBackgroundAdmission.Ready }): Boolean =
            PluginJobScheduler.runStoredJob(fixture.host, fixture.grants, authority, docs, PRIVATE_JOB, 1_000L, diagnostics)

        fun scheduleOsJob() {
            val info = JobInfo.Builder(OS_JOB, ComponentName(fixture.app, PluginTimerService::class.java))
                .setMinimumLatency(60_000L).build()
            assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(info))
        }

        fun hasPendingOsJob(): Boolean = scheduler.getPendingJob(OS_JOB) != null
        fun maintain(nowMillis: Long) = PluginJobScheduler.maintain(fixture.app, docs, diagnostics) { nowMillis }
        fun persistedBytes(): ByteArray? = docs.read(PRIVATE_JOB)
        fun bytes(): ByteArray = requireNotNull(persistedBytes())
        fun retentionEnd(): Long? = JsonFields.long(JsonFields.obj(Json.parse(bytes().decodeToString())), "expiresAt")
        fun field(name: String): JsonValue? = JsonFields.field(JsonFields.obj(Json.parse(bytes().decodeToString())), name)
        fun state(): String? = (field("state") as? JsonValue.JString)?.value

        fun logs() = flushDiagnostics().map { Triple(it.level, it.event, it.code) }

        fun assertSafeBytes() {
            val rawLog = directory.resolve("runtime-log-v1.jsonl").readText()
            listOf(PRIVATE_ACCOUNT, PRIVATE_JOB, PRIVATE_QUERY, PRIVATE_RECORD, PRIVATE_CODE, PRIVATE_FAILURE,
                fixture.entry.id, fixture.entry.identity.authorKeyFingerprint,
            ).forEach { assertFalse(rawLog.contains(it)) }
        }

        private fun flushDiagnostics(): List<RuntimeLogRecord> {
            // 用同步记录冲刷普通队列，让断言检查磁盘实际内容。
            store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)
            return store.snapshot().records.filter { it.event != RuntimeLogEvent.CONNECTION_FAILED }
        }
    }

    private companion object {
        const val OS_JOB = 9271
        const val PRIVATE_ACCOUNT = "private-scheduled-account"
        const val PRIVATE_JOB = "private-scheduled-request"
        const val PRIVATE_QUERY = "private-scheduled-query"
        const val PRIVATE_CODE = "THIRD_PARTY_DIAGNOSTIC_PRIVATE"
        const val PRIVATE_FAILURE = "private-scheduled-cancellation-message"
    }
}

internal data class PluginDiagnosticsHost(val app: Application, val host: ProductionPluginHost, val grants: PairingGrantStateHolder,
    val entry: VerifiedCapability, val reads: () -> Int)

/** 前台短信拒绝覆盖继续使用该入口。 */
internal fun withSmsDiagnosticsHost(beforeRead: () -> Unit = {}, action: (PluginDiagnosticsHost) -> Unit) =
    withDiagnosticsHost(ClientCapabilityFixture.SMS, "sms-diagnostics-test", "private-scheduled-sms-body", beforeRead, action)

private fun withSchedulerDiagnosticsHost(beforeRead: () -> Unit = {}, action: (PluginDiagnosticsHost) -> Unit) =
    withDiagnosticsHost(ClientCapabilityFixture.RECORDS, "scheduler-diagnostics-test", PRIVATE_RECORD, beforeRead, action)

/** 使用真实宿主、内核及签名插件验证执行边界，原语提供合成记录。 */
private fun withDiagnosticsHost(
    fixture: ClientCapabilityFixture,
    installationId: String,
    record: String,
    beforeRead: () -> Unit,
    action: (PluginDiagnosticsHost) -> Unit,
) {
    assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
    val app = ApplicationProvider.getApplicationContext<Application>()
    val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
    val calls = AtomicInteger()
    val provider = object : KernelPrimitiveProvider {
        override val primitiveId = fixture.primitive
        override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray {
            calls.incrementAndGet()
            beforeRead()
            return Json.canonical(Json.of(mapOf("records" to listOf(record)))).encodeToByteArray()
        }
    }
    val previousProvider = KernelPrimitiveRegistry.provider(provider.primitiveId)
    KernelPrimitiveRegistry.register(provider)
    try {
        val binding = PairingGrantBinding("https://client.example", "private-scheduled-account", installationId)
        val audit = AndroidAuditStore()
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit).apply { bind(binding) }
        val trust = DeveloperTrustMode()
        val host = thirdPartyOnlyHost(app, grants, trust, NativePluginLoader(trust), binding.installationId)
        host.installStore.install(fixture.packageBytes())
        host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities), host.runtimes,
            audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
            mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation))
        host.enable(fixture.pluginId, true)
        val entry = host.entries(fixture.pluginId).single { it.id.endsWith(".query") }
        host.setCapabilityPolicy(fixture.pluginId, entry.key, CapabilityPolicy(mode = CapabilityAuthorizationMode.READ_ONLY))
        action(PluginDiagnosticsHost(app, host, grants, entry, calls::get))
    } finally {
        KernelPrimitiveRegistry.unregister(provider)
        if (previousProvider != null) KernelPrimitiveRegistry.register(previousProvider)
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    }
}
