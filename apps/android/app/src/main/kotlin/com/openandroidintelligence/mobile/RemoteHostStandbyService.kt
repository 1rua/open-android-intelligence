package com.openandroidintelligence.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityLockedException
import com.openandroidintelligence.gateway.remote.runtime.RemoteReconnectPolicy
import com.openandroidintelligence.gateway.remote.runtime.RemoteReconnectSignal
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

internal interface RemoteStandbyOwner {
    fun canRestoreHostStandby(): Boolean
    suspend fun restoreHostStandby(): StateFlow<Boolean>
    fun stopHostStandby()
}

internal enum class StandbyStart { REQUESTED, RESTRICTED, PERMISSION_DENIED, UNAVAILABLE }

/** 凭据恢复可能晚于界面退到后台。仅在系统豁免或界面可见时启动，已有服务直接复用。 */
internal suspend fun maintainHostStandby(
    enabled: StateFlow<Boolean>,
    running: StateFlow<Boolean>,
    visible: StateFlow<Boolean>,
    exempt: () -> Boolean,
    request: suspend () -> StandbyStart,
) {
    var denied = false
    fun canStart() = enabled.value && !running.value && (visible.value || exempt())
    combine(enabled, running, visible) { allowed, active, foreground ->
        Log.i(STANDBY_LOG, "STANDBY_POLICY enabled=$allowed active=$active visible=$foreground")
        allowed to canStart()
    }.distinctUntilChanged().collectLatest { (allowed, canStartNow) ->
        if (!allowed) denied = false
        if (canStartNow && !denied) denied = retryStandbyStart(running, ::canStart, request)
    }
}

/** 同一次授权仅重试暂时失败，明确拒绝后等重新授权。 */
private suspend fun retryStandbyStart(
    running: StateFlow<Boolean>, canStart: () -> Boolean, request: suspend () -> StandbyStart,
): Boolean {
    val retries = RemoteReconnectPolicy(jitterRatio = 0.0)
    var attempt = 0
    while (canStart()) {
        when (awaitStandbyTakeover(running, request)) {
            StandbyStart.REQUESTED -> return false
            StandbyStart.PERMISSION_DENIED, StandbyStart.UNAVAILABLE -> return true
            StandbyStart.RESTRICTED -> delay(retries.delayMs(attempt++))
        }
    }
    return false
}

/** Android 接收请求后仍须等待服务接管，或者收到此次启动的明确失败。 */
private suspend fun awaitStandbyTakeover(running: StateFlow<Boolean>, request: suspend () -> StandbyStart): StandbyStart =
    withTimeoutOrNull(STANDBY_TAKEOVER_TIMEOUT_MS) {
        request().also { outcome -> if (outcome == StandbyStart.REQUESTED) running.first { it } }
    } ?: run {
        Log.w(STANDBY_LOG, "STANDBY_TAKEOVER_TIMEOUT")
        StandbyStart.RESTRICTED
    }

