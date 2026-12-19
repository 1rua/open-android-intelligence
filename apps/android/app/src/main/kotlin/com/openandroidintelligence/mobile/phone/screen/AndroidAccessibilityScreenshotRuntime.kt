/* 无障碍按需截图：Android 11+ `AccessibilityService.takeScreenshot()` 的真实系统壳。 */
package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.WindowManager
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.ControlRequestException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class AndroidAccessibilityScreenshotRuntime(
    private val context: Context,
    private val targetWindowId: Int? = null,
) {

    /** SoM 只交接拥有的软件位图，不把未经保护的原始 PNG 交给远端或磁盘。 */
    internal suspend fun takeSomFrame(snapshot: ScreenSnapshot): SomFrame {
        val service = ScreenAccessibilityConnection.service ?: throw ControlRequestException("ACCESSIBILITY_SERVICE_UNAVAILABLE")
        if (!hasScreenshotCapability()) throw ControlRequestException("SCREEN_CAPTURE_UNSUPPORTED")
        // 新版 SoM 只允许指定窗口取帧，目标缺失时在调用系统前拒绝。
        val excluded = Build.VERSION.SDK_INT >= 34
        val capturedBounds = if (excluded) snapshot.windows.singleOrNull { it.id == targetWindowId }?.bounds
            ?: throw ControlRequestException("SCREEN_WINDOW_UNAVAILABLE")
        else ScreenBounds(0, 0, snapshot.display.widthPixels, snapshot.display.heightPixels)
        return ScreenshotBufferOwner().use { owner ->
            val pending = owner.requestFrame(service, windowOnly = excluded)
            if (pending is BitmapHolder) throw ControlRequestException(pending.failure)
            val result = (pending as? FrameHolder)?.result ?: throw ControlRequestException("SCREEN_CAPTURE_FAILED")
            val wrapped = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                ?: throw ControlRequestException("SCREEN_CAPTURE_ENCODING_FAILED")
            try {
                currentCoroutineContext().ensureActive()
                val software = wrapped.copy(Bitmap.Config.ARGB_8888, true)
                    ?: throw ControlRequestException("SCREEN_CAPTURE_ENCODING_FAILED")
                SomFrame(software, result.timestamp, snapshot.display, capturedBounds, excluded)
            } finally { wrapped.recycle() }
        }
    }

    fun isServiceConnected(): Boolean = ScreenAccessibilityConnection.service != null

    private fun hasScreenshotCapability(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val service = ScreenAccessibilityConnection.service ?: return false
        return screenOr(false) {
            val capabilities = service.serviceInfo?.capabilities ?: 0
            capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0
        }
    }

    /** 两条取帧路径共用超时和缓冲区交接，系统确认前不得把硬件缓冲区交给编码器。 */
    private suspend fun ScreenshotBufferOwner.requestFrame(
        service: ScreenAccessibilityService, windowOnly: Boolean,
    ): Pending? = withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<Pending> { continuation ->
                val callback = object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        resume(continuation, FrameHolder(result), result.hardwareBuffer)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (continuation.isActive) continuation.resume(BitmapHolder(screenshotError(errorCode)))
                    }
                }
                screenCall({ failure ->
                    val reason = if (isServiceConnected()) "SCREEN_CAPTURE_FAILED" else "ACCESSIBILITY_SERVICE_UNAVAILABLE"
                    screenFailure(failure, Unit)
                    if (continuation.isActive) continuation.resume(BitmapHolder(reason))
                }) {
                    val executor = Executor { it.run() }
                    if (windowOnly) {
                        service.takeScreenshotOfWindow(requireNotNull(targetWindowId), executor, callback)
                    } else {
                        service.takeScreenshot(displayId(), executor, callback)
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun displayId(): Int {
        val display = screenOr(null) { context.getSystemService(WindowManager::class.java)?.defaultDisplay?.displayId }
        return display ?: throw ControlRequestException("SCREEN_DISPLAY_UNAVAILABLE")
    }

    private fun screenshotError(code: Int): String = when (code) {
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "SCREEN_CAPTURE_RATE_LIMITED"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "SCREEN_CAPTURE_ACCESS_DENIED"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "SCREEN_SECURE_WINDOW"
        else -> "SCREEN_CAPTURE_FAILED"
    }

    /** withTimeoutOrNull 的中转基类：让挂起点的返回类型可确定，不依赖推断。 */
    private sealed interface Pending

    /** 截屏成功后的中转：携带系统结果，转码在 IO 上下文里进行。 */
    private class FrameHolder(val result: AccessibilityService.ScreenshotResult) : Pending

    /** 截屏失败的中转。 */
    private class BitmapHolder(val failure: String) : Pending

    private companion object {
        /** 系统对无障碍截图的单次等待上限；超时按取帧失败处理，不静默变成未授权。 */
        const val SCREENSHOT_TIMEOUT_MS = 5_000L
    }
}
