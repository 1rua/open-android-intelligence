package com.openandroidintelligence.mobile

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.PastedImageContent
import com.openandroidintelligence.mobile.util.ContentResolverExtensions
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.FilterInputStream
import java.lang.ref.Reference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ConversationAttachmentPickers(
    val camera: () -> Unit,
    val gallery: () -> Unit,
    val document: () -> Unit,
    val receive: (List<Uri>) -> Boolean,
    val paste: (PastedImageContent) -> Unit,
)

internal enum class ConversationAttachmentPicker { CAMERA, GALLERY, DOCUMENT }

/** A result belongs to the window, session, and conversation that launched its picker. */
internal data class AttachmentPickerTarget(
    val controller: WorkbenchController,
    val conversationId: String?,
    val revision: Long = controller.attachmentTargetRevision,
) {
    fun matches(current: WorkbenchController?): Boolean =
        current === controller && current.state.value.isOnline && current.state.value.activeThreadId == conversationId &&
            current.attachmentTargetRevision == revision
}

/** Retain pending destinations and metadata work across Activity configuration changes. */
internal class ConversationAttachmentPickerState : ViewModel() {
    var controller: WorkbenchController? = null
    var isCurrentController: (WorkbenchController) -> Boolean = { true }
    private val targets = mutableMapOf<ConversationAttachmentPicker, AttachmentPickerTarget>()

    fun capture(picker: ConversationAttachmentPicker): Boolean {
        if (picker in targets) return false
        val current = controller?.takeIf { it.state.value.isOnline && isCurrentController(it) } ?: return false
        targets[picker] = AttachmentPickerTarget(current, current.state.value.activeThreadId)
        return true
    }

    fun consume(picker: ConversationAttachmentPicker): AttachmentPickerTarget? = targets.remove(picker)

    fun accepts(target: AttachmentPickerTarget): Boolean = target.matches(controller) && isCurrentController(target.controller)

    fun currentTarget(): AttachmentPickerTarget? = controller
        ?.takeIf { it.state.value.isOnline && isCurrentController(it) }
        ?.let { AttachmentPickerTarget(it, it.state.value.activeThreadId) }

    fun prepare(target: AttachmentPickerTarget?, context: Context, selection: () -> LocalAttachmentSelection) =
        prepareAll(target, context, listOf(selection))

    fun prepareUris(target: AttachmentPickerTarget?, context: Context, uris: List<Uri>, permissionOwner: Any? = null) {
        val bounded = uris.asSequence().distinct().take(MAX_COMPOSER_ATTACHMENTS + 1).toList()
        if (bounded.size > MAX_COMPOSER_ATTACHMENTS) notice(context, "每次最多导入 $MAX_COMPOSER_ATTACHMENTS 个附件，其余文件请分批分享或选择")
        prepareAll(target, context, bounded.take(MAX_COMPOSER_ATTACHMENTS).map { uri ->
            { pickedAttachmentSelection(context, uri, permissionOwner) }
        })
    }

    private fun prepareAll(target: AttachmentPickerTarget?, context: Context, selections: List<() -> LocalAttachmentSelection>) {
        if (target == null || !accepts(target)) {
            notice(context, "对话已切换，附件未加入")
            return
        }
        viewModelScope.launch {
            for (selection in selections) {
                if (!accepts(target)) {
                    notice(context, "对话已切换，剩余附件未加入")
                    break
                }
                if (target.controller.availableAttachmentSlots == 0) {
                    notice(context, "每条消息最多添加 $MAX_COMPOSER_ATTACHMENTS 个附件，请先移除附件或发送后再添加")
                    break
                }
                val attachment = resolveAttachmentOrNotify(context, selection) ?: continue
                if (accepts(target)) target.controller.addAttachment(attachment)
                else {
                    notice(context, "对话已切换，剩余附件未加入")
                    break
                }
            }
        }
    }

