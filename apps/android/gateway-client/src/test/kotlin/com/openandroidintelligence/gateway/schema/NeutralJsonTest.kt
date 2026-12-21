package com.openandroidintelligence.gateway.schema

import org.junit.Assert.*
import org.junit.Test

/** 中性 JSON与规范摘要仍独立于任何服务契约保持真实回归。 */
class NeutralJsonTest {
    @Test fun `排序和Unicode正文规范摘要稳定`() {
        val first = Json.parse("""{"z":2,"a":"中文","nested":{"b":false,"a":null}}""")
        val second = Json.parse("""{"nested":{"a":null,"b":false},"a":"中文","z":2}""")
        assertEquals(CanonicalJson.canonical(first), CanonicalJson.canonical(second))
        assertEquals(CanonicalJson.sha256(first), CanonicalJson.sha256(second))
        assertEquals("中文", JsonFields.string(JsonFields.obj(first), "a"))
    }
    @Test fun `畸形JSON不会被接受`() {
        for (text in listOf("{", "[1,]", "{\"value\":NaN}", "{\"value\":Infinity}")) assertTrue(runCatching { Json.parse(text) }.isFailure)
    }

    @Test
    fun unicodeEscapeRequiresFourHexDigits() {
        for (digits in listOf("", "1", "12", "123")) {
            val truncated = "\"\\u$digits"
            val failure = assertThrows(JsonError::class.java) { Json.parse(truncated) }
            assertEquals("Truncated unicode escape at offset 3", failure.message)
            assertThrows(JsonError::class.java) { Json.parse("$truncated\"") }
        }
        for (digits in listOf("00x0", "+001", "-001", "\uFF21001")) {
            assertThrows(JsonError::class.java) { Json.parse("\"\\u$digits\"") }
        }
        assertEquals(JsonValue.JString("aJ"), Json.parse("\"\\u0061\\u004a\""))
    }
}
