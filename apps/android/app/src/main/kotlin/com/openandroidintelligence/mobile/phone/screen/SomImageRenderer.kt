package com.openandroidintelligence.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.ScreenNode
import com.openandroidintelligence.control.ScreenSnapshot
import com.openandroidintelligence.control.remote.ControlRequestException
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class SomRenderedImage(val bytes: ByteArray, val mapping: List<Map<String, Any>>)

/** 单次帧与节点共用同一坐标系；尺寸或旋转不匹配时拒绝。 */
internal object SomImageRenderer {
    suspend fun render(
        context: Context, snapshot: ScreenSnapshot, frame: SomFrame, localRegions: List<ScreenBounds>, annotate: Boolean = true,
    ): SomRenderedImage = render(context, SomObservation(snapshot), frame, localRegions, annotate)

    suspend fun render(
        context: Context, observation: SomObservation, frame: SomFrame, localRegions: List<ScreenBounds>, annotate: Boolean = true,
    ): SomRenderedImage {
        val snapshot = observation.snapshot
        checkGeometry(snapshot, frame)
        val bounds = frame.capturedBounds
        if (localRegions.any { it.contains(bounds) }) throw ControlRequestException("SCREEN_LOCAL_UI_COVERS_CAPTURE")
        val software = frame.bitmap.copy(Bitmap.Config.ARGB_8888, true)
            ?: throw ControlRequestException("SCREEN_CAPTURE_ENCODING_FAILED")
        try {
            val canvas = Canvas(software)
            val passwords = snapshot.nodes.filter { it.password && (!frame.overlayExcluded || it.windowId == snapshot.activeWindowId) }
            val windowMasks = if (frame.overlayExcluded) emptyList() else observation.maskedWindows
            val masks = localRegions + windowMasks + passwords.map { it.bounds }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = systemPhoneControlOverlayColors(context).error
                style = Paint.Style.STROKE
                strokeWidth = 3f
                textSize = 24f
            }
            val mapping = if (annotate) drawLabels(canvas, paint, snapshot, bounds, masks) else emptyList()
            // 密码与本机窗口最后覆盖，标号或描边不得重新绘制到保护像素上。
            redact(canvas, opaqueMask(context), masks, bounds)
            return encode(software, mapping)
        } finally {
            software.recycle()
        }
    }

    private fun checkGeometry(snapshot: ScreenSnapshot, frame: SomFrame) {
        val bounds = frame.capturedBounds
        val bitmap = frame.bitmap
        val expected = if (frame.overlayExcluded) {
            snapshot.windows.singleOrNull { it.id == snapshot.activeWindowId }?.bounds
        } else ScreenBounds(0, 0, snapshot.display.widthPixels, snapshot.display.heightPixels)
        if (frame.display != snapshot.display || expected != bounds ||
            bitmap.width != bounds.right - bounds.left || bitmap.height != bounds.bottom - bounds.top ||
            bitmap.width <= 0 || bitmap.height <= 0
        ) throw ControlRequestException("SCREEN_CAPTURE_GEOMETRY_MISMATCH")
    }

    private fun ScreenBounds.contains(other: ScreenBounds) =
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    private fun ScreenBounds.overlaps(other: ScreenBounds) =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    private fun ScreenNode.canLabel(activeWindow: Int?) =
        windowId == activeWindow && !password && enabled && (clickable || editable || scrollable || longClickable)

    private fun drawLabels(
        canvas: Canvas, paint: Paint, snapshot: ScreenSnapshot, bounds: ScreenBounds, masks: List<ScreenBounds>,
    ): List<Map<String, Any>> {
        val mapping = mutableListOf<Map<String, Any>>()
        for (node in snapshot.nodes) {
            if (!node.canLabel(snapshot.activeWindowId)) continue
            val b = node.bounds
            if (!bounds.contains(b) || b.right <= b.left || b.bottom <= b.top || masks.any { b.overlaps(it) }) continue
            val label = mapping.size + 1
            val left = (b.left - bounds.left).toFloat()
            val top = (b.top - bounds.top).toFloat()
            canvas.drawRect(left, top, (b.right - bounds.left).toFloat(), (b.bottom - bounds.top).toFloat(), paint)
            canvas.drawText(label.toString(), left, minOf(canvas.height.toFloat(), top + paint.textSize), paint)
            mapping += mapOf("label" to label, "nodeId" to node.nodeId)
        }
        return mapping
    }

    /** 脱敏像素不随壁纸或外观变化，无法证明完全不透明时禁止编码。 */
    private fun opaqueMask(context: Context): Paint = Paint().apply {
        color = context.getColor(android.R.color.black)
        if (Color.alpha(color) != 255) {
            ScreenRejection.OPAQUE_MASK.trace()
            throw ControlRequestException("SCREEN_REDACTION_UNPROVABLE")
        }
        style = Paint.Style.FILL
        isAntiAlias = false
    }

    private fun redact(canvas: Canvas, paint: Paint, masks: List<ScreenBounds>, bounds: ScreenBounds) {
        masks.forEach { region ->
            canvas.drawRect(
                (region.left - bounds.left).coerceIn(0, canvas.width).toFloat(),
                (region.top - bounds.top).coerceIn(0, canvas.height).toFloat(),
                (region.right - bounds.left).coerceIn(0, canvas.width).toFloat(),
                (region.bottom - bounds.top).coerceIn(0, canvas.height).toFloat(),
                paint,
            )
        }
    }

    private suspend fun encode(software: Bitmap, mapping: List<Map<String, Any>>): SomRenderedImage {
        currentCoroutineContext().ensureActive()
        val bytes = ByteArrayOutputStream().use { out ->
            if (!software.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw ControlRequestException("SCREEN_CAPTURE_ENCODING_FAILED")
            }
            out.toByteArray()
        }
        var verified = false
        try {
            currentCoroutineContext().ensureActive()
            // 编码器已生成 PNG，只读图片头复核尺寸，避免再分配一张全屏像素图。
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw ControlRequestException("SCREEN_CAPTURE_ENCODING_FAILED")
            if (bounds.outWidth != software.width || bounds.outHeight != software.height) {
                throw ControlRequestException("SCREEN_CAPTURE_GEOMETRY_MISMATCH")
            }
            return SomRenderedImage(bytes, mapping).also { verified = true }
        } finally {
            if (!verified) bytes.fill(0)
        }
    }
}
