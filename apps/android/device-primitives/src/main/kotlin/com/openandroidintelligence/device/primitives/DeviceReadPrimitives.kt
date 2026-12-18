package com.openandroidintelligence.device.primitives

import com.openandroidintelligence.capability.SmsHistoryPolicy
import com.openandroidintelligence.core.model.NotificationCollector
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.notification.control.NotificationEmptyReadScope
import com.openandroidintelligence.notifications.*
import com.openandroidintelligence.policy.NotificationAuthoritySnapshot
import com.openandroidintelligence.policy.PersistentNotificationPolicyAuthority
import com.openandroidintelligence.sms.*
import java.time.Instant

/** The registered production providers, with Android adapters injected at the composition root. */
internal class SmsReadPrimitive(
    private val reader: SmsInboxReader,
    private val permissionGranted: () -> Boolean,
) : RecordReadPrimitive("kernel.sms.read") {
    override fun availability(): String? = if (permissionGranted()) null else "READ_SMS_REQUIRED"
    override suspend fun read(request: JsonValue.JObject, context: LocalGrantContext): List<Map<String, Any?>> {
        checkPermission()
        val textQuery = JsonFields.string(request, "query").orEmpty()
        val senders = JsonFields.strings(request, "senders").toSet()
        val history = SmsHistoryPolicy(receivedAfter(request), readLimit(request))
        val rows = try {
            reader.query(SmsInboxQuery(
                history = history,
                senders = senders,
                textQuery = textQuery,
                includeBody = true,
            ))
        } catch (failure: SecurityException) {
            throw CapabilityDenied("READ_SMS_REQUIRED").initCause(failure)
        } catch (failure: SmsQueryScanLimitExceeded) {
            throw CapabilityDenied("SMS_QUERY_SCAN_LIMIT_EXCEEDED").initCause(failure)
        }
        // 数据提供者若忽略了查询条件，则在交付前再次按本次请求筛选。
        val records = rows.filter {
            it.scopeMatched && it.messageAtEpochMs >= (history.fromEpochMs ?: 0L) &&
                (senders.isEmpty() || it.address in senders) &&
                (textQuery.isEmpty() || it.body.orEmpty().contains(textQuery, ignoreCase = true))
        }.take(history.maxRecords).map { mapOf("id" to it.providerId.toString(), "sender" to it.address,
            "text" to it.body, "timestamp" to it.messageAtEpochMs, "read" to it.read) }
        checkPermission()
        return records
    }

    private fun checkPermission() {
        if (!permissionGranted()) throw CapabilityDenied("READ_SMS_REQUIRED")
    }
}

internal class NotificationsReadPrimitive(
    private val collector: () -> NotificationCollector?,
    private val authority: PersistentNotificationPolicyAuthority,
    private val listenerConnected: () -> Boolean = { true },
    private val permissionGranted: () -> Boolean,
) : RecordReadPrimitive("kernel.notifications.read"), NotificationEmptyReadScope {
    override fun availability(): String? {
        if (!permissionGranted()) return "NOTIFICATION_ACCESS_REQUIRED"
        return localGrantFailure(authority.snapshot()) ?: if (listenerConnected()) null else "NOTIFICATION_LISTENER_UNAVAILABLE"
    }

    override fun hasAuthorizedEmptyScope(packageIds: List<String>): Boolean {
        if (!permissionGranted()) return false
        val snapshot = authority.snapshot()
        return localGrantFailure(snapshot) == null && snapshot.policy.packagesInReadScope(packageIds)?.isEmpty() == true
    }

    private fun localGrantFailure(snapshot: NotificationAuthoritySnapshot): String? = when {
        snapshot.corrupted -> "LOCAL_POLICY_CORRUPTED"
        !snapshot.granted -> "LOCAL_GRANT_REQUIRED"
        else -> null
    }

    override suspend fun read(request: JsonValue.JObject, context: LocalGrantContext): List<Map<String, Any?>> {
        checkPermission()
        val policy = authority.snapshot().policy
        val source = { if (listenerConnected()) collector() else null }
        val result = NotificationAgentQueryGateway(source, authority).query(NotificationAgentQueryRequest(
            operationId = context.correlationId, policyRevision = policy.policyRevision, limit = readLimit(request),
            filter = NotificationQueryFilter(
                packageIds = JsonFields.strings(request, "packageIds").distinct().sorted(),
                fieldAccess = policy.fieldAccess,
                receivedAfterEpochMs = receivedAfter(request),
                textQuery = JsonFields.string(request, "query").orEmpty(),
            ),
        ))
        checkPermission()
        result.failureReason?.let { throw CapabilityDenied(it) }
        return result.records.map { mapOf("id" to it.occurrenceId, "packageName" to it.metadata?.packageName,
            "title" to it.content?.title, "text" to it.content?.body, "timestamp" to it.metadata?.postedAtEpochMs) }
    }

    private fun checkPermission() {
        if (!permissionGranted()) throw CapabilityDenied("NOTIFICATION_ACCESS_REQUIRED")
    }
}

internal abstract class RecordReadPrimitive(final override val primitiveId: String) : KernelPrimitiveProvider {
    final override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray {
        val request = JsonFields.obj(Json.parse(input.decodeToString())) ?: error("SCHEMA_INVALID")
        return Json.canonical(Json.of(mapOf("records" to read(request, context)))).encodeToByteArray()
    }

    protected abstract suspend fun read(request: JsonValue.JObject, context: LocalGrantContext): List<Map<String, Any?>>

    protected fun readLimit(request: JsonValue.JObject): Int = (JsonFields.int(request, "limit") ?: 50)
        .also { require(it in 1..100) { "SCHEMA_INVALID" } }

    protected fun receivedAfter(request: JsonValue.JObject): Long? = JsonFields.string(request, "receivedAfter")
        ?.let { Instant.parse(it).toEpochMilli() }
}