/** 服务只在用户授权后维持普通 Client，所有动作仍受本机权限约束。 */
class RemoteHostStandbyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ownership = Any()
    private var observation: StandbyObservation? = null

    private class StandbyObservation(var startId: Int, var requestId: Long) {
        lateinit var job: Job
        var standby: StateFlow<Boolean>? = null
        val retry = RemoteReconnectSignal()

        fun reuseFor(startId: Int, requestId: Long) {
            this.startId = startId
            // 系统重复启动只更新服务编号，已有显式请求继续接收本轮结果。
            if (requestId == 0L) return
            val systemRestore = this.requestId == 0L
            this.requestId = requestId
            if (systemRestore && standby == null) retry.wake()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestId = intent?.getLongExtra(START_REQUEST, 0L) ?: 0L
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return startupFailed(requestId, startId, StandbyStart.UNAVAILABLE)
        val current = observation
        if (current != null && current.job.isActive) {
            // 重复启动可复用在途读取或有效待命。已撤权的观察任务不能接收本次启动编号。
            if (current.standby?.value != false) {
                current.reuseFor(startId, requestId)
                return START_STICKY
            }
            current.job.cancel()
        } else {
            val notification = createStandbyNotification()
            try {
                if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                else startForeground(NOTIFICATION_ID, notification)
            } catch (failure: IllegalStateException) {
                return startupFailed(requestId, startId, StandbyStart.RESTRICTED, failure)
            } catch (failure: SecurityException) {
                return startupFailed(requestId, startId, StandbyStart.PERMISSION_DENIED, failure)
            }
            synchronized(ownershipLock) { activeOwner = ownership }
        }
        val next = StandbyObservation(startId, requestId)
        next.job = scope.launch(start = CoroutineStart.LAZY) { observeStandby(next) }
        observation = next
        next.job.start()
        return START_STICKY
    }

    private fun createStandbyNotification(): Notification {
        val title = getString(UiR.string.remote_host_role)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(this, NOTIFICATION_ID, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_agent_reply)
            .setContentTitle(title).setContentIntent(open).setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).build()
    }

    private suspend fun observeStandby(current: StandbyObservation) {
        val standby = restoreStandby(current) ?: return
        current.standby = standby
        Log.i(STANDBY_LOG, "STANDBY_ACTIVE")
        standby.first { eligible -> !eligible }
        stopSelfResult(current.startId)
    }

    private suspend fun restoreStandby(current: StandbyObservation): StateFlow<Boolean>? {
        val retries = RemoteReconnectPolicy(jitterRatio = 0.0)
        var attempt = 0
        while (true) {
            val restoringRequestId = current.requestId
            val standby = runWorkspaceOperation<StateFlow<Boolean>?>(onFailure = { failure ->
                val outcome = restoreFailureOutcome(failure)
                if (current.requestId != 0L || outcome != StandbyStart.RESTRICTED) {
                    startupFailed(current.requestId, current.startId, outcome, failure)
                    return null
                }
                // 冷进程尚未发布授权，系统重建的服务持有通知时自行退避并重新核验。
                logStartupFailure(outcome, failure)
                null
            }) { withContext(Dispatchers.IO) { (application as RemoteStandbyOwner).restoreHostStandby() } }
            if (standby == null) {
                current.retry.await(retries.delayMs(attempt++))
                continue
            }
            if (standby.value) return standby
            // 后台读取返回前可能已交付新请求。失效的待命状态须用本次授权重新核验。
            if (restoringRequestId == current.requestId) {
                startupFailed(current.requestId, current.startId, StandbyStart.UNAVAILABLE)
                return null
            }
        }
    }

    private fun restoreFailureOutcome(failure: Throwable): StandbyStart = when (failure) {
        is SecurityException -> StandbyStart.PERMISSION_DENIED
        is IOException, is RemoteIdentityLockedException, is TimeoutCancellationException -> StandbyStart.RESTRICTED
        else -> StandbyStart.UNAVAILABLE
    }

    private fun startupFailed(requestId: Long, startId: Int, outcome: StandbyStart, failure: Throwable? = null): Int {
        logStartupFailure(outcome, failure)
        stopSelfResult(startId)
        completeStartFailure(requestId, outcome)
        return START_NOT_STICKY
    }

    private fun completeStartFailure(requestId: Long, outcome: StandbyStart) {
        val receiver = synchronized(ownershipLock) { pendingStart?.takeIf { it.id == requestId }?.failure }
        receiver?.complete(outcome)
    }

    private fun logStartupFailure(outcome: StandbyStart, failure: Throwable?) {
        // 只记录失败分类与异常类型，避免系统异常文本包含用户数据。
        val failureType = failure?.let { " ${it.javaClass.simpleName}" }.orEmpty()
        Log.w(STANDBY_LOG, "STANDBY_${outcome.name}$failureType")
    }
    override fun onDestroy() {
        // 凭据读取可能晚于 onDestroy 完成。旧实例只在所有子任务退役且没有新实例接管时释放待命。
        val owner = application as? RemoteStandbyOwner
        scope.coroutineContext.job.invokeOnCompletion {
            synchronized(ownershipLock) {
                if (activeOwner === ownership) {
                    activeOwner = null
                    owner?.stopHostStandby()
                    Log.i(STANDBY_LOG, "STANDBY_STOPPED")
                }
            }
        }
        scope.cancel()
        // 系统撤销服务时只通知已交付给本实例的请求，其他实例仍可接管各自的启动。
        observation?.let { completeStartFailure(it.requestId, StandbyStart.RESTRICTED) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    companion object {
        internal const val CHANNEL = "remote-host-standby"
        internal const val NOTIFICATION_ID = 2402
        private const val START_REQUEST = "standby_start_request"
        private val ownershipLock = Any()
        private var activeOwner: Any? = null
        private var nextStartId = 0L
        private var pendingStart: PendingStart? = null
        private class PendingStart(val id: Long, val failure: CompletableDeferred<StandbyStart> = CompletableDeferred())

        /** 接管成功由 standbyActive 发布，失败只返回给发起本次启动的观察者。 */
        internal suspend fun requestStartAndAwaitFailure(context: Context, onRequested: () -> Unit = {}): StandbyStart {
            val pending = synchronized(ownershipLock) { PendingStart(++nextStartId).also { pendingStart = it } }
            try {
                val outcome = requestStart(context, pending.id)
                if (outcome != StandbyStart.REQUESTED) return outcome
                onRequested()
                return pending.failure.await()
            } finally {
                synchronized(ownershipLock) { if (pendingStart === pending) pendingStart = null }
            }
        }

        internal fun requestStart(context: Context, requestId: Long = 0L): StandbyStart {
            return try {
                val intent = Intent(context, RemoteHostStandbyService::class.java).putExtra(START_REQUEST, requestId)
                ContextCompat.startForegroundService(context, intent)
                Log.i(STANDBY_LOG, "STANDBY_REQUESTED")
                StandbyStart.REQUESTED
            } catch (failure: IllegalStateException) {
                Log.w(STANDBY_LOG, "STANDBY_START_RESTRICTED ${failure.javaClass.simpleName}")
                StandbyStart.RESTRICTED
            } catch (failure: SecurityException) {
                Log.w(STANDBY_LOG, "STANDBY_PERMISSION_DENIED ${failure.javaClass.simpleName}")
                StandbyStart.PERMISSION_DENIED
            }
        }
    }
}

internal const val STANDBY_LOG = "OAI-Remote-Standby"
internal const val STANDBY_TAKEOVER_TIMEOUT_MS = 10_000L

/** 系统完成解锁启动或覆盖安装后，为仍允许后台待命的账号恢复前台待命服务。 */
class RemoteHostBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? RemoteStandbyOwner ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (eligibleAfterBoot(app)) RemoteHostStandbyService.requestStart(context)
            } finally { pending.finish() }
        }
    }

    private suspend fun eligibleAfterBoot(app: RemoteStandbyOwner): Boolean {
        // 广播只短暂重查本地授权。未确认前不启动通知，服务接管后仍须再次核验。
        repeat(4) { attempt ->
            runWorkspaceOperation(onFailure = { failure ->
                val retryable = failure is IOException || failure is RemoteIdentityLockedException
                if (!retryable || attempt == 3) {
                    Log.w(STANDBY_LOG, "STANDBY_BOOT_UNAVAILABLE " + failure.javaClass.simpleName)
                    return false
                }
                delay(250L shl attempt)
            }) { return app.canRestoreHostStandby() }
        }
        return false
    }
}
