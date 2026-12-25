package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue

/** 图片大小以解码后的文件字节计。未声明消息限额的载体不套用 ACP 的数量和总量。 */
internal data class RemoteImageLimits(
    val maxImageBytes: Int = 24 * 1024 * 1024,
    val maxImagesPerMessage: Int = Int.MAX_VALUE,
    val maxMessageImageBytes: Long = Long.MAX_VALUE,
    val maxImagePixels: Int = 40_000_000,
    val maxImageDimension: Int = 8192,
    val mediaTypes: Set<String> = setOf("image/png", "image/jpeg", "image/webp", "image/gif"),
) {
    val supportsImages: Boolean get() = maxImagesPerMessage > 0 && mediaTypes.isNotEmpty()
}

internal const val ACP_IMAGE_LIMIT = 4
private val localLimits = RemoteImageLimits()
private val acpLimits = RemoteImageLimits(8 * 1024 * 1024, ACP_IMAGE_LIMIT, 32L * 1024 * 1024)

/** 对齐固定宿主的 acpImageLimits，是否接受图片由 ACP 适配器决定。 */
internal fun RemoteSessionCarrier.imageLimits(): RemoteImageLimits = when {
    this !is AcpSessionCarrier -> localLimits
    backend in setOf("antigravity", "hermes", "kimi") -> acpLimits
    else -> throw unsentPromptError("IMAGE_ATTACHMENT_UNSUPPORTED")
}

/** 宿主可以进一步收紧本地限制。缺失整个声明时采用本机默认值，残缺的声明禁止发送。 */
internal fun parseImageLimits(value: JsonValue?): RemoteImageLimits {
    if (value == null) return localLimits
    val unsupported = localLimits.copy(maxImagesPerMessage = 0)
    val maxImageBytes = value.readLimit("maxImageBytes", localLimits.maxImageBytes.toLong()) ?: return unsupported
    val maxCount = value.readLimit("maxImagesPerMessage", Int.MAX_VALUE.toLong()) ?: return unsupported
    val maxMessageBytes = value.readLimit("maxMessageImageBytes", Long.MAX_VALUE) ?: return unsupported
    val maxPixels = value.readLimit("maxImagePixels", localLimits.maxImagePixels.toLong()) ?: return unsupported
    val maxDimension = value.readLimit("maxImageDimension", localLimits.maxImageDimension.toLong()) ?: return unsupported
    return RemoteImageLimits(
        maxImageBytes.toInt(), maxCount.toInt(), maxMessageBytes, maxPixels.toInt(), maxDimension.toInt(),
        value.array("mediaTypes").orEmpty().mapNotNull { it.stringValue() }.intersect(localLimits.mediaTypes),
    )
}

private fun JsonValue.readLimit(key: String, ceiling: Long): Long? =
    (at(key) as? JsonValue.JNumber)?.raw?.toBigDecimalOrNull()?.coerceIn(0.toBigDecimal(), ceiling.toBigDecimal())?.toLong()

/** 只汇总当前消息的内联图片。使用标准 Base64 末尾补位还原字节数，避免再解码多份大图。 */
internal fun RemoteSessionCarrier.validateImagePayloads(content: List<JsonValue>, sources: RemotePromptImages? = null) {
    val images = content.filter { it.text("type") == "image" }
    if (images.isEmpty()) return
    val limits = if (this is HarnessSessionCarrier) cachedImageLimits() else imageLimits()
    if (!limits.supportsImages) throw unsentPromptError("IMAGE_ATTACHMENT_UNSUPPORTED")
    if (images.size > limits.maxImagesPerMessage) throw unsentPromptError("ATTACHMENT_COUNT_EXCEEDED")
    var total = 0L
    for (image in images) {
        val size = validatedImageByteCount(image, limits, sources)
        total += size
        if (size > limits.maxImageBytes || total > limits.maxMessageImageBytes) {
            throw unsentPromptError("IMAGE_TOO_LARGE")
        }
    }
}

private fun validatedImageByteCount(image: JsonValue, limits: RemoteImageLimits, sources: RemotePromptImages?): Long {
    val mediaType = image.text("mediaType") ?: image.text("mimeType")
    if (mediaType !in limits.mediaTypes) throw unsentPromptError("IMAGE_FORMAT_UNSUPPORTED")
    val data = image.text("data") ?: throw unsentPromptError("IMAGE_FORMAT_UNSUPPORTED")
    sources?.byteCount(data)?.let { return it }
    if (data.isEmpty() || data.length % 4 != 0) throw unsentPromptError("IMAGE_FORMAT_UNSUPPORTED")
    val padding = when {
        data.endsWith("==") -> 2
        data.endsWith("=") -> 1
        else -> 0
    }
    return data.length / 4L * 3 - padding
}

/** 三套协议都只带一份原始数据，且只写本协议允许的字段。 */
internal fun RemoteSessionCarrier.imagePayload(data: String, mediaType: String, name: String): JsonValue {
    return when (this) {
        is AcpSessionCarrier -> obj("type" to "image", "mimeType" to mediaType, "data" to data)
        is CodexSessionCarrier -> obj("type" to "image", "mediaType" to mediaType, "data" to data)
        else -> obj("type" to "image", "mediaType" to mediaType, "data" to data, "name" to name)
    }
}
