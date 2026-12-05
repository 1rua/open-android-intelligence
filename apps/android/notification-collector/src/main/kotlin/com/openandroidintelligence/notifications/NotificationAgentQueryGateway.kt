package com.openandroidintelligence.notifications

import com.openandroidintelligence.core.model.NotificationCaptureResult
import com.openandroidintelligence.core.model.NotificationCaptureStatus
import com.openandroidintelligence.core.model.NotificationCollector
import com.openandroidintelligence.core.model.NotificationCollectionPolicyV1
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.core.model.NotificationRecordV1
import com.openandroidintelligence.core.model.OnDemandNotificationRead
import com.openandroidintelligence.core.model.NotificationRuleMode
import com.openandroidintelligence.core.model.compareNotificationPackageIds
import com.openandroidintelligence.policy.NotificationAuthoritySnapshot
import com.openandroidintelligence.policy.PersistentNotificationPolicyAuthority
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class NotificationQueryFilter(
    val packageIds: List<String> = emptyList(),
    val fieldAccess: NotificationFieldAccess = NotificationFieldAccess.METADATA,
    val receivedAfterEpochMs: Long? = null,
    val textQuery: String = "",
) {
    init {
        if (packageIds.any { !PACKAGE_NAME.matches(it) }) {
            throw NotificationQueryRejected("PACKAGE_ID_INVALID")
        }
        if (packageIds.size != packageIds.toSet().size) {
            throw NotificationQueryRejected("PACKAGE_IDS_DUPLICATE")
        }
        if (packageIds.zipWithNext().any { (left, right) -> compareNotificationPackageIds(left, right) >= 0 }) {
            throw NotificationQueryRejected("PACKAGE_IDS_UNSORTED")
        }
    }

    private companion object {
        val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
    }
}

data class NotificationAgentQueryRequest(
    val operationId: String,
    val policyRevision: ULong,
    val limit: Int,
    val filter: NotificationQueryFilter = NotificationQueryFilter(),
) {
    init {
        if (operationId.isBlank()) throw NotificationQueryRejected("OPERATION_ID_INVALID")
        if (limit !in 1..100) throw NotificationQueryRejected("LIMIT_INVALID")
    }
}

class NotificationQueryRejected(val code: String) : IllegalArgumentException(code)

