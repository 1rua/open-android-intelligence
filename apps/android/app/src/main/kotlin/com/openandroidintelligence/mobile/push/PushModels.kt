package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.kernel.SmsScopeMatcher
import com.openandroidintelligence.kernel.SmsScopeMode

/** 投递端点的相等性只取决于经过校验的路由身份。 */
data class PushEndpoint(
    val coreInstanceId: String,
    val accountScope: String,
    val endpointId: String,
    val generation: Long?,
    val remoteTarget: RemotePushTarget? = null,
) {
    init {
        listOf(coreInstanceId, accountScope, endpointId).forEach {
            require(it.isNotBlank() && it.length <= 256) { "PUSH_ENDPOINT_INVALID" }
        }
        require(if (remoteTarget == null) generation != null && generation > 0 else generation == null) { "PUSH_ENDPOINT_GENERATION_INVALID" }
        if (remoteTarget != null) require(coreInstanceId == remoteTarget.origin && accountScope == remoteTarget.accountId &&
            endpointId == remoteTarget.identity) {
            "PUSH_REMOTE_ENDPOINT_MISMATCH"
        }
    }
}

private fun Set<PushEndpoint>.requireOneSessionPerAgent() {
    val agents = mapNotNull { it.remoteTarget?.agentKey }
    require(agents.size == agents.toSet().size) { "PUSH_MULTIPLE_SESSIONS_PER_AGENT" }
}

data class NotificationPushScope(
    val packageIds: Set<String> = emptySet(),
    val keywords: Set<String> = emptySet(),
) {
    init {
        require(packageIds.all { it.isNotBlank() && it.length <= 256 })
        require(keywords.all(String::isNotBlank))
    }
    internal fun matches(packageId: String?, title: String?, body: String?): Boolean =
        packageId in packageIds && (keywords.isEmpty() || keywords.any { keyword ->
            title.orEmpty().contains(keyword, ignoreCase = true) || body.orEmpty().contains(keyword, ignoreCase = true)
        })

    internal fun frozen() = copy(packageIds = packageIds.toSet(), keywords = keywords.toSet())
}

data class SmsPushScope(
    val senderAddresses: Set<String> = emptySet(),
    val mode: SmsScopeMode = if (senderAddresses.isEmpty()) SmsScopeMode.ALL else SmsScopeMode.PHONE_NUMBERS,
    val keywords: Set<String> = emptySet(),
) {
    init {
        require(senderAddresses.validSmsPushFilters() && keywords.validSmsPushFilters())
    }
    internal fun matchedKeywordProof(sms: PushSms): Set<String> {
        if (mode != SmsScopeMode.KEYWORDS) return emptySet()
        return SmsScopeMatcher.matchingKeywords(sms.body, keywords) + sms.matchedKeywords.filter { matched ->
            keywords.any { it.equals(matched, ignoreCase = true) }
        }
    }

    internal fun frozen() = copy(senderAddresses = senderAddresses.toSet(), keywords = keywords.toSet())
}

private fun Set<String>.validSmsPushFilters() = size <= MAX_SMS_PUSH_FILTER_ENTRIES &&
    all { it.isNotBlank() && it.length <= MAX_SMS_PUSH_FILTER_ENTRY_LENGTH }

data class NotificationPushSettings(
    val enabled: Boolean = false,
    val scope: NotificationPushScope = NotificationPushScope(),
    val endpoints: Set<PushEndpoint> = emptySet(),
) {
    init {
        require(endpoints.size <= MAX_PUSH_ENDPOINTS)
        endpoints.requireOneSessionPerAgent()
    }
    internal fun frozen() = copy(scope = scope.frozen(), endpoints = endpoints.toSet())
}

data class SmsPushSettings(
    val enabled: Boolean = false,
    val scope: SmsPushScope = SmsPushScope(),
    val endpoints: Set<PushEndpoint> = emptySet(),
) {
    init {
        require(endpoints.size <= MAX_PUSH_ENDPOINTS)
        endpoints.requireOneSessionPerAgent()
    }
    internal fun frozen() = copy(scope = scope.frozen(), endpoints = endpoints.toSet())
}

/** Installation-owned settings. No pairing, account, or Core selects a storage partition. */
data class PushConfiguration(
    val notifications: NotificationPushSettings = NotificationPushSettings(),
    val sms: SmsPushSettings = SmsPushSettings(),
    val retentionHours: Int = 72,
    val maxEvents: Int = 1_000,
    val maxQueueBytes: Int = 4 * 1_024 * 1_024,
) {
    init {
        require(retentionHours in 1..168) { "PUSH_RETENTION_INVALID" }
        require(maxEvents in 1..4_096) { "PUSH_CAPACITY_INVALID" }
        require(maxQueueBytes in 4_096..8 * 1_024 * 1_024) { "PUSH_BYTE_CAPACITY_INVALID" }
    }
    internal fun frozen() = copy(notifications = notifications.frozen(), sms = sms.frozen())
}

