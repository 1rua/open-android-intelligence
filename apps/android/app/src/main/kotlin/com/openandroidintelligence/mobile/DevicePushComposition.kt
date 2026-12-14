package com.openandroidintelligence.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.openandroidintelligence.mobile.push.*
import com.openandroidintelligence.capability.DevicePushSourcesRegistry
import com.openandroidintelligence.capability.DevicePushSources
import com.openandroidintelligence.capability.DevicePushNotificationObserver
import com.openandroidintelligence.capability.DevicePushNotification
import com.openandroidintelligence.capability.DevicePushSmsQuery
import com.openandroidintelligence.kernel.SmsScopeMode
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.hasSystemNotificationListenerAccess
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 手机原生采集、本机独立授权、Remote确切会话通知和系统调度的生产装配。 */
class DevicePushComposition(private val app: OpenAndroidIntelligenceApplication, installationId: String) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cycle = Mutex()
    @Volatile private var started = false
    private val identity = RemotePushIdentity(app)
    val targetDirectory: PushTargetDirectory get() = app.backgroundRemoteRuntime.pushDirectory
    val issue = MutableStateFlow<String?>(null)
    private var observedAccount: com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount? = null
    private var visibleJob: Job? = null
    private var loginObserver: Job? = null
    private var smsObserver: ContentObserver? = null
    private val readAccess = object : PushSystemAccess {
        override fun isGranted(kind: PushKind): Boolean = authorizationRevision(kind) != null

        override fun authorizationRevision(kind: PushKind): Long? {
            val group = when (kind) {
                PushKind.SMS -> {
                    if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return null
                    BuiltInDeviceCapability.SMS
                }
                PushKind.NOTIFICATION -> {
                    if (!hasSystemNotificationListenerAccess(app)) return null
                    BuiltInDeviceCapability.NOTIFICATION
                }
            }
            return app.pluginHost.proactiveReadRevision(group)
        }
    }
    val runtime: DevicePushRuntime? = runCatching {
        DevicePushRuntime(EncryptedPushStateStore.fromContext(app, installationId), readAccess)
    }.getOrElse { failure ->
        Log.w("DevicePush", "主动推送加密状态初始化失败", failure)
        issue.value = "PUSH_ENCRYPTED_STATE_UNAVAILABLE"
        null
    }
    private val transport = runtime?.let {
        RemotePushTransport(loadPushMessageTemplates(app), app.backgroundRemoteRuntime.pushDirectory::withSession, identity::isCurrent)
    }
    private val emergencyObserver=com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.observeEmergencyStop {
        runtime?.onEmergencyStop()
    }

    private fun synchronizeLogin(): Boolean {
        val account=runCatching { identity.active() }.getOrNull()
        synchronized(this) {
            if (observedAccount != account) {
                runtime?.onRemoteAccountChanged(account?.origin,account?.accountId,account?.epoch)
                observedAccount=account
            }
        }
        return account != null
    }

    private val notificationObserver = object : DevicePushNotificationObserver {
        override fun canCaptureActiveNotifications(): Boolean {
            val local = runtime ?: return false
            return synchronizeLogin() && local.isCollectionAllowed(PushKind.NOTIFICATION)
        }

        override fun capture(packageName: String, read: () -> DevicePushNotification?) {
            val local = runtime ?: return
            val result = capturePushNotification(local, packageName, ::synchronizeLogin, read) ?: return
            if (result.status in setOf(PushCaptureStatus.QUEUE_FULL, PushCaptureStatus.TOO_LARGE)) issue.value = "PUSH_QUEUE_CAPACITY_REACHED"
            kick()
        }
    }

    @Synchronized fun start() {
        if (started) return
        started = true
        runtime?.onWorkAvailable = ::kick
        DevicePushSourcesRegistry.current?.installNotificationObserver(notificationObserver)
        observeInstallationPolicy()
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { kick() }
        }
        smsObserver = observer
        app.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        val scheduler = app.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(PERIODIC_JOB) == null) scheduler.schedule(
            JobInfo.Builder(PERIODIC_JOB, ComponentName(app, DevicePushJobService::class.java))
                .setPeriodic(15 * 60_000L).setPersisted(true).build())
        kick()
    }

    private fun observeInstallationPolicy() {
        val local = runtime ?: return
        scope.launch {
            app.pairingGrants.state
                .map { PushKind.entries.map(readAccess::authorizationRevision) }
                .distinctUntilChanged()
                .collect { local.onInstallationPolicyChanged() }
        }
    }

    fun kick() {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(DELIVERY_JOB) == null) scheduler.schedule(
            JobInfo.Builder(DELIVERY_JOB, ComponentName(app, DevicePushJobService::class.java))
                .setMinimumLatency(1_000L).setOverrideDeadline(10_000L)
                .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build())
    }

    fun onVisibilityChanged(visible: Boolean) {
        if (visible && loginObserver == null) {
            loginObserver = scope.launch {
                app.backgroundRemoteRuntime.agentConnection.collectLatest { synchronizeLogin();kick() }
            }
        }
        visibleJob?.cancel()
        visibleJob = if (visible) scope.launch {
            while (isActive) {
                try { withTimeout(45_000L) { runCycle() } }
                catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive() }
                catch (_: Exception) { issue.value = "DEVICE_CONNECTION_RECOVERY_PENDING" }
                delay(10_000L)
            }
        } else null
        kick()
    }

    fun close() {
        emergencyObserver.close()
        scope.cancel()
        smsObserver?.let { app.contentResolver.unregisterContentObserver(it) }
        smsObserver = null
        DevicePushSourcesRegistry.current?.clearNotificationObserver(notificationObserver)
        runtime?.onWorkAvailable = null
    }

    suspend fun runCycle(): Boolean = cycle.withLock {
        val local = runtime ?: return@withLock true
        val loggedIn = synchronizeLogin()
        local.maintain()
        if (!loggedIn) return@withLock true
        val sources = DevicePushSourcesRegistry.current
        val remote = transport ?: return@withLock true
        runDevicePushCycle(local, remote,
            captureActiveNotifications = { sources?.captureActiveNotifications() },
            captureSmsPage = { sources != null && captureSmsPage(local, sources, ::synchronizeLogin) })
    }

    companion object {
        const val PERIODIC_JOB = 1874510
        const val DELIVERY_JOB = 1874511
    }
}

