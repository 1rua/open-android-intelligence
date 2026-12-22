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
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityLockedException
import com.openandroidintelligence.gateway.remote.runtime.RemoteReconnectPolicy
import com.openandroidintelligence.mobile.phone.standby.phoneBackgroundAllowed
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

internal interface RemoteStandbyOwner {
    val standbyVisible: StateFlow<Boolean>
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
    private var observing: Job? = null
    private val ownership = Any()
    private var latestStartId = 0
    private var latestRequestId = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        latestRequestId = intent?.getLongExtra(START_REQUEST, 0L) ?: 0L
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return startupFailed(latestRequestId, startId, StandbyStart.UNAVAILABLE)
        // 启动确认超时后的重复请求复用同一服务的恢复任务，等待中的凭据读取继续完成。
        if (observing?.isActive == true) return START_STICKY
        val title = getString(UiR.string.remote_host_role)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(this, NOTIFICATION_ID, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_agent_reply)
            .setContentTitle(title).setContentIntent(open).setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIFICATION_ID, notification)
        } catch (failure: IllegalStateException) {
            return startupFailed(latestRequestId, startId, StandbyStart.RESTRICTED, failure)
        } catch (failure: SecurityException) {
            return startupFailed(latestRequestId, startId, StandbyStart.PERMISSION_DENIED, failure)
        }
        // 系统黏性重建时先按时提交前台通知，再从当前加密凭据恢复；退出或收到终态会结束服务。
        synchronized(ownershipLock) { activeOwner = ownership }
        observing = scope.launch { observeStandby(restartedBySystem = intent == null) }
        return START_STICKY
    }

    private suspend fun observeStandby(restartedBySystem: Boolean) {
        val standby = restoreStandby(restartedBySystem) ?: return
        if (!standby.value) {
            startupFailed(latestRequestId, latestStartId, StandbyStart.UNAVAILABLE)
            return
        }
        Log.i(STANDBY_LOG, "STANDBY_ACTIVE")
        coroutineScope {
            val background = launch {
                (application as RemoteStandbyOwner).standbyVisible.collectLatest { visible ->
                    if (!visible && standby.value && phoneBackgroundAllowed() == true) keepStandbyScheduled(standby)
                }
            }
            standby.first { eligible -> !eligible }
            background.cancel()
        }
        stopSelfResult(latestStartId)
    }

    /** 只在后台且用户与系统均允许时维持调度。每次续期前重查豁免，中途停止也有硬超时。 */
    private suspend fun keepStandbyScheduled(standby: StateFlow<Boolean>) {
        val power = getSystemService(PowerManager::class.java) ?: return
        try {
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OAI:RemoteStandby")
            lock.setReferenceCounted(false)
            try {
                while (standby.value && phoneBackgroundAllowed() == true) {
                    lock.acquire(60_000L)
                    delay(30_000L)
                }
            } finally {
                if (lock.isHeld) lock.release()
            }
        } catch (failure: SecurityException) {
            // 系统拒绝维持调度时仍保留服务及当前可用连接。
            Log.w(STANDBY_LOG, "STANDBY_WAKE_DENIED " + failure.javaClass.simpleName)
        }
    }

    private suspend fun restoreStandby(restartedBySystem: Boolean): StateFlow<Boolean>? {
        val retries = RemoteReconnectPolicy(jitterRatio = 0.0)
        var attempt = 0
        while (true) {
            val standby = runWorkspaceOperation<StateFlow<Boolean>?>(onFailure = { failure ->
                val outcome = when (failure) {
                    is SecurityException -> StandbyStart.PERMISSION_DENIED
                    is IOException, is RemoteIdentityLockedException, is TimeoutCancellationException -> StandbyStart.RESTRICTED
                    else -> StandbyStart.UNAVAILABLE
                }
                if (!restartedBySystem || outcome != StandbyStart.RESTRICTED) {
                    startupFailed(latestRequestId, latestStartId, outcome, failure)
                    return null
                }
                // 冷进程尚未发布授权，系统重建的服务持有通知时自行退避并重新核验。
                logStartupFailure(outcome, failure)
                null
            }) { withContext(Dispatchers.IO) { (application as RemoteStandbyOwner).restoreHostStandby() } }
            if (standby != null) return standby
            delay(retries.delayMs(attempt++))
        }
    }

    private fun startupFailed(requestId: Long, startId: Int, outcome: StandbyStart, failure: Throwable? = null): Int {
        logStartupFailure(outcome, failure)
        stopSelfResult(startId)
        val receiver = synchronized(ownershipLock) { pendingStart?.takeIf { it.id == requestId }?.failure }
        receiver?.complete(outcome)
        return START_NOT_STICKY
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
                if (app.canRestoreHostStandby()) RemoteHostStandbyService.requestStart(context)
            } finally { pending.finish() }
        }
    }
}
