package com.openandroidintelligence.mobile

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteException
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityCorruptedException
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityLockedException
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.conversation.data.remote.RemoteSessionException
import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace
import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace.HistoryPrefetch
import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace.PrefetchEnd
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 回调只登记执行实例，数据库和网络操作交由后台协程。 */
class RemoteHistoryPrefetchJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private data class Run(
        val params: JobParameters,
        val network: Network,
        val version: String,
        val job: Job,
        val trace: HistoryPrefetch,
    ) {
        fun matches(other: JobParameters) = params.jobId == other.jobId &&
            version == other.extras.getString(RemoteHistoryPrefetchSelection.VERSION)
    }
    private var active: Run? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? OpenAndroidIntelligenceApplication ?: return false
        val version = params.extras.getString(RemoteHistoryPrefetchSelection.VERSION) ?: return false
        val network = params.network ?: return false
        val conditions = PrefetchJobConditions(this, network)
        if (!conditions.isAvailable()) return false
        active?.let {
            it.trace.finish(PrefetchEnd.REPLACED)
            it.job.cancel()
        }
        val trace = AndroidConnectionTrace.startHistoryPrefetch()
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                runBatch(app, version, conditions, trace)
            } finally {
                trace.finish(PrefetchEnd.WORKER_EXITED)
                finishCurrent(params, coroutineContext[Job])
            }
        }
        active = Run(params, network, version, task, trace)
        task.start()
        return true
    }

    private suspend fun runBatch(
        app: OpenAndroidIntelligenceApplication,
        version: String,
        conditions: PrefetchJobConditions,
        trace: HistoryPrefetch,
    ) {
        try {
            withContext(Dispatchers.IO) {
                val worker = requireNotNull(coroutineContext[Job])
                conditions.watch(onLost = {
                    trace.finish(PrefetchEnd.CONDITIONS_LOST)
                    worker.cancel()
                }) {
                    app.backgroundRemoteRuntime.runHistoryPrefetch(version, conditions.wifi, conditions::isAvailable)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RemoteRpcException) {
            Log.i(TAG, "HISTORY_PREFETCH_CONNECTION_UNAVAILABLE:${failure.javaClass.simpleName}")
        } catch (failure: RemoteSessionException) {
            Log.i(TAG, "HISTORY_PREFETCH_DIRECTORY_UNAVAILABLE:${failure.javaClass.simpleName}")
        } catch (failure: RemoteIdentityLockedException) {
            Log.i(TAG, "HISTORY_PREFETCH_IDENTITY_LOCKED:${failure.javaClass.simpleName}")
        } catch (failure: RemoteIdentityCorruptedException) {
            Log.w(TAG, "HISTORY_PREFETCH_IDENTITY_CORRUPTED:${failure.javaClass.simpleName}")
        } catch (failure: IOException) {
            Log.w(TAG, "HISTORY_PREFETCH_IO_UNAVAILABLE:${failure.javaClass.simpleName}")
        } catch (failure: SQLiteException) {
            Log.w(TAG, "HISTORY_PREFETCH_MIRROR_UNAVAILABLE:${failure.javaClass.simpleName}")
        } catch (failure: SecurityException) {
            Log.w(TAG, "HISTORY_PREFETCH_NETWORK_PERMISSION_UNAVAILABLE:${failure.javaClass.simpleName}")
        } catch (failure: IllegalStateException) {
            Log.w(TAG, "HISTORY_PREFETCH_STATE_UNAVAILABLE:${failure.javaClass.simpleName}")
        }
    }

    private fun finishCurrent(params: JobParameters, task: Job?) {
        if (active?.job !== task) return
        active = null
        jobFinished(params, false)
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val run = active?.takeIf { it.matches(params) } ?: return false
        active = null
        run.trace.finish(PrefetchEnd.SYSTEM_STOP)
        run.job.cancel()
        return false
    }

    override fun onNetworkChanged(params: JobParameters) {
        val run = active?.takeIf { it.matches(params) } ?: return
        if (params.network != run.network) {
            run.trace.finish(PrefetchEnd.NETWORK_CHANGED)
            run.job.cancel()
        }
    }

    override fun onDestroy() {
        active?.trace?.finish(PrefetchEnd.SERVICE_DESTROYED)
        active = null
        scope.cancel()
        super.onDestroy()
    }

    private companion object { const val TAG = "HistoryPrefetch" }
}

internal class PrefetchJobConditions(private val context: Context, network: Network) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)!!
    private val battery = context.getSystemService(BatteryManager::class.java)!!
    val wifi = RemotePrefetchNetwork(connectivity, network)

    fun isAvailable(): Boolean = battery.isCharging && wifi.isAvailable()

    suspend fun watch(onLost: () -> Unit, block: suspend () -> Unit) {
        val power = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_POWER_DISCONNECTED || !isAvailable()) onLost()
            }
        }
        val changes = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) { if (network == wifi.network) onLost() }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (network == wifi.network && !RemotePrefetchNetwork.isEligible(capabilities)) onLost()
            }
        }
        ContextCompat.registerReceiver(context, power, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            connectivity.registerNetworkCallback(RemotePrefetchNetwork.request(), changes)
            try {
                if (isAvailable()) block() else onLost()
            } finally {
                connectivity.unregisterNetworkCallback(changes)
            }
        } finally {
            context.unregisterReceiver(power)
        }
    }
}
