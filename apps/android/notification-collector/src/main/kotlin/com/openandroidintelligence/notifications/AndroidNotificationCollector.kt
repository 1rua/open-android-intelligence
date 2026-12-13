package com.openandroidintelligence.notifications

import com.openandroidintelligence.core.model.NotificationAuthorization
import com.openandroidintelligence.core.model.NotificationCaptureResult
import com.openandroidintelligence.core.model.NotificationCaptureStatus
import com.openandroidintelligence.core.model.NotificationCollectionPolicyV1
import com.openandroidintelligence.core.model.NotificationContent
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.core.model.NotificationMetadata
import com.openandroidintelligence.core.model.NotificationRecordV1
import com.openandroidintelligence.core.model.NotificationRuleMode
import com.openandroidintelligence.core.model.NotificationLoss
import com.openandroidintelligence.core.model.NotificationCollector
import com.openandroidintelligence.core.model.OnDemandNotificationRead
import com.openandroidintelligence.policy.NotificationPolicyEvaluator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow

typealias PolicyRevisionRace = com.openandroidintelligence.core.model.PolicyRevisionRace

/** Data extracted from a platform callback before any policy-bound record exists. */
data class RawNotification(
    val packageName: String,
    val notificationKey: String,
    val appLabel: String?,
    val title: String?,
    val body: String?,
    val channelId: String?,
    val postedAtEpochMs: Long,
) {
    init {
        require(packageName.isNotBlank()) { "package name must not be blank" }
        require(notificationKey.isNotBlank()) { "notification key must not be blank" }
    }
}

private data class AcceptedNotification(
    val raw: RawNotification,
    val recordRevision: ULong,
    val cursor: ULong,
)

/**
 * Policy-first collector.  A callback that fails either local package
 * matching or Task-6 authorization is dropped before it reaches the active
 * map, the auto-send flow, or an outbox consumer.
 */
