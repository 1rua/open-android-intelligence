package com.openandroidintelligence.conversation.sanitizer

import java.util.regex.Pattern

private const val OPEN = "<device_context>"
private const val CLOSE = "</device_context>"
private const val STRING = """"(?:[^"\\\x00-\x1f]|\\["\\/bfnrt]|\\u[0-9a-fA-F]{4})*+""""
private const val ID = """\s*"deviceId"\s*:\s*$STRING\s*"""
private const val NAME = """\s*"deviceName"\s*:\s*$STRING\s*"""
private const val SOURCE = """\s*"source"\s*:\s*"oai-android"\s*"""

// 完整与分片识别共用三字段格式，字段顺序不影响身份提示，缺项或重复则回到原正文处理。
private val envelope = Pattern.compile(
    """$OPEN\s*\{(?:$ID,(?:$NAME,$SOURCE|$SOURCE,$NAME)|$NAME,(?:$ID,$SOURCE|$SOURCE,$ID)|$SOURCE,(?:$ID,$NAME|$NAME,$ID))\}\s*$CLOSE""",
)

internal fun leadingOaiDeviceContextEnd(text: String): Int? {
    if (!text.startsWith(OPEN)) return null
    val match = envelope.matcher(text)
    return if (match.lookingAt()) match.end() else null
}

/** 仅在匹配确实读到末尾、追加分片仍可能成为完整来源时才等待。 */
internal fun incompleteOaiDeviceContext(text: String): Boolean {
    if (text.isEmpty() || text[0] != '<') return false
    val match = envelope.matcher(text)
    return !match.lookingAt() && match.hitEnd()
}

/** 只有开始接收字段值才可能带有设备信息。标签、左花括号和字段名可单独讨论。 */
internal fun truncatedOaiDeviceContext(text: String): Boolean =
    text.startsWith(OPEN) && text.substringAfter(':', "").isNotBlank() && incompleteOaiDeviceContext(text)
