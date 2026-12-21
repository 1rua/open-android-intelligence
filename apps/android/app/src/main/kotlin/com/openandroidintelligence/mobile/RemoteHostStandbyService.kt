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
import com.openandroidintelligence.gateway.remote.runtime.RemoteReconnectPolicy
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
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

internal enum class StandbyStart { REQUESTED, RESTRICTED, PERMISSION_DENIED }

/** 凭据恢复可能晚于界面退到后台。仅在系统豁免或界面可见时启动，已有服务直接复用。 */
internal suspend fun maintainHostStandby(
    enabled: StateFlow<Boolean>,
    running: StateFlow<Boolean>,
    visible: StateFlow<Boolean>,
    exempt: () -> Boolean,
    request: () -> StandbyStart,
) {
    fun eligible() = enabled.value && !running.value && (visible.value || exempt())
    combine(enabled, running, visible) { allowed, active, foreground ->
        Log.i(STANDBY_LOG, "STANDBY_POLICY enabled=$allowed active=$active visible=$foreground")
        eligible()
    }.startVisibleHostStandby {
        if (eligible()) request() else StandbyStart.PERMISSION_DENIED
    }
}

/** 系统短暂拒绝前台服务时逐步延长间隔。权限被拒、失去资格或启动成功后立即停止重试。 */
internal suspend fun Flow<Boolean>.startVisibleHostStandby(request: () -> StandbyStart) {
    val retries = RemoteReconnectPolicy(jitterRatio = 0.0)
    distinctUntilChanged().collectLatest { eligible ->
        if (!eligible) return@collectLatest
        var attempt = 0
        while (currentCoroutineContext().isActive && request() == StandbyStart.RESTRICTED) {
            delay(retries.delayMs(attempt++))
        }
    }
}

/** 服务只在用户授权后维持普通 Client，所有动作仍受本机权限约束。 */
class RemoteHostStandbyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing: Job? = null
    private val ownership = Any()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return unavailable(startId)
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
        } catch (_: IllegalStateException) { return unavailable(startId) }
          catch (_: SecurityException) { return unavailable(startId) }
        // 系统黏性重建时先按时提交前台通知，再从当前加密凭据恢复；退出或收到终态会结束服务。
        synchronized(ownershipLock) { activeOwner = ownership }
        observing?.cancel()
        observing = scope.launch {
            try {
                val standby = withContext(Dispatchers.IO) { (application as RemoteStandbyOwner).restoreHostStandby() }
                if (standby.value) Log.i(STANDBY_LOG, "STANDBY_ACTIVE")
                standby.first { eligible -> !eligible }
                stopSelfResult(startId)
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (_: Exception) { unavailable(startId) }
        }
        return START_STICKY
    }

    private fun unavailable(startId: Int): Int {
        Log.w(STANDBY_LOG, "STANDBY_UNAVAILABLE")
        stopSelfResult(startId)
        return START_NOT_STICKY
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
        private val ownershipLock = Any()
        private var activeOwner: Any? = null
        internal fun requestStart(context: Context): StandbyStart {
            return try {
                ContextCompat.startForegroundService(context, Intent(context, RemoteHostStandbyService::class.java))
                Log.i(STANDBY_LOG, "STANDBY_REQUESTED")
                StandbyStart.REQUESTED
            } catch (_: IllegalStateException) {
                Log.w(STANDBY_LOG, "STANDBY_START_RESTRICTED")
                StandbyStart.RESTRICTED
            } catch (_: SecurityException) {
                Log.w(STANDBY_LOG, "STANDBY_PERMISSION_DENIED")
                StandbyStart.PERMISSION_DENIED
            }
        }
    }
}

private const val STANDBY_LOG = "OAI-Remote-Standby"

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
