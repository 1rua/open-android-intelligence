package com.openandroidintelligence.calls

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import com.openandroidintelligence.capability.AuthorizedAutoSendSubscription
import com.openandroidintelligence.capability.CallLogSyncInterval
import com.openandroidintelligence.capability.CapabilityAvailability
import com.openandroidintelligence.capability.LocalCallLogAutoSendAuthorizer
import com.openandroidintelligence.capability.LocalCallLogAutoSendRequest
import com.openandroidintelligence.capability.LocalCallLogAutoSendState

/** Platform-neutral schedule control owned only by local settings composition. */
interface CallLogJobScheduler {
    fun schedule(interval: CallLogSyncInterval)
    fun cancel()
}

/** Small Android boundary that keeps JobInfo construction host-testable. */
internal interface AndroidCallLogJobScheduler {
    fun schedulePeriodic(job: ScheduledPeriodicCallLogJob): Boolean
    fun cancel(jobId: Int)
}

internal data class ScheduledPeriodicCallLogJob(
    val jobId: Int,
    val periodMs: Long,
    val persisted: Boolean,
)

class CallLogJobSchedulingException :
    IllegalStateException("CALL_LOG_PERIODIC_JOB_SCHEDULING_FAILED")

/** Creates only the fixed, non-persisted low-frequency call-log job. */
class AndroidCallLogSyncScheduler private constructor(
    private val jobs: AndroidCallLogJobScheduler,
) : CallLogJobScheduler {
    constructor(context: Context) : this(AndroidCallLogJobSchedulerAdapter(context.applicationContext))

    internal constructor(
        jobs: AndroidCallLogJobScheduler,
        @Suppress("UNUSED_PARAMETER") testOnly: Unit = Unit,
    ) : this(jobs)

    override fun schedule(interval: CallLogSyncInterval) {
        val periodMs = interval.periodMs
        if (periodMs == null) {
            cancel()
            return
        }
        val scheduled = callOperation({ throw diagnosed(it, CallLogJobSchedulingException()) }) {
            jobs.schedulePeriodic(ScheduledPeriodicCallLogJob(JOB_ID, periodMs, persisted = false))
        }
        if (!scheduled) throw CallLogJobSchedulingException()
    }

    override fun cancel() {
        callOperation({ throw diagnosed(it, CallLogJobSchedulingException()) }) { jobs.cancel(JOB_ID) }
    }

    companion object {
        const val JOB_ID = 0x43414C
    }
}

private class AndroidCallLogJobSchedulerAdapter(context: Context) : AndroidCallLogJobScheduler {
    private val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java)) {
        "JobScheduler is unavailable"
    }
    private val service = ComponentName(context, CallLogSyncJobService::class.java)

    @SuppressLint("MissingPermission")
    override fun schedulePeriodic(job: ScheduledPeriodicCallLogJob): Boolean {
        check(!job.persisted) { "call-log jobs must not persist across reboot" }
        return scheduler.schedule(
            JobInfo.Builder(job.jobId, service)
                .setPeriodic(job.periodMs)
                .setPersisted(false)
                .build(),
        ) == JobScheduler.RESULT_SUCCESS
    }

    override fun cancel(jobId: Int) {
        scheduler.cancel(jobId)
    }
}

fun interface CallLogAutoSyncRunner {
    suspend fun runOnce(subscription: AuthorizedAutoSendSubscription): CallLogSyncRunResult
}

data class CallLogScheduledRunResult(
    val ran: Boolean,
    val retryPending: Boolean,
)

/** Deny-first runtime that revalidates every local input for every invocation. */
class CallLogRuntime(
    private val settings: PersistentCallLogSettingsAuthority,
    private val availability: CallLogAvailabilitySource,
    private val state: CallLogSyncStateStore,
    private val runner: CallLogAutoSyncRunner?,
    private val localAuthorizer: LocalCallLogAutoSendAuthorizer =
        LocalCallLogAutoSendAuthorizer(),
) {
    suspend fun runScheduled(): CallLogScheduledRunResult {
        val subscription = currentSubscription()
            ?: return CallLogScheduledRunResult(ran = false, retryPending = false)
        val currentRunner = runner
            ?: return CallLogScheduledRunResult(ran = false, retryPending = true)
        return callOr(CallLogScheduledRunResult(ran = true, retryPending = true)) {
            val result = currentRunner.runOnce(subscription)
            CallLogScheduledRunResult(ran = true, retryPending = result.retained > 0 || result.failure != null)
        }
    }

    /** Recomputes stop retry from current authority; no prior subscription is reused. */
    fun retryAfterStop(): Boolean {
        val subscription = currentSubscription()
        return runner != null && subscription != null
    }

    private fun currentSubscription(): AuthorizedAutoSendSubscription? {
        // 即使其中一项失效，也要重新读取全部本机证据。
        val snapshot = callOr(null) { settings.snapshot() }
        val currentAvailability = callOr(null) { availability.current() }
        val currentState = callOr(null) { state.snapshot() }
        val currentSettings = snapshot ?: return null
        val policy = scheduledPolicy(currentSettings) ?: return null
        if (currentAvailability != CapabilityAvailability.READY || currentState?.policyRevision != policy.policyRevision) {
            return null
        }
        val confirmed = callOr(null) { settings.snapshot() }
        if (confirmed != currentSettings) return null
        val grant = callOr(null) { settings.capabilityGrant() }
        return localAuthorizer.authorize(
            request = LocalCallLogAutoSendRequest(
                policyRevision = policy.policyRevision,
                authorizationRevision = currentSettings.authorizationRevision,
            ),
            localState = LocalCallLogAutoSendState(
                grant = grant,
                authorizationRevision = confirmed.authorizationRevision,
            ),
            availability = currentAvailability,
        )
    }

    private fun scheduledPolicy(snapshot: CallLogSettingsSnapshot): CallLogLocalPolicy? {
        if (snapshot.corrupted || snapshot.epochExhausted) return null
        val policy = (snapshot.phase as? CallLogSettingsPhase.Enabled)?.policy ?: return null
        return policy.takeIf { it.autoSendEnabled && it.syncInterval != CallLogSyncInterval.MANUAL }
    }

    companion object {
        fun denyFirst(): CallLogRuntime = CallLogRuntime(
            settings = PersistentCallLogSettingsAuthority(InMemoryCallLogSettingsPersistence()),
            availability = CallLogAvailabilitySource { CapabilityAvailability.DISABLED },
            state = DenyFirstCallLogSyncStateStore,
            runner = null,
        )
    }
}

private object DenyFirstCallLogSyncStateStore : CallLogSyncStateStore {
    override fun snapshot(): CallLogSyncState? = null
    override fun initialize(state: CallLogSyncState) = Unit
    override fun advance(expectedSourceEpoch: ULong, cursor: CallLogCursor, policyRevision: ULong): Boolean = false
    override fun resetWithRotatedKey(state: CallLogSyncState) = Unit
}

fun interface CallLogRuntimeFactory {
    fun create(context: Context): CallLogRuntime
}

/** An uninstalled or reset service cannot reach the call-log provider. */
object CallLogRuntimeFactoryRegistry {
    private val denyFirstFactory = CallLogRuntimeFactory { CallLogRuntime.denyFirst() }

    @Volatile
    private var factory: CallLogRuntimeFactory = denyFirstFactory

    fun install(value: CallLogRuntimeFactory) {
        factory = value
    }

    fun create(context: Context): CallLogRuntime = factory.create(context.applicationContext)

    fun reset() {
        factory = denyFirstFactory
    }
}
