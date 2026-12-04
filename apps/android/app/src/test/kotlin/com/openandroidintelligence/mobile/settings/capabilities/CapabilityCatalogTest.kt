package com.openandroidintelligence.mobile.settings.capabilities

import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.SMS_PLUGIN_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityCatalogTest {
    @Test fun `四个页面只关联各自的官方操作`() {
        assertEquals(listOf("screen", "sms", "notification", "call"), BuiltInDeviceCapability.entries.map { it.routeKey })
        assertEquals(listOf(3, 2, 1, 1), BuiltInDeviceCapability.entries.map { it.operations.size })
        assertEquals(BuiltInDeviceCapability.SMS, builtInPage(SMS_PLUGIN_ID, "$SMS_PLUGIN_ID.send@1.0.0"))
        assertNull(builtInPage("org.example.other", "$SMS_PLUGIN_ID.query"))
        assertNull(builtInPage(SMS_PLUGIN_ID, "$SMS_PLUGIN_ID.schedule"))
        assertTrue(isBuiltInPlugin(SMS_PLUGIN_ID))
        assertFalse(isBuiltInPlugin("org.example.other"))
    }
}
