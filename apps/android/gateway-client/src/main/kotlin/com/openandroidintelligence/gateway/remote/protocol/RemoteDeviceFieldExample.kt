package com.openandroidintelligence.gateway.remote.protocol

import com.openandroidintelligence.conversation.sanitizer.OaiDeviceContext
import com.openandroidintelligence.gateway.schema.JsonFields

/** 后一片确实补完了其他 JSON 对象时，前一片是用户示例。独立提问中的花括号不足以认领。 */
fun isDeviceFieldExample(text: String): Boolean {
    val candidate = OaiDeviceContext.fieldExampleCandidate(text) ?: return false
    val value = RemoteWireJson.parseObjectCandidate(candidate) ?: return false
    return !OaiDeviceContext.matchesFields(value.fields.size) { JsonFields.string(value, it) }
}
