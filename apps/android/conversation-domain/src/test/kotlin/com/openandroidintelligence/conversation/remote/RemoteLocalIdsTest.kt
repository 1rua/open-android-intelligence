package com.openandroidintelligence.conversation.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteLocalIdsTest {
    @Test
    fun nativeIdRoundTripsWithItsOriginalPrefixAndUnicode() {
        // 原生 ID 的前缀、分隔符和 Unicode 都属于标识内容。
        val nativeId = "remote_会/🧪"
        val localId = "remote_cmVtb3RlX-S8mi_wn6eq"
        assertEquals(localId, RemoteLocalIds.encode(nativeId))
        assertEquals(nativeId, RemoteLocalIds.decode(localId))
    }

    @Test
    fun rejectsEmptyNativeIdAndUnpairedSurrogateWithStableErrors() {
        // 空标识和无法编码的标识各有固定的错误提示。
        assertInvalid("原生标识不能为空") { RemoteLocalIds.encode("") }
        assertInvalid("原生标识包含无效字符") { RemoteLocalIds.encode("坏\uD800标识") }
    }

    @Test
    fun rejectsInvalidUtf8WithStableError() {
        // wK8 是无效 UTF-8 字节 C0 AF 的规范 Base64URL 表示。
        assertInvalid("远端本地标识包含无效字符") { RemoteLocalIds.decode("remote_wK8") }
    }

    @Test
    fun rejectsMalformedAndNonCanonicalLocalIds() {
        // 错误前缀、空内容、非法字符、填充和非零尾位都不构成有效的本地标识。
        for (localId in listOf("YQ", "remote_", "remote_%", "remote_YQ==", "remote_YR")) {
            assertInvalid("远端本地标识无效") { RemoteLocalIds.decode(localId) }
        }
    }

    private fun assertInvalid(message: String, operation: () -> String) {
        val failure = assertThrows(IllegalArgumentException::class.java) { operation() }
        assertEquals(message, failure.message)
        assertNull(failure.cause)
    }
}
