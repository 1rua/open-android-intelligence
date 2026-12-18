/* 无障碍按需截图：Android 11+ `AccessibilityService.takeScreenshot()` 的真实系统壳。 */
package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.WindowManager
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.capability.AccessibilityScreenshotRuntime
import com.openandroidintelligence.capability.ScreenCapture
import com.openandroidintelligence.capability.ScreenCaptureFailure
import com.openandroidintelligence.capability.ScreenCaptureOutcome
import com.openandroidintelligence.capability.accessibilityScreenshotFailure
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [AccessibilityScreenshotRuntime] 的真实实现。
 *
 * 三条查询严格分开，不做任何「乐观推断」：
 * - [isServiceEnabledInSettings] 读系统设置，服务没连上时也能回答，因此能区分
 *   「从未授权」与「开过但被系统解绑」；
 * - [isServiceConnected] 看进程里的真实绑定引用；
 * - [hasScreenshotCapability] 读 `AccessibilityServiceInfo.capabilities` 的能力位。
 *
 * 取帧只发一次请求，不重试、不缓存旧帧；系统错误码原样转成可分类原因
 * （频率限制 / 受保护窗口 / 系统拒绝 / 取帧失败各不相同）。
 * 受保护窗口由系统直接拒绝，这里没有任何绕过路径。
 */
class AndroidAccessibilityScreenshotRuntime(
    private val context: Context,
    private val targetWindowId: Int? = null,
) : AccessibilityScreenshotRuntime {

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
            val pending = owner.requestFrame(service, windowOnly = excluded, som = true)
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

    override fun isServiceEnabledInSettings(): Boolean =
        ScreenHostRegistry.isAccessibilityServiceEnabledInSettings(
            context,
            ComponentName(context, ScreenAccessibilityService::class.java),
        )

    override fun isServiceConnected(): Boolean = ScreenAccessibilityConnection.service != null

    override fun hasScreenshotCapability(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val service = ScreenAccessibilityConnection.service ?: return false
        return screenOr(false) {
            val capabilities = service.serviceInfo?.capabilities ?: 0
            capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0
        }
    }

    override suspend fun takeScreenshot(): ScreenCaptureOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenCaptureOutcome.Failure(ScreenCaptureFailure.UNSUPPORTED)
        }
        val service = ScreenAccessibilityConnection.service
            ?: return ScreenCaptureOutcome.Failure(ScreenCaptureFailure.SERVICE_DISCONNECTED)
        // 服务连着但没声明截图能力：这是配置事实，硬调只会拿到系统拒绝，不如如实报告。
        if (!hasScreenshotCapability()) {
            return ScreenCaptureOutcome.Failure(ScreenCaptureFailure.UNSUPPORTED)
        }

        // 所有者从请求前活到编码返回之后，覆盖 Main/超时作用域丢弃成功结果的窗口。
        return ScreenshotBufferOwner().use { bufferOwner ->
            when (val pending = bufferOwner.requestFrame(service, windowOnly = targetWindowId != null && Build.VERSION.SDK_INT >= 34,
                som = false)) {
                // 编码 finally 负责正常消费后的释放；若结果在到达编码前被丢弃，
                // 外层 use 负责释放，二者共享同一个只关闭一次的所有者。
                is FrameHolder -> encodeScreenshot(pending.result, bufferOwner)
                is BitmapHolder -> ScreenCaptureOutcome.Failure(pending.failure)
                // 超时不是「成功」，也不能静默退化成未授权：明确报告本次取帧失败。
                null -> ScreenCaptureOutcome.Failure(ScreenCaptureFailure.CAPTURE_FAILED)
            }
        }
    }

    /** 两条取帧路径共用超时和缓冲区交接，系统确认前不得把硬件缓冲区交给编码器。 */
    private suspend fun ScreenshotBufferOwner.requestFrame(
        service: ScreenAccessibilityService, windowOnly: Boolean, som: Boolean,
    ): Pending? = withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<Pending> { continuation ->
                val callback = object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        resume(continuation, FrameHolder(result), result.hardwareBuffer)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (continuation.isActive) continuation.resume(BitmapHolder(accessibilityScreenshotFailure(errorCode)))
                    }
                }
                screenCall({ failure ->
                    val reason = if (!som && !isServiceConnected()) ScreenCaptureFailure.SERVICE_DISCONNECTED
                        else ScreenCaptureFailure.CAPTURE_FAILED
                    screenFailure(failure, Unit)
                    if (continuation.isActive) continuation.resume(BitmapHolder(reason))
                }) {
                    val executor = Executor { it.run() }
                    if (windowOnly) {
                        service.takeScreenshotOfWindow(requireNotNull(targetWindowId), executor, callback)
                    } else {
                        service.takeScreenshot(displayId(som), executor, callback)
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun displayId(som: Boolean): Int {
        val display = screenOr(null) { context.getSystemService(WindowManager::class.java)?.defaultDisplay?.displayId }
        // 旧版整屏标记截图只接受已复核过的屏幕，普通截图在本机浮层存在时拒绝整屏取帧。
        if (som) return display ?: throw ControlRequestException("SCREEN_DISPLAY_UNAVAILABLE")
        if (com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.current?.protectedBounds != null)
            throw IllegalStateException("SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED")
        return display ?: Display.DEFAULT_DISPLAY
    }

    /** 把系统返回的硬件缓冲区转成 PNG；缓冲区无论如何都要关闭，避免泄漏图形内存。 */
    private suspend fun encodeScreenshot(
        result: AccessibilityService.ScreenshotResult,
        bufferOwner: ScreenshotBufferOwner,
    ): ScreenCaptureOutcome {
        val buffer = result.hardwareBuffer
        return try {
            screenOr(ScreenCaptureOutcome.Failure(ScreenCaptureFailure.CAPTURE_FAILED)) {
                withContext(Dispatchers.IO) {
                    val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        ?: return@withContext ScreenCaptureOutcome.Failure(ScreenCaptureFailure.CAPTURE_FAILED)
                    try {
                        val encoded = encodePng(bitmap)
                        if (encoded != null) ScreenCaptureOutcome.Success(encoded)
                        else ScreenCaptureOutcome.Failure(ScreenCaptureFailure.CAPTURE_FAILED)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            bufferOwner.close()
        }
    }

    /** 把位图编码成 PNG；失败返回 null，由调用方归入取帧失败，绝不返回空字节冒充成功。 */
    private suspend fun encodePng(bitmap: Bitmap): ScreenCapture? {
        // wrapHardwareBuffer 返回硬件位图，压缩前必须复制成软件位图。
        val software = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        } ?: return null
        return try {
            val output = ByteArrayOutputStream()
            if (!software.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                null
            } else {
                currentCoroutineContext().ensureActive()
                ScreenCapture.copyOf(output.toByteArray(), software.width, software.height)
            }
        } finally {
            // 只有在确实复制过时才单独回收副本，避免对同一个位图重复回收。
            if (software !== bitmap) software.recycle()
        }
    }

    /** withTimeoutOrNull 的中转基类：让挂起点的返回类型可确定，不依赖推断。 */
    private sealed interface Pending

    /** 截屏成功后的中转：携带系统结果，转码在 IO 上下文里进行。 */
    private class FrameHolder(val result: AccessibilityService.ScreenshotResult) : Pending

    /** 截屏失败的中转。 */
    private class BitmapHolder(val failure: ScreenCaptureFailure) : Pending

    private companion object {
        /** 系统对无障碍截图的单次等待上限；超时按取帧失败处理，不静默变成未授权。 */
        const val SCREENSHOT_TIMEOUT_MS = 5_000L
    }
}
