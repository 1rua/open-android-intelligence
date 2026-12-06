package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.assistant.AssistantScreenImportIpc
import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection

/** 跟随这一个内容源进入助手附件协调器，回传它生成的草稿 ID。 */
internal class AssistantAttachmentImportSource(
    content: AttachmentContentSource,
    val onPrepared: (String?) -> Unit,
) : AttachmentContentSource by content

internal fun assistantScreenImportSelection(
    requestedName: String?,
    bytes: ByteArray,
    onPrepared: (String?) -> Unit,
): LocalAttachmentSelection {
    check(bytes.take(PNG_SIGNATURE.size).toByteArray().contentEquals(PNG_SIGNATURE)) { "CONTENT_TYPE_INVALID" }
    val preview = AssistantImageThumbnail.fromScreen(bytes)
    val content = AttachmentContentSource.fromWriter { output ->
        try { output.write(bytes) } finally { bytes.fill(0) }
    }
    return LocalAttachmentSelection(
        filename = safeScreenFilename(requestedName),
        mediaType = "image/png",
        previewBytes = preview,
        contentSource = AssistantAttachmentImportSource(content) { draftId ->
            if (draftId == null) {
                bytes.fill(0)
                preview?.fill(0)
            }
            onPrepared(draftId)
        },
        recoverAfterRestart = false,
    )
}

/** 圈选和拍照沿用各自的展示名，非法名字回退到圈选默认名。 */
private fun safeScreenFilename(requestedName: String?): String = requestedName?.takeIf { name ->
    name.isNotBlank() && name.length <= MAX_ATTACHMENT_FILENAME_CHARS &&
        '/' !in name && '\\' !in name && name.none { it.isISOControl() }
} ?: AssistantScreenImportIpc.DEFAULT_FILENAME

private const val MAX_ATTACHMENT_FILENAME_CHARS = 120
private val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