    private suspend fun resolveAttachmentOrNotify(
        context: Context,
        selection: () -> LocalAttachmentSelection,
    ): LocalAttachmentSelection? = try {
        withContext(Dispatchers.IO) { selection() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IOException) {
        notifyAttachmentFailure(context, failure)
        null
    } catch (failure: SecurityException) {
        notifyAttachmentFailure(context, failure)
        null
    } catch (failure: IllegalArgumentException) {
        notifyAttachmentFailure(context, failure)
        null
    } catch (failure: IllegalStateException) {
        notifyAttachmentFailure(context, failure)
        null
    } catch (failure: UnsupportedOperationException) {
        notifyAttachmentFailure(context, failure)
        null
    }

    private fun notifyAttachmentFailure(context: Context, failure: Throwable) {
        // 选图校验失败复用本地化提示资源，普通读取失败回退到通用读错文案。
        notice(context, context.getString(attachmentSelectionErrorRes(failure)))
    }
}

/** The main window and native bubble launch identical system contracts and use the same attachment path. */
@Composable
internal fun rememberConversationAttachmentPickers(
    controller: WorkbenchController?,
    isCurrentController: (WorkbenchController) -> Boolean = { true },
): ConversationAttachmentPickers {
    val context = LocalContext.current.applicationContext
    val state: ConversationAttachmentPickerState = viewModel()
    SideEffect {
        state.controller = controller
        state.isCurrentController = isCurrentController
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        val target = state.consume(ConversationAttachmentPicker.CAMERA)
        if (bitmap != null) state.prepare(target, context) { cameraAttachmentSelection(bitmap) }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_COMPOSER_ATTACHMENTS)) { uris ->
        val target = state.consume(ConversationAttachmentPicker.GALLERY)
        if (uris.isNotEmpty()) state.prepareUris(target, context, uris)
    }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = state.consume(ConversationAttachmentPicker.DOCUMENT)
        if (uri != null) state.prepare(target, context) { pickedAttachmentSelection(context, uri) }
    }
    return remember(state, camera, gallery, document) {
        fun receive(uris: List<Uri>, permissionOwner: Any? = null): Boolean {
            val target = state.currentTarget()
            if (target != null) state.prepareUris(target, context, uris, permissionOwner)
            else notice(context, "对话尚未就绪，无法添加附件")
            return target != null
        }
        fun launch(picker: ConversationAttachmentPicker, action: () -> Unit) {
            if (!state.capture(picker)) {
                notice(context, "对话尚未就绪，无法选择附件")
                return
            }
            try {
                action()
            } catch (failure: Exception) {
                state.consume(picker)
                notice(context, "无法打开附件选择器：${failure.message}")
            }
        }
        ConversationAttachmentPickers(
            camera = { launch(ConversationAttachmentPicker.CAMERA) { camera.launch(null) } },
            gallery = { launch(ConversationAttachmentPicker.GALLERY) {
                gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            } },
            document = { launch(ConversationAttachmentPicker.DOCUMENT) { document.launch(arrayOf("*/*")) } },
            receive = { receive(it) },
            paste = { receive(it.uris, it.permissionOwner) },
        )
    }
}

internal fun pickedAttachmentSelection(context: Context, uri: Uri, permissionOwner: Any? = null): LocalAttachmentSelection {
    // SAF and the Photo Picker can grant durable read access. Some fallback providers only
    // grant temporary access; they are still staged immediately through the same stream path.
    try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: SecurityException) {
        // This provider supplied a temporary grant; do not reject a readable selection.
    } catch (_: UnsupportedOperationException) {
        // Older/fallback providers need not implement persisted grants.
    }
    val selection = ContentResolverExtensions.resolveAttachment(context.contentResolver, uri)
    if (permissionOwner == null) return selection
    return selection.copy(contentSource = AttachmentContentSource {
        object : FilterInputStream(selection.contentSource.openStream()) {
            override fun close() {
                try { super.close() }
                finally { Reference.reachabilityFence(permissionOwner) }
            }
        }
    })
}

internal fun cameraAttachmentSelection(bitmap: Bitmap): LocalAttachmentSelection = LocalAttachmentSelection(
    filename = "camera_${System.currentTimeMillis()}.jpg",
    mediaType = "image/jpeg",
    contentSource = AttachmentContentSource.fromWriter { output ->
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)) throw IOException("CAMERA_IMAGE_ENCODING_FAILED")
    },
    previewBytes = boundedCameraPreview(bitmap),
)

private fun boundedCameraPreview(source: Bitmap): ByteArray? {
    var bitmap = source
    var owned = false
    try {
        while (true) {
            val output = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 72, output)) return null
            val bytes = output.toByteArray()
            if (bytes.size <= 256 * 1024) return bytes
            val width = (bitmap.width * 3 / 4).coerceAtLeast(64)
            val height = (bitmap.height * 3 / 4).coerceAtLeast(64)
            if (width == bitmap.width && height == bitmap.height) return null
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
            if (owned) bitmap.recycle()
            bitmap = scaled
            owned = bitmap !== source
        }
    } finally {
        if (owned) bitmap.recycle()
    }
}

private fun notice(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

internal fun attachmentSelectionErrorRes(failure: Throwable): Int {
    // 沿异常链查找选图校验码，避免外层包装掩盖格式、尺寸或数量提示。
    val messages = generateSequence(failure) { it.cause }.mapNotNull { it.message }
    for (message in messages) {
        val resource = attachmentValidationErrorRes(message)
        if (resource != null) return resource
    }
    return UiR.string.conv_picker_read_failed
}

private fun attachmentValidationErrorRes(value: String): Int? = when {
    value.contains("IMAGE_FORMAT_UNSUPPORTED") -> UiR.string.conv_state_image_format_unsupported
    value.contains("IMAGE_TOO_LARGE") -> UiR.string.conv_state_image_too_large
    value.contains("IMAGE_DIMENSIONS_INVALID") -> UiR.string.conv_state_image_dimensions_invalid
    value.contains("ATTACHMENT_COUNT_EXCEEDED") -> UiR.string.conv_state_attachment_count_exceeded
    value.contains("MESSAGE_TEXT_TOO_LONG") -> UiR.string.conv_state_message_text_too_long
    value.contains("IMAGE_ATTACHMENT_UNSUPPORTED") -> UiR.string.conv_state_image_attachment_unsupported
    else -> null
}
