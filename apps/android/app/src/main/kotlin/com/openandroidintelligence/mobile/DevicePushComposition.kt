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
import com.openandroidintelligence.mobile.push.*
import com.openandroidintelligence.capability.DevicePushSourcesRegistry
import com.openandroidintelligence.capability.DevicePushSources
import com.openandroidintelligence.capability.DevicePushNotificationObserver
import com.openandroidintelligence.capability.DevicePushNotification
import com.openandroidintelligence.capability.DevicePushSmsQuery
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.NativePushDeliveryPolicy
import com.openandroidintelligence.kernel.SmsScopeMode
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
        RemotePushTransport(it, app.backgroundRemoteRuntime.pushDirectory::withSession, identity::isCurrent)
    }
    private val recipientAuthorizer=runtime?.let(::RemotePushRecipientAuthorizer)
    private val emergencyObserver=com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.observeEmergencyStop {
        runtime?.revokeRemoteRecipients()
    }

    private fun synchronizeLogin(): Boolean {
        val account=runCatching { identity.active() }.getOrNull()
        synchronized(this) {
            if (observedAccount != account) {
                runtime?.onRemoteAccountChanged(account?.origin,account?.accountId,account?.epoch)
                observedAccount=account
            }
        }
        runtime?.invalidateRemoteRecipients(identity::isCurrent)
        return account != null
    }

    suspend fun authorizeDelivery(access: com.openandroidintelligence.control.remote.ControlAccessBinding,
        operation: com.openandroidintelligence.control.remote.ControlOperation.Delivery,
        requireConnection: () -> Unit,awaitingConfirmation: (Boolean) -> Unit,
        confirmLocally: suspend (String) -> Boolean) {
        check(synchronizeLogin()) { "PUSH_AUTHORIZATION_CHANGED" }
        val local=runtime ?: error("PUSH_RUNTIME_UNAVAILABLE")
        val target=local.remoteLedger.receipt(operation.deliveryId)?.endpoint?.remoteTarget ?: error("PUSH_DELIVERY_NOT_FOUND")
        fun current() {
            // 此检查会在runtime锁内调用，不能再取composition锁或同步登录状态。
            requireConnection()
            check(!app.kernel.isEmergencyStopped() && identity.accepts(access,target)) { "PUSH_AUTHORIZATION_CHANGED" }
            check(local.remoteLedger.remoteDeliveryEnabled(operation,access.principal)) { "PUSH_AUTHORIZATION_CHANGED" }
        }
        recipientAuthorizer?.authorize(access,operation,::current,awaitingConfirmation,confirmLocally)
            ?: error("PUSH_RUNTIME_UNAVAILABLE")
    }

    /** 读取与ACK是手机能力，仍受本机独立推送开关、范围、白名单、系统权限和急停控制。 */
    internal fun delivery(access: com.openandroidintelligence.control.remote.ControlAccessBinding,
        operation: com.openandroidintelligence.control.remote.ControlOperation.Delivery): DevicePushDeliveryResult {
        check(!app.kernel.isEmergencyStopped() && synchronizeLogin()) { "PUSH_AUTHORIZATION_CHANGED" }
        val local=runtime ?: error("PUSH_RUNTIME_UNAVAILABLE")
        val receipt=local.remoteLedger.receipt(operation.deliveryId) ?: error("PUSH_DELIVERY_NOT_FOUND")
        val target = receipt.endpoint.remoteTarget
        check(identity.accepts(access,target)) { "PUSH_ACCOUNT_BINDING_MISMATCH" }
        fun current() { check(!app.kernel.isEmergencyStopped() && identity.accepts(access,target)) { "PUSH_AUTHORIZATION_CHANGED" } }
        val policy = local.remoteLedger.remoteDeliveryPolicy(operation, access.principal)
        check(policy.enabled) { "PUSH_AUTHORIZATION_CHANGED" }
        val result=if (operation.acknowledge) {
            local.remoteLedger.acknowledgeRemoteDelivery(operation.deliveryId,operation.eventId,operation.payloadDigest,access.principal,::current)
            Json.of(mapOf("deliveryId" to operation.deliveryId,"eventId" to operation.eventId,
                "payloadDigest" to operation.payloadDigest,"state" to "consumed"))
        } else {
            val payload=local.remoteLedger.readRemoteDelivery(operation.deliveryId,operation.eventId,operation.payloadDigest,access.principal,::current)
            Json.of(mapOf("deliveryId" to operation.deliveryId,"eventId" to operation.eventId,
                "payloadDigest" to operation.payloadDigest,"state" to "accepted","payload" to Json.parse(payload)))
        }
        kick()
        current()
        local.remoteLedger.requireRemoteDeliveryContent(operation,access.principal,policy)
        return DevicePushDeliveryResult(result, policy)
    }

    internal fun requireDeliveryContent(access: com.openandroidintelligence.control.remote.ControlAccessBinding,
        operation: com.openandroidintelligence.control.remote.ControlOperation.Delivery, policy: NativePushDeliveryPolicy) {
        check(!app.kernel.isEmergencyStopped() && synchronizeLogin()) { "PUSH_AUTHORIZATION_CHANGED" }
        val local=runtime ?: error("PUSH_RUNTIME_UNAVAILABLE")
        val target=local.remoteLedger.receipt(operation.deliveryId)?.endpoint?.remoteTarget ?: error("PUSH_DELIVERY_NOT_FOUND")
        check(identity.accepts(access,target)) { "PUSH_ACCOUNT_BINDING_MISMATCH" }
        local.remoteLedger.requireRemoteDeliveryContent(operation,access.principal,policy)
    }

    fun deliveryPolicy(access: com.openandroidintelligence.control.remote.ControlAccessBinding,
        operation: com.openandroidintelligence.control.remote.ControlOperation.Delivery): NativePushDeliveryPolicy {
        val local=runtime ?: return NativePushDeliveryPolicy("unavailable", false)
        val target=local.remoteLedger.receipt(operation.deliveryId)?.endpoint?.remoteTarget
        if (target == null || !synchronizeLogin() || !identity.accepts(access,target)) {
            return NativePushDeliveryPolicy("unavailable", false)
        }
        return local.remoteLedger.remoteDeliveryPolicy(operation,access.principal)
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
        runtime?.onRevocationAvailable = {
            scope.launch {
                runCatching { runCycle() }.onFailure { issue.value = "PUSH_REVOCATION_DELIVERY_PENDING" }
            }
            kick()
        }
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
        runtime?.onRevocationAvailable = null
    }

    suspend fun runCycle(): Boolean = cycle.withLock {
        val local = runtime ?: return@withLock true
        val loggedIn = synchronizeLogin()
        local.maintain()
        if (!loggedIn) return@withLock true
        val sources = DevicePushSourcesRegistry.current
        if (local.isCollectionAllowed(PushKind.NOTIFICATION)) sources?.captureActiveNotifications()
        val moreSmsPages = if (sources != null && local.isCollectionAllowed(PushKind.SMS)) {
            captureSmsPage(local, sources, ::synchronizeLogin)
        } else false
        val remote = transport ?: return@withLock true
        runDevicePushCycle(local, remote, remote::revoke,
            captureActiveNotifications = {}, captureSmsPage = { false },
            onRevocationFailure = { failure ->
                android.util.Log.w("DevicePushComposition", "PUSH_REVOCATION_DELIVERY_PENDING:${failure.javaClass.simpleName}")
                issue.value = "PUSH_REVOCATION_DELIVERY_PENDING"
            })
        pushCycleComplete(local.maintain(), moreSmsPages)
    }

    companion object {
        const val PERIODIC_JOB = 1874510
        const val DELIVERY_JOB = 1874511
    }
}

/** 缓存响应用原取件决定复核；总开关重新开启也不能交付旧响应。 */
internal data class DevicePushDeliveryResult(val value: JsonValue, val policy: NativePushDeliveryPolicy)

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
            .status in setOf(PushCaptureStatus.ENQUEUED, PushCaptureStatus.DUPLICATE)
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