class AndroidNotificationCollector(
    authorization: NotificationAuthorization = NotificationAuthorization { _, _, _ ->
        com.openandroidintelligence.core.model.AuthorizationDecision.deny("NO_AUTHORIZATION")
    },
    private val sourceEpoch: ULong = 1uL,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
) : NotificationCollector {
    private val evaluator = NotificationPolicyEvaluator(authorization)
    private val lock = Any()
    private val active = LinkedHashMap<String, AcceptedNotification>()
    private val revisions = HashMap<String, ULong>()
    private var cursor: ULong = 0uL
    private val autoSend = MutableSharedFlow<NotificationCaptureResult>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override suspend fun applyPolicy(policy: NotificationCollectionPolicyV1) = applyPolicyBlocking(policy)

    fun applyPolicyBlocking(policy: NotificationCollectionPolicyV1) {
        synchronized(lock) {
            evaluator.apply(policy)
            // Revocation immediately removes records; they cannot be surfaced
            // by a later on-demand call after the revision changes.
            active.entries.removeIf { !evaluator.evaluate(it.value.raw.packageName).accepted }
            if (policy.fieldAccess == NotificationFieldAccess.METADATA) {
                active.replaceAll { _, accepted ->
                    accepted.copy(raw = accepted.raw.copy(title = null, body = null))
                }
            }
        }
    }

    override suspend fun captureOnDemand(request: OnDemandNotificationRead): NotificationCaptureResult =
        captureOnDemandBlocking(request)

    fun captureOnDemandBlocking(request: OnDemandNotificationRead): NotificationCaptureResult = synchronized(lock) {
        val policy = evaluator.policy
        if (request.policyRevision != policy.policyRevision) {
            throw PolicyRevisionRace(
                "request revision ${request.policyRevision} does not match ${policy.policyRevision}",
            )
        }
        val receivedAfter = request.receivedAfterEpochMs
        val records = active.values.asSequence()
            .filter { request.packageIds.isEmpty() || it.raw.packageName in request.packageIds }
            .filter { receivedAfter == null || it.raw.postedAtEpochMs >= receivedAfter }
            .sortedByDescending { it.raw.postedAtEpochMs }
            .mapNotNull { accepted ->
                val decision = evaluator.evaluate(accepted.raw.packageName)
                if (!decision.accepted) return@mapNotNull null
                toUpsert(accepted, policy, decision.fieldAccess!!)
            }
            .filter { request.textQuery.isEmpty() || it.content?.title.orEmpty().contains(request.textQuery, true) ||
                it.content?.body.orEmpty().contains(request.textQuery, true) }
            .take(request.limit)
            .toList()
        NotificationCaptureResult(
            records = records,
            status = NotificationCaptureStatus.COMPLETE,
            policyRevision = policy.policyRevision,
        )
    }

    override fun observeAutoSend(): Flow<NotificationCaptureResult> = autoSend

    /** Refresh an OS snapshot without retaining notifications removed while disconnected. */
    fun reconcileActive(notifications: List<RawNotification>) = synchronized(lock) {
        val keys = notifications.mapTo(HashSet()) { it.notificationKey }
        active.keys.toList().filter { it !in keys }.forEach(::onRemoved)
        notifications.forEach { notification ->
            val previous = active[notification.notificationKey]?.raw
            // Metadata-only storage cannot be compared with raw title/body fields.
            val comparable = if (evaluator.policy.fieldAccess == NotificationFieldAccess.METADATA) {
                notification.copy(title = null, body = null)
            } else notification
            if (previous != comparable) onPosted(notification)
        }
    }

    /** Disconnect/revocation must not leave an accessible stale snapshot. */
    fun clearActive() = synchronized(lock) { active.clear() }

    internal fun collectsAnyPackage(): Boolean = evaluator.policy.let { policy ->
        policy.mode == NotificationRuleMode.DENYLIST || policy.packageIds.isNotEmpty()
    }

    internal fun acceptedFieldAccess(packageName: String): NotificationFieldAccess? = evaluator.evaluate(packageName).fieldAccess

    /** Feed a NotificationListenerService callback through the policy gate. */
    fun onPosted(notification: RawNotification): Boolean = synchronized(lock) {
        val decision = evaluator.evaluate(notification.packageName)
        if (!decision.accepted) {
            // Do not retain even a previously accepted key after revocation.
            active.remove(notification.notificationKey)
            return@synchronized false
        }
        cursor += 1uL
        val nextRevision = (revisions[notification.notificationKey] ?: 0uL) + 1uL
        revisions[notification.notificationKey] = nextRevision
        // Metadata policy strips title/body before anything is retained in the
        // active map; a policy decision is therefore also a memory boundary.
        val normalized = if (decision.fieldAccess == NotificationFieldAccess.METADATA) {
            notification.copy(title = null, body = null)
        } else {
            notification
        }
        val accepted = AcceptedNotification(normalized, nextRevision, cursor)
        active[notification.notificationKey] = accepted
        val record = toUpsert(accepted, evaluator.policy, decision.fieldAccess!!)
        autoSend.tryEmit(NotificationCaptureResult(listOf(record), policyRevision = evaluator.policy.policyRevision))
        true
    }

    /** Emit a tombstone only for a key that was previously policy-accepted. */
    fun onRemoved(notificationKey: String): Boolean = synchronized(lock) {
        val accepted = active[notificationKey] ?: return@synchronized false
        // Authorization can be revoked independently of a callback; re-check
        // before exposing even metadata in the deletion tombstone.
        if (!evaluator.evaluate(accepted.raw.packageName).accepted) {
            active.remove(notificationKey)
            return@synchronized false
        }
        active.remove(notificationKey)
        cursor += 1uL
        val policy = evaluator.policy
        val tombstoneRevision = accepted.recordRevision + 1uL
        revisions[notificationKey] = tombstoneRevision
        val tombstone = NotificationRecordV1.DeleteTombstone(
            sourceEpoch = sourceEpoch,
            occurrenceId = "$notificationKey:${accepted.recordRevision}:delete",
            recordKey = notificationKey,
            recordRevision = tombstoneRevision,
            cursor = cursor,
            capturedAtEpochMs = nowEpochMs(),
            captureRevision = policy.policyRevision,
            metadata = metadata(accepted.raw),
        )
        autoSend.tryEmit(NotificationCaptureResult(listOf(tombstone), policyRevision = policy.policyRevision))
        true
    }

    /** Loss is explicit and never disguised as an empty successful result. */
    fun onQueueLoss(fromCursor: ULong, toCursor: ULong, reason: String): NotificationRecordV1.LossMarker = synchronized(lock) {
        cursor = maxOf(cursor, toCursor)
        val policy = evaluator.policy
        NotificationRecordV1.LossMarker(
            sourceEpoch = sourceEpoch,
            occurrenceId = "loss:$fromCursor:$toCursor",
            recordKey = "loss:$fromCursor:$toCursor",
            recordRevision = toCursor,
            cursor = toCursor,
            capturedAtEpochMs = nowEpochMs(),
            captureRevision = policy.policyRevision,
            loss = NotificationLoss(fromCursor, toCursor, reason),
        ).also {
            // An empty allowlist denies even loss telemetry; otherwise a loss
            // marker would bypass the same default-deny send boundary.
            val allowLoss = active.values.any { evaluator.evaluate(it.raw.packageName).accepted }
            if (allowLoss) {
                autoSend.tryEmit(NotificationCaptureResult(listOf(it), policyRevision = policy.policyRevision))
            }
        }
    }

    private fun toUpsert(
        accepted: AcceptedNotification,
        policy: NotificationCollectionPolicyV1,
        fieldAccess: NotificationFieldAccess,
    ): NotificationRecordV1.Upsert = NotificationRecordV1.Upsert(
        sourceEpoch = sourceEpoch,
        occurrenceId = "${accepted.raw.notificationKey}:${accepted.recordRevision}",
        recordKey = accepted.raw.notificationKey,
        recordRevision = accepted.recordRevision,
        cursor = accepted.cursor,
        capturedAtEpochMs = nowEpochMs(),
        captureRevision = policy.policyRevision,
        metadata = metadata(accepted.raw),
        content = if (fieldAccess == NotificationFieldAccess.CONTENT) {
            NotificationContent(accepted.raw.title, accepted.raw.body)
        } else {
            null
        },
    )

    private fun metadata(raw: RawNotification): NotificationMetadata = NotificationMetadata(
        packageName = raw.packageName,
        appLabel = raw.appLabel,
        channelId = raw.channelId,
        postedAtEpochMs = raw.postedAtEpochMs,
    )
}

