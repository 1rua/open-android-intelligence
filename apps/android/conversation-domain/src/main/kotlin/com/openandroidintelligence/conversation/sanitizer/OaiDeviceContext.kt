package com.openandroidintelligence.conversation.sanitizer

import java.util.regex.Pattern

private const val ID_KEY = "deviceId"
private const val NAME_KEY = "deviceName"
private const val SOURCE_KEY = "source"
private const val ANDROID_SOURCE = "oai-android"

/** 发送、回显分片和普通字段提问共用同一份设备来源格式。 */
object OaiDeviceContext {
    const val OPEN = "<device_context>"
    const val CLOSE = "</device_context>"

    // 未写闭标签的字段提问只取开头的扁平对象，说明文字中的其他 JSON 不参与判断。
    private val leadingFields = Regex("""\{(?:[^"{}\[\]]++|"(?:[^"\\]++|\\.)*+")*+\}""")

    fun fieldExampleCandidate(text: String): String? {
        val body = text.trimStart().removePrefix(OPEN).trimStart()
        return if (CLOSE in body) body.substringBefore(CLOSE) else leadingFields.matchAt(body, 0)?.value
    }

    fun fields(deviceId: String, deviceName: String) =
        mapOf(ID_KEY to deviceId, NAME_KEY to deviceName, SOURCE_KEY to ANDROID_SOURCE)

    // 接收解析后的字符串，转义过的键和值同样参与核对。
    fun matchesFields(count: Int, readString: (String) -> String?): Boolean =
        count == 3 && readString(SOURCE_KEY) == ANDROID_SOURCE && readString(ID_KEY) != null && readString(NAME_KEY) != null
}

private const val STRING = """"(?:[^"\\\x00-\x1f]|\\["\\/bfnrt]|\\u[0-9a-fA-F]{4})*+""""
private const val ID = """\s*"$ID_KEY"\s*:\s*$STRING\s*"""
private const val NAME = """\s*"$NAME_KEY"\s*:\s*$STRING\s*"""
private const val SOURCE = """\s*"$SOURCE_KEY"\s*:\s*"$ANDROID_SOURCE"\s*"""

// 完整与分片识别共用三字段格式，字段顺序不影响身份提示，缺项或重复则回到原正文处理。
private val envelope = Pattern.compile(
    """${OaiDeviceContext.OPEN}\s*\{(?:$ID,(?:$NAME,$SOURCE|$SOURCE,$NAME)|$NAME,(?:$ID,$SOURCE|$SOURCE,$ID)|$SOURCE,(?:$ID,$NAME|$NAME,$ID))\}\s*${OaiDeviceContext.CLOSE}""",
)

internal fun leadingOaiDeviceContextEnd(text: String): Int? {
    if (!text.startsWith(OaiDeviceContext.OPEN)) return null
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
    text.startsWith(OaiDeviceContext.OPEN) && text.substringAfter(':', "").isNotBlank() && incompleteOaiDeviceContext(text)