/** 收件会话始终使用固定的中文消息格式，应用界面语言不影响推送。 */
internal fun loadPushMessageTemplates(context: Context) = PushMessageTemplates(
    notification = context.getString(UiR.string.push_message_notification),
    titledNotification = context.getString(UiR.string.push_message_notification_with_title),
    sms = context.getString(UiR.string.push_message_sms),
)

internal fun capturePushNotification(
    local: DevicePushRuntime,
    packageName: String,
    loginCurrent: () -> Boolean,
    read: () -> DevicePushNotification?,
): PushCaptureResult? {
    if (!loginCurrent()) return null
    val revision = local.collectionRevision(PushKind.NOTIFICATION, packageName) ?: return null
    val row = read() ?: return null
    if (!loginCurrent()) return null
    return local.onNotification(PushNotification(row.notificationKey, row.packageName, row.postedAtEpochMs,
        row.title, row.body, row.appLabel, row.channelId), expectedRevision = revision)
}

/** 每轮只读一页；采集和持久化回调都绑定本轮的安装决定。 */
internal fun captureSmsPage(local: DevicePushRuntime, sources: DevicePushSources, loginCurrent: () -> Boolean): Boolean {
    val revision = local.collectionRevision(PushKind.SMS) ?: return false
    val settings = local.snapshot().configuration
    val scope = settings.sms.scope
    val cursor = local.smsCursor()
    return sources.captureSms(DevicePushSmsQuery(
        fromEpochMs = (System.currentTimeMillis() - settings.retentionHours * 3_600_000L).coerceAtLeast(0),
        afterId = cursor?.providerId, afterEpochMs = cursor?.receivedAtEpochMs,
        senders = scope.senderAddresses.takeIf { scope.mode == SmsScopeMode.PHONE_NUMBERS }.orEmpty(),
        allSenders = scope.mode == SmsScopeMode.ALL,
        keywords = scope.keywords.takeIf { scope.mode == SmsScopeMode.KEYWORDS }.orEmpty(),
    ), isCurrent = { loginCurrent() && local.collectionRevision(PushKind.SMS) == revision &&
        local.snapshot().configuration.sms.scope == scope }, advanceSkippedCursor = { id, receivedAt ->
        local.advanceSmsCursor(PushSmsCursor(id, receivedAt), scope, revision)
    }, enqueueDurably = { row ->
        loginCurrent() && local.onSms(PushSms(row.providerId, row.receivedAtEpochMs, row.senderAddress, row.body, row.threadId,
            row.subscriptionId, row.matchedKeywords), expectedScope = scope, expectedRevision = revision)
            .status in setOf(PushCaptureStatus.ENQUEUED, PushCaptureStatus.DUPLICATE, PushCaptureStatus.TOO_LARGE)
    })
}

class DevicePushJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = java.util.concurrent.ConcurrentHashMap<Int, Job>()
    override fun onStartJob(parameters: JobParameters): Boolean {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var retry = false
            try {
                retry = withTimeout(120_000) {
                    (application as? OpenAndroidIntelligenceApplication)?.devicePush?.runCycle() == false
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                retry = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { retry = true }
            finally {
                val owned = currentCoroutineContext()[Job]
                if (owned != null && running.remove(parameters.jobId, owned)) jobFinished(parameters, retry)
            }
        }
        running[parameters.jobId] = job
        job.start()
        return true
    }
    override fun onStopJob(parameters: JobParameters): Boolean {
        running.remove(parameters.jobId)?.cancel()
        return true
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