class NotificationAgentQueryGateway(
    private val collector: () -> NotificationCollector?,
    private val authority: PersistentNotificationPolicyAuthority,
) {
    constructor(collector: NotificationCollector, authority: PersistentNotificationPolicyAuthority) :
        this({ collector }, authority)

    private val operationLock = Mutex()
    private val completedOperations = mutableMapOf<String, CachedOperation>()

    suspend fun query(request: NotificationAgentQueryRequest): NotificationCaptureResult = operationLock.withLock {
        val snapshot = authority.snapshot()
        val cached = completedOperations[request.operationId]
        if (cached != null && cached.request != request) {
            throw NotificationQueryRejected("OPERATION_IDENTITY_MISMATCH")
        }

        // 本机授权先于应用筛选和采集，采集后仍需复核授权版本。
        authorizationFailure(request, snapshot)?.let { reason ->
            return@withLock remember(request, snapshot, failed(reason, snapshot.policy.policyRevision))
        }

        if (cached != null) {
            if (cached.authorizationRevision != snapshot.authorizationRevision) {
                return@withLock remember(request, snapshot, failed("AUTHORIZATION_REVISION_STALE", snapshot.policy.policyRevision))
            }
            return@withLock cached.result
        }

        val captured = captureWithinScope(request, snapshot)
        val current = authority.snapshot()
        val currentFailure = authorizationFailure(request, current)
        val result = when {
            currentFailure != null -> failed(currentFailure, current.policy.policyRevision)
            current.authorizationRevision != snapshot.authorizationRevision -> failed(
                "AUTHORIZATION_REVISION_STALE",
                current.policy.policyRevision,
            )
            else -> filterCaptured(request, current, captured)
        }
        remember(request, current, result)
    }

    private suspend fun captureWithinScope(
        request: NotificationAgentQueryRequest,
        snapshot: NotificationAuthoritySnapshot,
    ): NotificationCaptureResult {
        val filter = request.filter
        val packages = snapshot.policy.packagesInReadScope(filter.packageIds)
        // 采集器会把空包列表视作无请求级筛选。空交集必须直接完成。
        if (packages?.isEmpty() == true) {
            return NotificationCaptureResult(emptyList(), policyRevision = request.policyRevision)
        }
        val source = collector() ?: return failed("NOTIFICATION_LISTENER_UNAVAILABLE", request.policyRevision)
        return source.captureOnDemand(
            OnDemandNotificationRead(
                request.operationId, request.policyRevision, request.limit,
                packages.orEmpty(), filter.receivedAfterEpochMs, filter.textQuery,
            ),
        )
    }

    private fun remember(
        request: NotificationAgentQueryRequest,
        snapshot: NotificationAuthoritySnapshot,
        result: NotificationCaptureResult,
    ): NotificationCaptureResult {
        completedOperations[request.operationId] = CachedOperation(request, result, snapshot.authorizationRevision)
        return result
    }

    private fun authorizationFailure(
        request: NotificationAgentQueryRequest,
        snapshot: NotificationAuthoritySnapshot,
    ): String? {
        return when {
            request.policyRevision != snapshot.policy.policyRevision -> "AUTHORIZATION_REVISION_STALE"
            snapshot.corrupted -> "LOCAL_POLICY_CORRUPTED"
            !snapshot.granted -> "LOCAL_GRANT_REQUIRED"
            request.filter.fieldAccess == NotificationFieldAccess.CONTENT &&
                snapshot.policy.fieldAccess != NotificationFieldAccess.CONTENT -> "FIELD_ACCESS_NOT_GRANTED"
            else -> null
        }
    }

    private fun filterCaptured(
        request: NotificationAgentQueryRequest,
        snapshot: NotificationAuthoritySnapshot,
        captured: NotificationCaptureResult,
    ): NotificationCaptureResult {
        val filter = request.filter
        return captured.copy(records = captured.records.asSequence()
            .filter { record ->
                val id = record.metadata?.packageName
                if (id == null) filter.packageIds.isEmpty()
                else snapshot.policy.permitsPackage(id) && (filter.packageIds.isEmpty() || id in filter.packageIds)
            }
            .map { record ->
                if (record is NotificationRecordV1.Upsert && filter.fieldAccess == NotificationFieldAccess.METADATA) {
                    record.copy(content = null)
                } else record
            }
            .filter { record -> matchesRequestContent(record, filter) }
            .take(request.limit).toList())
    }

    private fun matchesRequestContent(record: NotificationRecordV1, filter: NotificationQueryFilter): Boolean {
        val after = filter.receivedAfterEpochMs
        val query = filter.textQuery
        return (after == null || (record.metadata?.postedAtEpochMs ?: Long.MIN_VALUE) >= after) &&
            (query.isEmpty() || record.content?.title.orEmpty().contains(query, true) ||
                record.content?.body.orEmpty().contains(query, true))
    }

    private fun failed(reason: String, revision: ULong): NotificationCaptureResult = NotificationCaptureResult(
        records = emptyList(),
        status = NotificationCaptureStatus.FAILED,
        failureReason = reason,
        policyRevision = revision,
    )

    private data class CachedOperation(
        val request: NotificationAgentQueryRequest,
        val result: NotificationCaptureResult,
        val authorizationRevision: ULong,
    )
}

/** 空列表表示没有可读应用，null 表示沿用排除名单且无额外包名筛选。 */
fun NotificationCollectionPolicyV1.packagesInReadScope(requested: List<String>): List<String>? = when {
    requested.isNotEmpty() -> requested.filter(::permitsPackage)
    mode == NotificationRuleMode.ALLOWLIST -> packageIds
    else -> null
}

private fun NotificationCollectionPolicyV1.permitsPackage(packageName: String): Boolean = when (mode) {
    NotificationRuleMode.ALLOWLIST -> packageName in packageIds
    NotificationRuleMode.DENYLIST -> packageName !in packageIds
}
