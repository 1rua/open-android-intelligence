package com.openandroidintelligence.device.primitives

import com.openandroidintelligence.core.model.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.notifications.*
import com.openandroidintelligence.policy.*
import com.openandroidintelligence.sms.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DeviceReadPrimitivesTest {
    private val context = LocalGrantContext("verified.plugin", "account", "pairing", "request-id")

    @Test fun notification_readiness_distinguishes_os_permission_local_policy_and_listener_connection() {
        val (authority, collector) = notifications(granted = false)
        var permission = false
        var connected = false
        val primitive = NotificationsReadPrimitive({ collector },authority,listenerConnected={ connected },permissionGranted={ permission })
        assertEquals("NOTIFICATION_ACCESS_REQUIRED",primitive.availability())
        permission = true
        assertEquals("LOCAL_GRANT_REQUIRED",primitive.availability())
        authority.localController().apply(authority.snapshot().policy,2u,true)
        assertEquals("NOTIFICATION_LISTENER_UNAVAILABLE",primitive.availability())
        connected = true
        assertNull(primitive.availability())
        permission = false
        assertEquals("NOTIFICATION_ACCESS_REQUIRED",primitive.availability())
    }

    @Test
    fun registered_sms_provider_reads_with_query_filters_and_returns_content() = runBlocking {
        var requested: SmsInboxQuery? = null
        val primitive = SmsReadPrimitive(SmsInboxReader { query ->
            requested = query
            listOf(
                SmsInboxRow(41, "thread", "other", "balance", 1900, true, null),
                SmsInboxRow(40, "thread", "bank", "notice", 1800, true, null),
                SmsInboxRow(39, "thread", "bank", "balance", 999, true, null),
                SmsInboxRow(42, "thread", "bank", "balance is 100", 1700, true, null),
            )
        }) { true }
        KernelPrimitiveRegistry.register(primitive)
        try {
            val records = invoke(KernelPrimitiveRegistry.provider("kernel.sms.read")!!,
                """{"senders":["bank"],"query":"balance","receivedAfter":"1970-01-01T00:00:01Z","limit":1}""")
            assertEquals(setOf("bank"), requested!!.senders)
            assertEquals("balance", requested!!.textQuery)
            assertEquals(1000L, requested!!.history.fromEpochMs)
            assertEquals(1, requested!!.history.maxRecords)
            assertTrue(requested!!.includeBody)
            assertEquals("balance is 100", JsonFields.string(records.single(), "text"))
        } finally { KernelPrimitiveRegistry.unregister(primitive) }
    }

    @Test
    fun sms_permission_denial_never_queries_device_and_revocation_never_returns_content() = runBlocking {
        var queried = false
        var allowed = false
        val primitive = SmsReadPrimitive(SmsInboxReader {
            queried = true
            allowed = false
            listOf(SmsInboxRow(42, null, "bank", "secret", 1700, false, null))
        }) { allowed }
        assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive) } }
        assertFalse(queried)
        allowed = true
        assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive) } }
        assertTrue(queried)
    }

    @Test
    fun notification_grant_revision_may_advance_without_changing_capture_policy_revision() = runBlocking {
        val (authority, collector) = notifications(granted = false)
        // The settings port revision is the authorization revision (2), while the
        // collector still captures under policy revision 1. Reads must use the latter.
        authority.localController().apply(authority.snapshot().policy, 2u, true)
        collector.onPosted(raw())
        val records = invoke(NotificationsReadPrimitive({ collector }, authority) { true })
        assertEquals("secret", JsonFields.string(records.single(), "text"))
    }

    @Test
    fun provider_level_sms_permission_denial_is_reported_as_denied() {
        val primitive = SmsReadPrimitive(SmsInboxReader { throw SecurityException("AppOps denied") }) { true }
        assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive) } }
    }

    @Test
    fun notification_os_permission_and_local_policy_are_independent_required_gates() = runBlocking {
        val (authority, collector) = notifications()
        collector.onPosted(raw())
        var allowed = false
        var queried = false
        val primitive = NotificationsReadPrimitive({ queried = true; collector }, authority) { allowed }
        assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive) } }
        assertFalse(queried)
        allowed = true
        assertEquals(1, invoke(primitive).size)
        authority.localController().revoke(2u)
        assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive) } }
        Unit
    }

    @Test
    fun notification_read_intersects_requested_packages_before_capture() = runBlocking {
        val (authority, collector) = notifications()
        assertTrue(collector.onPosted(raw()))
        assertFalse(collector.onPosted(raw().copy(packageName = "com.chat", notificationKey = "chat")))
        val requested = mutableListOf<List<String>>()
        val recordingCollector = object : NotificationCollector by collector {
            override suspend fun captureOnDemand(request: OnDemandNotificationRead): NotificationCaptureResult {
                requested += request.packageIds
                return collector.captureOnDemand(request)
            }
        }
        val primitive = NotificationsReadPrimitive({ recordingCollector }, authority) { true }

        val record = invoke(primitive, """{"packageIds":["com.mail","com.chat"]}""").single()

        assertEquals(listOf(listOf("com.mail")), requested)
        assertEquals("com.mail", JsonFields.string(record, "packageName"))
        assertEquals("subject", JsonFields.string(record, "title"))
        assertEquals("secret", JsonFields.string(record, "text"))
    }

    @Test
    fun notification_read_with_no_matching_packages_never_opens_the_source() = runBlocking {
        val (authority, _) = notifications()
        val primitive = NotificationsReadPrimitive({ error("空交集不得访问通知采集源") }, authority) { true }

        assertTrue(invoke(primitive, """{"packageIds":["com.chat"]}""").isEmpty())
        val emptyPolicy = authority.snapshot().policy.copy(packageIds = emptyList(), policyRevision = 2u)
        authority.localController().apply(emptyPolicy, authorizationRevision = 2u, granted = true)
        assertTrue(invoke(primitive, """{"packageIds":["com.mail"]}""").isEmpty())
        assertTrue(invoke(primitive).isEmpty())
    }

    @Test
    fun notification_read_checks_system_and_local_grants_even_when_the_intersection_is_empty() {
        val (authority, _) = notifications(granted = false)
        var permission = false
        val primitive = NotificationsReadPrimitive({ error("拒绝时不得访问通知采集源") }, authority) { permission }
        val input = """{"packageIds":["com.chat"]}"""

        val osDenied = assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive, input) } }
        assertEquals("NOTIFICATION_ACCESS_REQUIRED", osDenied.primitive)
        permission = true
        val localDenied = assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive, input) } }
        assertEquals("LOCAL_GRANT_REQUIRED", localDenied.primitive)
    }

    @Test
    fun notification_metadata_policy_redacts_content_and_missing_listener_is_denied() = runBlocking {
        val (authority, collector) = notifications(fieldAccess = NotificationFieldAccess.METADATA)
        collector.onPosted(raw())
        val records = invoke(NotificationsReadPrimitive({ collector }, authority) { true })
        assertEquals(JsonValue.JNull, JsonFields.field(records.single(), "text"))
        assertThrows(CapabilityDenied::class.java) {
            runBlocking { invoke(NotificationsReadPrimitive({ null }, authority) { true }) }
        }
        Unit
    }

    @Test
    fun notification_os_revocation_during_capture_does_not_return_cached_content() = runBlocking {
        val (authority, collector) = notifications()
        collector.onPosted(raw())
        var allowed = true
        val revokingCollector = object : NotificationCollector by collector {
            override suspend fun captureOnDemand(request: OnDemandNotificationRead): NotificationCaptureResult {
                return collector.captureOnDemand(request).also { allowed = false }
            }
        }
        val primitive = NotificationsReadPrimitive({ revokingCollector }, authority) { allowed }
        assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive) } }
        Unit
    }

    @Test fun smsBodyQueryMatchesIgnoringCaseAndReturnsFullBody() = runBlocking {
        val primitive = SmsReadPrimitive(SmsInboxReader {
            listOf(SmsInboxRow(1, null, "BANK", "CODE apple", 100, false, null),
                SmsInboxRow(2, null, "BANK", "unrelated apple", 101, false, null),
                SmsInboxRow(3, null, "OTHER", "CODE apple", 102, false, null),
                SmsInboxRow(4, null, "BANK", "code pear", 103, false, null))
        }) { true }
        val records = invoke(primitive, """{"senders":["BANK"],"query":"cOdE"}""")
        assertEquals(listOf("1", "4"), records.map { JsonFields.string(it, "id") })
        assertEquals(listOf("CODE apple", "code pear"), records.map { JsonFields.string(it, "text") })
    }

    @Test fun smsEmptyFiltersReadAllAndExplicitSendersMatchExactly() = runBlocking {
        val primitive = SmsReadPrimitive(SmsInboxReader {
            listOf(SmsInboxRow(1, null, "BANK-ID", "first body", 100, false, null),
                SmsInboxRow(2, null, "bank-id", "second body", 101, false, null))
        }) { true }
        val all = invoke(primitive, """{"senders":[],"query":""}""")
        assertEquals(listOf("first body", "second body"), all.map { JsonFields.string(it, "text") })

        val selected = invoke(primitive, """{"senders":["BANK-ID"]}""").single()
        assertEquals("1", JsonFields.string(selected, "id"))
        assertEquals("first body", JsonFields.string(selected, "text"))
    }

    @Test fun smsReaderScanLimitIsAnExplicitFailureNotPartialContent() {
        val primitive = SmsReadPrimitive(SmsInboxReader { throw SmsQueryScanLimitExceeded() }) { true }
        val failure = assertThrows(CapabilityDenied::class.java) { runBlocking { invoke(primitive) } }
        assertEquals("SMS_QUERY_SCAN_LIMIT_EXCEEDED", failure.primitive)
    }

    private fun notifications(granted: Boolean = true, fieldAccess: NotificationFieldAccess = NotificationFieldAccess.CONTENT): Pair<PersistentNotificationPolicyAuthority, AndroidNotificationCollector> {
        val authority = PersistentNotificationPolicyAuthority(InMemoryNotificationPolicyPersistence(), fieldAccess)
        val policy = NotificationCollectionPolicyV1(NotificationRuleMode.ALLOWLIST, listOf("com.mail"), fieldAccess, 1u)
        authority.localController().apply(policy, 1u, granted)
        val collector = AndroidNotificationCollector(authority)
        collector.applyPolicyBlocking(policy)
        return authority to collector
    }

    private fun raw() = RawNotification("com.mail", "mail", "Mail", "subject", "secret", "channel", 1700)

    private suspend fun invoke(primitive: KernelPrimitiveProvider, input: String = "{}"): List<JsonValue.JObject> =
        JsonFields.objects(JsonFields.obj(Json.parse(primitive.invoke(context, input.encodeToByteArray()).decodeToString())), "records")
}
