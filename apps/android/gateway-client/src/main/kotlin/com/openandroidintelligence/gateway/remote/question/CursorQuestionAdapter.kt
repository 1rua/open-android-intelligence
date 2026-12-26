package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.schema.JsonValue

/** 保留旧调用入口，问答解析与句柄归属由通用 ACP 适配器处理。 */
class CursorQuestionAdapter(sessionId: String, channel: RemoteRpcChannel) {
    private val adapter = AcpQuestionAdapter("cursor", sessionId, channel)

    fun acceptLive(frame: JsonValue): RemoteQuestionUpdate.Present? = adapter.acceptLive(frame)
}

fun cursorQuestionRemoval(value: JsonValue): RemoteQuestionUpdate.Ended? = acpQuestionRemoval("cursor", value)