/** Android adapter kept thin so the policy/normalizer remains JVM-testable. */
class OpenAndroidIntelligenceNotificationListenerService : android.service.notification.NotificationListenerService() {
    private var collector: AndroidNotificationCollector? = null
    private var runtime: NotificationRuntime? = null
    private var preinstalledCollector: AndroidNotificationCollector? = null
    private var session: NotificationListenerSession? = null
    @Volatile private var listenerConnected = false

    override fun onCreate() {
        super.onCreate()
        val created = NotificationRuntimeFactoryRegistry.create()
        runtime = created
        preinstalledCollector?.let(created::replaceCollector)
        collector = created.currentCollector()
        runtime?.start()
        installSession()
    }

    fun installCollector(value: AndroidNotificationCollector) {
        preinstalledCollector = value
        runtime?.replaceCollector(value)
        collector = value
        installSession()
    }

    private fun installSession() {
        session?.disconnect()
        session = collector?.let { value ->
            NotificationListenerSession(value) {
                activeNotifications?.map { it.toPassiveNotification() }
            }
        }
        if (listenerConnected) {
            session?.connect()
            NotificationRuntimeFactoryRegistry.activeSession = session
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerConnected = true
        session?.connect()
        NotificationRuntimeFactoryRegistry.activeSession = session
        session?.refresh()
        NotificationPushSource.connected(this) snapshot@{ post ->
            if (!listenerConnected) return@snapshot
            val notifications = activeNotifications ?: return@snapshot
            notifications.forEach { notification ->
                post(notification.packageName) { notification.toPushNotification() }
            }
        }
        NotificationPushSource.captureActive()
    }

    override fun onListenerDisconnected() {
        listenerConnected = false
        NotificationPushSource.disconnected(this)
        if (NotificationRuntimeFactoryRegistry.activeSession === session) NotificationRuntimeFactoryRegistry.activeSession = null
        session?.disconnect()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        NotificationPushSource.disconnected(this)
        if (NotificationRuntimeFactoryRegistry.activeSession === session) NotificationRuntimeFactoryRegistry.activeSession = null
        session?.disconnect()
        session = null
        listenerConnected = false
        runtime?.stop()
        runtime = null
        collector = null
        preinstalledCollector = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification) {
        NotificationPushSource.posted(sbn.packageName) { sbn.toPushNotification() }
        session?.posted(sbn.toPassiveNotification())
    }

    /** 仅在推送范围校验后查询应用名，可见性变化或卸载时保留系统提供的包名。 */
    private fun android.service.notification.StatusBarNotification.toPushNotification(): RawNotification {
        val label = try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString().ifBlank { packageName }
        } catch (failure: android.content.pm.PackageManager.NameNotFoundException) {
            fallbackPackage(packageName, failure)
        } catch (failure: android.content.res.Resources.NotFoundException) {
            fallbackPackage(packageName, failure)
        } catch (failure: SecurityException) {
            fallbackPackage(packageName, failure)
        }
        return toRawNotification().copy(appLabel = label)
    }

    private fun fallbackPackage(source: String, failure: Exception): String {
        java.util.logging.Logger.getLogger("NotificationPushSource").fine("PUSH_LABEL_UNAVAILABLE:${failure.javaClass.simpleName}")
        return source
    }

    private fun android.service.notification.StatusBarNotification.toPassiveNotification(): PassiveNotification =
        PassiveNotification(packageName) { includeContent -> toRawNotification(includeContent) }

    private fun android.service.notification.StatusBarNotification.toRawNotification(includeContent: Boolean = true): RawNotification {
        val extras = if (includeContent) notification.extras else null
        return RawNotification(
            packageName = packageName,
            notificationKey = key,
            appLabel = null,
            title = extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString(),
            body = readableNotificationBody(notification, includeContent),
            channelId = notification.channelId,
            postedAtEpochMs = postTime,
        )
    }

    override fun onNotificationRemoved(sbn: android.service.notification.StatusBarNotification) {
        session?.removed(sbn.key)
    }
}

/** Prefer the complete Android-provided expanded text; never synthesize unavailable content. */
internal fun readableNotificationBody(notification: android.app.Notification, includeContent: Boolean): String? {
    if (!includeContent) return null
    val extras = notification.extras ?: return null
    return (extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)
        ?: extras.getCharSequence(android.app.Notification.EXTRA_TEXT))?.toString()
}
