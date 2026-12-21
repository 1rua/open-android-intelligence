package com.openandroidintelligence.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DistributionVariantTest {

    @Test
    fun theChannelPolicyMatchesTheDeclaredVariant() {
        when (BuildConfig.FLAVOR) {
            "full" -> {
                assertTrue(BuildConfig.ALLOW_PHONE_CONTROL)
            }
            "play" -> {
                assertFalse(BuildConfig.ALLOW_PHONE_CONTROL)
            }
            else -> throw AssertionError("未知的分发变体: ${BuildConfig.FLAVOR}")
        }
    }
}
