package com.openandroidintelligence.mobile

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** 从三方宿主收到的普通文本块核对来源和原文，不依赖 Android 的正文过滤器。 */
internal fun assertMobileSource(blocks: JsonValue?, expectedId: String, original: String) {
    val block = requireNotNull(JsonFields.array(blocks)).items.single()
    val text = requireNotNull(JsonFields.string(JsonFields.obj(block), "text"))
    assertEquals(Json.of(mapOf("type" to "text", "text" to text)), block)
    assertTrue(text.startsWith("<device_context>"))
    val data = text.removePrefix("<device_context>").substringBefore("</device_context>")
    val source = requireNotNull(JsonFields.obj(Json.parse(data)))
    assertEquals("oai-android", JsonFields.string(source, "source"))
    assertEquals(expectedId, JsonFields.string(source, "deviceId"))
    assertTrue(!JsonFields.string(source, "deviceName").isNullOrBlank())
    assertEquals("\n\n$original", text.substringAfter("</device_context>"))
}
