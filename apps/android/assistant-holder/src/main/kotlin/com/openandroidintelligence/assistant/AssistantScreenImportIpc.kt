package com.openandroidintelligence.assistant

import android.os.Bundle
import android.os.Message
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_ALLOWED_KEYS
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION

/** 同一 APK 内的截图和拍照导入消息，由助手进程和主进程共同使用。 */
object AssistantScreenImportIpc {
    const val COMMAND = "screen"
    const val MAX_CONTENT_BYTES = 8 * 1024 * 1024
    const val DEFAULT_FILENAME = "assist-screen.png"
    private const val RESULT = "screen.import.result"
    private const val REQUEST_ID = "screenImportRequestId"
    private const val SESSION_ID = "screenImportSessionId"
    private const val MAX_ID_LENGTH = 128

    data class Request(val requestId: String, val sessionId: String)
    data class Result(val request: Request, val draftId: String?)

    /** 导入身份字段只允许出现在截图命令里。 */
    fun allowsRequestKeys(command: String, body: Bundle): Boolean = body.keySet().all { key ->
        key in ASSISTANT_BRIDGE_ALLOWED_KEYS || (command == COMMAND && (key == REQUEST_ID || key == SESSION_ID))
    }

    fun writeRequest(body: Bundle, request: Request) {
        body.putString(REQUEST_ID, request.requestId)
        body.putString(SESSION_ID, request.sessionId)
    }

    fun readRequest(body: Bundle): Request? {
        val requestId = body.readId(REQUEST_ID) ?: return null
        val sessionId = body.readId(SESSION_ID) ?: return null
        return Request(requestId, sessionId)
    }

    /** 将结果作为独立小消息发送，避免状态帧裁剪或版本顺序影响缩略图归属。 */
    fun resultMessage(request: Request, token: String, draftId: String?): Message = Message.obtain().apply {
        data = Bundle().apply {
            putInt("version", ASSISTANT_BRIDGE_VERSION)
            putString("command", RESULT)
            putString("token", token)
            writeRequest(this, request)
            putString("draftId", draftId)
        }
    }

    fun readResult(body: Bundle, token: String?, sessionId: String?): Result? {
        if (body.getString("command") != RESULT || !body.containsKey("draftId")) return null
        if (token == null || body.getString("token") != token) return null
        val request = readRequest(body)?.takeIf { it.sessionId == sessionId } ?: return null
        val draftId = body.getString("draftId")
        if (draftId != null && draftId.isBlank()) return null
        return Result(request, draftId)
    }

    private fun Bundle.readId(key: String): String? = getString(key)?.takeIf { it.isNotBlank() && it.length <= MAX_ID_LENGTH }
}