enum class PushKind { NOTIFICATION, SMS }

/** 查询和事件回调绑定开始采集时的安装决定、登录与推送配置。 */
@ConsistentCopyVisibility
data class PushCollectionRevision internal constructor(val installation: Long, val login: Long, val configuration: Long)

/** 限定本轮可以打开系统数据源的类型和应用。 */
internal fun PushConfiguration.allowsCollection(kind: PushKind, packageName: String?, accountPermits: (PushEndpoint) -> Boolean): Boolean =
    endpointsFor(kind).any(accountPermits) && when (kind) {
        PushKind.NOTIFICATION -> notifications.scope.packageIds.let { packages ->
            if (packageName == null) packages.isNotEmpty() else packageName in packages
        }
        PushKind.SMS -> sms.scope.let { SmsScopeMatcher.hasConditions(it.mode, it.senderAddresses, it.keywords) }
    }

/** 已入队正文也必须满足当前目标类型的独立筛选。 */
internal fun PushConfiguration.permitsQueued(queued: QueuedPushEvent): Boolean {
    val payload = JsonFields.obj(Json.parse(queued.event.payloadJson)) ?: throw PushStateUnavailable()
    val record = JsonFields.obj(JsonFields.field(payload, "record")) ?: throw PushStateUnavailable()
    return when (queued.event.kind) {
        PushKind.NOTIFICATION -> notifications.let { settings ->
            settings.enabled && settings.scope.matches(
                JsonFields.string(record, "packageName"), JsonFields.string(record, "title"), JsonFields.string(record, "body"),
            )
        }
        PushKind.SMS -> sms.let { settings ->
            settings.enabled && SmsScopeMatcher.matches(settings.scope.mode, settings.scope.senderAddresses, settings.scope.keywords,
                JsonFields.string(record, "senderAddress"), JsonFields.string(record, "body"), queued.smsMatchedKeywords)
        }
    }
}

internal fun PushConfiguration.endpointsFor(kind: PushKind) = when (kind) {
    PushKind.NOTIFICATION -> if (notifications.enabled) notifications.endpoints else emptySet()
    PushKind.SMS -> if (sms.enabled) sms.endpoints else emptySet()
}

data class PushNotification(
    val notificationKey: String,
    val packageName: String,
    val postedAtEpochMs: Long,
    val title: String? = null,
    val body: String? = null,
    val appLabel: String? = null,
    val channelId: String? = null,
) {
    init {
        require(notificationKey.isNotBlank() && notificationKey.length <= 2_048)
        require(packageName.isNotBlank() && packageName.length <= 256)
        require(postedAtEpochMs >= 0)
    }
}

data class PushSms(
    val providerId: Long,
    val receivedAtEpochMs: Long,
    val senderAddress: String?,
    val body: String? = null,
    val threadId: String? = null,
    val subscriptionId: Int? = null,
    // Internal native-collector proof; never serialized into the delivered event payload.
    val matchedKeywords: Set<String> = emptySet(),
) {
    init { require(providerId > 0 && receivedAtEpochMs >= 0) }
}

/** Exact immutable bytes (canonical JSON) are replayed for this stable event ID. */
data class PushEvent(
    val eventId: String,
    val kind: PushKind,
    val capturedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val payloadJson: String,
)

data class PushDelivery(val event: PushEvent, val endpoint: PushEndpoint)

/** Exact cleanup batch: stable endpoint plus event IDs, never a route-wide revocation. */
data class PushRevocation(val endpoint: PushEndpoint, val eventIds: Set<String>) {
    init {
        require(eventIds.isNotEmpty() && eventIds.size <= MAX_PUSH_REVOCATION_BATCH) { "PUSH_REVOCATION_BATCH_INVALID" }
        require(eventIds.all { it.isNotBlank() && it.toByteArray().size <= 128 }) { "PUSH_REVOCATION_EVENT_INVALID" }
    }
    internal fun frozen() = copy(eventIds = eventIds.toSet())
}

enum class PushReceiptState { ACCEPTED, CONSUMED, MISSING, RETRY }

data class PushReceipt(
    val endpoint: PushEndpoint,
    val eventId: String,
    val deliveryId: String,
    val state: PushReceiptState,
)

/** Discovery never changes local consent. REVOKED needs positive, irreversible route evidence. */
enum class EndpointVerification { VALID, UNAVAILABLE, REVOKED }

internal fun PushEndpoint.replaces(previous: PushEndpoint): Boolean =
    coreInstanceId == previous.coreInstanceId && accountScope == previous.accountScope &&
        remoteTarget == null && previous.remoteTarget == null && endpointId == previous.endpointId &&
        generation != null && previous.generation != null && generation > previous.generation

/**
 * Authenticated Core adapter, implemented by the production composition root.
 * verifyEndpoint must validate the complete stable key against the CURRENT login/connection.
 * send/poll must call stillAuthorized immediately before EACH actual HTTP attempt, including
 * session refresh/replay. They must cooperate with coroutine cancellation.
 * CONSUMED means an authenticated receiver ACK, never HTTP 2xx acceptance.
 */
