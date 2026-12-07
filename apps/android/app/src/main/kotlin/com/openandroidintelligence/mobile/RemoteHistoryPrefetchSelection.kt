package com.openandroidintelligence.mobile

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import java.util.UUID

internal data class RemotePrefetchTarget(val version: String, val agent: AgentKey, val accountEpoch: Long)

/** 持久化已经在线确认的目标。系统任务仅携带选择版本，不携带身份或凭据。 */
internal class RemoteHistoryPrefetchSelection(private val context: Context) {
    private val preferences = context.getSharedPreferences("remote-history-prefetch-v1", Context.MODE_PRIVATE)
    private val scheduler get() = context.getSystemService(JobScheduler::class.java)

    @Synchronized fun confirm(account: RemoteActiveAccount, agent: AgentKey) {
        if (agent.accountId != account.accountId || agent.origin.value != account.origin) return
        val current = target(account)
        val version = current?.version?.takeIf { current.agent == agent } ?: save(account, agent) ?: return
        val jobs = scheduler ?: return
        try {
            if (jobs.getPendingJob(JOB_ID)?.extras?.getString(VERSION) == version) return
            if (jobs.schedule(jobInfo(context, version)) != JobScheduler.RESULT_SUCCESS) {
                Log.w(TAG, "HISTORY_PREFETCH_SCHEDULE_DEFERRED")
            }
        } catch (failure: IllegalStateException) {
            Log.w(TAG, "HISTORY_PREFETCH_SCHEDULE_UNAVAILABLE:${failure.javaClass.simpleName}")
        }
    }

    @Synchronized fun target(account: RemoteActiveAccount): RemotePrefetchTarget? {
        if (preferences.getLong("epoch", -1) != account.epoch || preferences.getString("account", null) != account.accountId ||
            preferences.getString("origin", null) != account.origin) return null
        val version = preferences.getString(VERSION, null) ?: return null
        val host = preferences.getString("host", null) ?: return null
        val backend = preferences.getString("backend", null) ?: return null
        val agent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(account.origin), account.accountId, host, BackendId(backend))
        return RemotePrefetchTarget(version, agent, account.epoch)
    }

    @Synchronized fun clearIfDifferent(account: RemoteActiveAccount, agent: AgentKey) {
        target(account)?.takeIf { it.agent != agent }?.let { clear() }
    }

    @Synchronized fun clear() {
        if (!preferences.edit().clear().commit()) Log.w(TAG, "HISTORY_PREFETCH_SELECTION_CLEAR_FAILED")
        scheduler?.cancel(JOB_ID)
    }

    private fun save(account: RemoteActiveAccount, agent: AgentKey): String? {
        val version = UUID.randomUUID().toString()
        val saved = preferences.edit().clear().putString(VERSION, version)
            .putLong("epoch", account.epoch).putString("account", account.accountId).putString("origin", account.origin)
            .putString("host", agent.hostId).putString("backend", agent.backendId.value).commit()
        if (!saved) Log.w(TAG, "HISTORY_PREFETCH_SELECTION_SAVE_FAILED")
        return version.takeIf { saved }
    }

    @Synchronized fun position(target: RemotePrefetchTarget): RemotePrefetchPosition? {
        if (preferences.getString(VERSION, null) != target.version) return null
        val workspace = preferences.getString("scanWorkspace", null) ?: return null
        return RemotePrefetchPosition(workspace, preferences.getString("scanCursor", null), preferences.getString("scanSession", null))
    }

    @Synchronized fun savePosition(target: RemotePrefetchTarget, position: RemotePrefetchPosition?) {
        if (preferences.getString(VERSION, null) != target.version) return
        preferences.edit().putString("scanWorkspace", position?.workspaceId).putString("scanCursor", position?.pageCursor)
            .putString("scanSession", position?.afterSessionId).apply()
    }

    companion object {
        private const val TAG = "HistoryPrefetch"
        private const val JOB_ID = 0x48495354
        const val VERSION = "selectionVersion"

        fun jobInfo(context: Context, version: String): JobInfo =
            JobInfo.Builder(JOB_ID, ComponentName(context, RemoteHistoryPrefetchJobService::class.java))
                .setRequiresCharging(true)
                .setRequiredNetwork(RemotePrefetchNetwork.request())
                .setPeriodic(RemoteHistoryPrefetchBatch.PERIOD_MILLIS)
                .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setPriority(JobInfo.PRIORITY_LOW) }
                .setPersisted(true)
                .setExtras(PersistableBundle().apply { putString(VERSION, version) })
                .build()
    }
}
