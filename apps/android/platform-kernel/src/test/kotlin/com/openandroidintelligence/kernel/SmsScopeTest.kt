package com.openandroidintelligence.kernel

import org.junit.Assert.*
import org.junit.Test

class SmsScopeTest {
    @Test fun phoneNumbersMatchExactly() {
        val senders = setOf("BANK-ID", "+86 13800000000")
        assertTrue(SmsScopeMatcher.matches(SmsScopeMode.PHONE_NUMBERS, senders, emptySet(), "BANK-ID", null))
        assertFalse(SmsScopeMatcher.matches(SmsScopeMode.PHONE_NUMBERS, senders, emptySet(), "bank-id", null))
        assertFalse(SmsScopeMatcher.matches(SmsScopeMode.PHONE_NUMBERS, senders, emptySet(), "+8613800000000", null))
    }

    @Test fun literalKeywordsAreOrAndIgnoreCaseWithoutSqlWildcards() {
        val keywords = setOf("验证码", "CAFÉ", "%", "_", "'")
        for (body in listOf("验证码42", "café", "10%", "a_b", "o'neal"))
            assertTrue(body, SmsScopeMatcher.matches(SmsScopeMode.KEYWORDS, emptySet(), keywords, "other", body))
        assertFalse(SmsScopeMatcher.matches(SmsScopeMode.KEYWORDS, emptySet(), setOf("%", "_", "'"), "other", "ordinary text"))
        for (mode in listOf(SmsScopeMode.KEYWORDS, SmsScopeMode.PHONE_NUMBERS)) {
            assertFalse(SmsScopeMatcher.hasConditions(mode, emptySet(), emptySet()))
            assertFalse(SmsScopeMatcher.matches(mode, emptySet(), emptySet(), "sender", "body"))
        }
    }

}
