package com.openandroidintelligence.capability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SmsCapabilityContractsTest {
    @Test
    fun sms_metadata_accepts_long_max_provider_id_and_rejects_the_next_u64_value() {
        SmsMetadata(
            recordId = "sms:${Long.MAX_VALUE}",
            senderAddress = null,
            threadId = null,
            messageAtEpochMs = 0,
            observedAtEpochMs = 0,
            read = false,
            subscriptionId = null,
        )

        assertThrows(IllegalArgumentException::class.java) {
            SmsMetadata(
                recordId = "sms:9223372036854775808",
                senderAddress = null,
                threadId = null,
                messageAtEpochMs = 0,
                observedAtEpochMs = 0,
                read = false,
                subscriptionId = null,
            )
        }
    }

    @Test
    fun sms_history_policy_rejects_negative_start_zero_limit_and_over_limit() {
        assertThrows(IllegalArgumentException::class.java) { SmsHistoryPolicy(fromEpochMs = -1, maxRecords = 1) }
        assertThrows(IllegalArgumentException::class.java) { SmsHistoryPolicy(fromEpochMs = null, maxRecords = 0) }
        assertThrows(IllegalArgumentException::class.java) { SmsHistoryPolicy(fromEpochMs = null, maxRecords = 10_001) }
    }

    @Test
    fun sms_send_native_request_accepts_only_concrete_subscriptions() {
        assertEquals(0, SmsSendRequest(0, "+15550001", "测试").subscriptionId)
        assertThrows(IllegalArgumentException::class.java) { SmsSendRequest(-1, "+15550001", "测试") }
        assertThrows(IllegalArgumentException::class.java) { SmsSendRequest(Int.MAX_VALUE, "+15550001", "测试") }
    }

    @Test
    fun sms_metadata_rejects_negative_message_or_observed_time() {
        assertThrows(IllegalArgumentException::class.java) {
            SmsMetadata("record", senderAddress = null, threadId = null, messageAtEpochMs = -1, observedAtEpochMs = 0, read = false, subscriptionId = null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SmsMetadata("record", senderAddress = null, threadId = null, messageAtEpochMs = 0, observedAtEpochMs = -1, read = false, subscriptionId = null)
        }
    }
}