interface PushTransport {
    suspend fun verifyEndpoint(endpoint: PushEndpoint): EndpointVerification
    suspend fun send(delivery: PushDelivery, stillAuthorized: () -> Boolean): PushReceipt
    suspend fun poll(delivery: PushDelivery, deliveryId: String, stillAuthorized: () -> Boolean): PushReceipt
}

/** 反映本机访问决定。决策可变的来源同时报告安装策略的变更版本。 */
fun interface PushSystemAccess {
    fun isGranted(kind: PushKind): Boolean
    fun authorizationRevision(kind: PushKind): Long? = 0L.takeIf { isGranted(kind) }
}

data class PushSmsCursor(val providerId: Long, val receivedAtEpochMs: Long) : Comparable<PushSmsCursor> {
    init { require(providerId > 0 && receivedAtEpochMs >= 0) }
    override fun compareTo(other: PushSmsCursor) = compareValuesBy(this, other, PushSmsCursor::receivedAtEpochMs, PushSmsCursor::providerId)
}

interface PushClock {
    fun epochMs(): Long
    fun elapsedMs(): Long
}

object SystemPushClock : PushClock {
    override fun epochMs() = System.currentTimeMillis()
    override fun elapsedMs() = System.nanoTime() / 1_000_000
}

enum class PushCaptureStatus { ENQUEUED, DUPLICATE, DISABLED, LOGGED_OUT, OUT_OF_SCOPE, QUEUE_FULL, TOO_LARGE }
data class PushCaptureResult(val status: PushCaptureStatus, val eventId: String? = null)

data class PushSnapshot(
    val configuration: PushConfiguration,
    val revision: Long,
    val hasLoggedInAccount: Boolean,
    val queuedEvents: Int,
    val pendingDeliveries: Int,
    val encryptedPlaintextBytes: Int,
    val expiredEvents: Long,
    val revokedDeliveries: Long,
    val capacityRejections: Long,
    val pendingRevocations: Int = 0,
)

data class PushDeliveryResult(
    val attempted: Int,
    val accepted: Int,
    val acknowledged: Int,
    val pending: Int,
    val failures: Int,
    val paused: Boolean,
)

internal const val MAX_SMS_PUSH_FILTER_ENTRIES = 256
internal const val MAX_SMS_PUSH_FILTER_ENTRY_LENGTH = 256
internal const val MAX_PUSH_ENDPOINTS = 32
internal const val MAX_PUSH_RECIPIENTS = MAX_PUSH_ENDPOINTS * 2
internal const val MAX_PUSH_SEEN_EVENTS = 16_384
internal const val MAX_PUSH_EVENT_BYTES = 64 * 1_024
internal const val PUSH_HOUR_MS = 3_600_000L
internal const val MAX_PUSH_REVOCATION_BATCH = 128
internal const val MAX_PUSH_REVOCATION_ROUTES = 4_096
internal const val MAX_PUSH_REVOCATION_IDS = 131_072
internal const val MAX_PUSH_STATE_BYTES = 12 * 1_024 * 1_024

internal data class QueuedPushEvent(
    val event: PushEvent,
    val targets: Map<PushEndpoint, String?>,
    val retentionDeadlineEpochMs: Long = event.expiresAtEpochMs,
    // Only matched configured keywords, never an undisclosed SMS body.
    val smsMatchedKeywords: Set<String> = emptySet(),
)
internal data class PushStoredState(
    val installationId: String,
    val revision: Long = 0,
    val observedAtEpochMs: Long = 0,
    val configuration: PushConfiguration = PushConfiguration(),
    val events: List<QueuedPushEvent> = emptyList(),
    // ACK/revocation tombstones contain only a hash and deadline, no SMS/notification content.
    val seen: Map<String, Long> = emptyMap(),
    val expiredEvents: Long = 0,
    val revokedDeliveries: Long = 0,
    val capacityRejections: Long = 0,
    val smsCursor: PushSmsCursor? = null,
    // Retried independently of login, enabled capabilities, and the sensitive-content queue.
    val revocations: Map<PushEndpoint, Set<String>> = emptyMap(),
    val remoteReceipts: Map<String, RemotePushReceiptRecord> = emptyMap(),
    val remoteRecipients: Map<PushEndpoint,RemotePushRecipientBinding> = emptyMap(),
    val authorizationGeneration: Long = 0,
)

internal fun PushEndpoint.inScope(scope: Pair<String, String>?): Boolean =
    scope == null || (coreInstanceId == scope.first && accountScope == scope.second)

internal fun PushReceipt.matches(delivery: PushDelivery, pendingId: String?): Boolean =
    endpoint == delivery.endpoint && eventId == delivery.event.eventId && deliveryId.isNotBlank() &&
        deliveryId.toByteArray().size <= 512 && (pendingId == null || deliveryId == pendingId)
