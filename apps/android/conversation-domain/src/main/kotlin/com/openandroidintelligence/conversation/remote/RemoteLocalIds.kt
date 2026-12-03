package com.openandroidintelligence.conversation.remote

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64

/** 本地 ID 使用可逆的安全字母表编码，输入校验失败统一返回固定文案。 */
object RemoteLocalIds {
    fun encode(nativeId: String): String {
        require(nativeId.isNotEmpty()) { "原生标识不能为空" }
        @Suppress("SwallowedException")
        val encoded = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(nativeId))
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("原生标识包含无效字符")
        }
        val bytes = ByteArray(encoded.remaining()).also(encoded::get)
        return "remote_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun decode(localId: String): String {
        require(localId.startsWith("remote_")) { "远端本地标识无效" }
        @Suppress("SwallowedException")
        val bytes = try {
            Base64.getUrlDecoder().decode(localId.removePrefix("remote_"))
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("远端本地标识无效")
        }
        @Suppress("SwallowedException")
        val decoded = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("远端本地标识包含无效字符")
        }
        require(decoded.isNotEmpty() && encode(decoded) == localId) { "远端本地标识无效" }
        return decoded
    }
}
