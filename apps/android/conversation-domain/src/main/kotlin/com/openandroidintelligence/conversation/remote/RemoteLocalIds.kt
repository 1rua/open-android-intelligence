package com.openandroidintelligence.conversation.remote

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.logging.Logger

/** 本地 ID 使用可逆的安全字母表编码，输入校验失败统一返回固定文案。 */
object RemoteLocalIds {
    private val diagnostics = Logger.getLogger(RemoteLocalIds::class.java.name)

    fun encode(nativeId: String): String {
        // 拒绝空的原生标识。
        require(nativeId.isNotEmpty()) { "原生标识不能为空" }
        val encoded = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(nativeId))
        } catch (failure: CharacterCodingException) {
            // 原生标识包含无法编码的字符。
            throw invalidId("原生标识包含无效字符", failure)
        }
        val bytes = ByteArray(encoded.remaining()).also(encoded::get)
        return "remote_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun decode(localId: String): String {
        // 本地标识必须使用远端前缀。
        require(localId.startsWith("remote_")) { "远端本地标识无效" }
        val bytes = try {
            Base64.getUrlDecoder().decode(localId.removePrefix("remote_"))
        } catch (failure: IllegalArgumentException) {
            // 标识内容须使用 Base64URL 编码。
            throw invalidId("远端本地标识无效", failure)
        }
        val decoded = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (failure: CharacterCodingException) {
            // 标识解出的字节不符合 UTF-8。
            throw invalidId("远端本地标识包含无效字符", failure)
        }
        // 空标识和非规范编码也使用相同的格式错误。
        require(decoded.isNotEmpty() && encode(decoded) == localId) { "远端本地标识无效" }
        return decoded
    }

    private fun invalidId(message: String, failure: Exception): IllegalArgumentException {
        // 诊断只记录固定文案和异常类型，避免传出原始标识。
        diagnostics.fine("$message (${failure.javaClass.simpleName})")
        return IllegalArgumentException(message)
    }
}
