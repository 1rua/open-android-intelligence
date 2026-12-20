package com.openandroidintelligence.gateway.remote.protocol

import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

// 未写闭标签的字段提问只取开头的扁平对象，说明文字中的其他 JSON 不参与判断。
private val leadingFields = Regex("""\{(?:[^"{}\[\]]++|"(?:[^"\\]++|\\.)*+")*+\}""")

/** 后一片确实补完了其他 JSON 对象时，前一片是用户示例。独立提问中的花括号不足以认领。 */
fun isDeviceFieldExample(text: String): Boolean {
    val body = text.trimStart().removePrefix("<device_context>").trimStart()
    val candidate = if ("</device_context>" in body) body.substringBefore("</device_context>")
        else leadingFields.matchAt(body, 0)?.value ?: return false
    val value = try {
        RemoteWireJson.parse(candidate) as? JsonValue.JObject ?: return false
    } catch (failure: RemoteProtocolException) {
        if (failure.code != "INVALID_WIRE_JSON") throw failure
        return false
    }
    return value.fields.size != 3 || JsonFields.string(value, "source") != "oai-android" ||
        JsonFields.string(value, "deviceId") == null || JsonFields.string(value, "deviceName") == null
}
