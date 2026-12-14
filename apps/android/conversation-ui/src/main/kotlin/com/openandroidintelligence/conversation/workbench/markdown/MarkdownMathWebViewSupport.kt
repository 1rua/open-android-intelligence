package com.openandroidintelligence.conversation.workbench

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.util.AndroidRuntimeException
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val KATEX_LOG_TAG = "OaiMarkdownMath"
private const val MAX_MATH_BITMAP_WIDTH_PX = 4096
private const val MAX_MATH_BITMAP_HEIGHT_PX = 2048
private const val MAX_MATH_BITMAP_PIXELS = 4_194_304L
internal const val MAX_MATH_DISPLAY_WIDTH_PX = 16_384
internal const val MAX_MATH_DISPLAY_HEIGHT_PX = 4_096

/** 抓图计划：保留完整逻辑展示尺寸供横向滚动，同时在超宽时按安全比例缩放底层位图防止 OOM。 */
internal data class MathCapturePlan(
    val displaySize: IntSize,
    val bitmapSize: IntSize,
    val scale: Float,
)

/** 计算公式的逻辑展示尺寸与抓图位图尺寸；超出极端显示上限或非正尺寸返回 null。 */
internal fun computeMathCapturePlan(physicalSize: IntSize): MathCapturePlan? {
    val width = physicalSize.width
    val height = physicalSize.height
    if (width !in 1..MAX_MATH_DISPLAY_WIDTH_PX || height !in 1..MAX_MATH_DISPLAY_HEIGHT_PX) {
        return null
    }
    val pixels = width.toLong() * height.toLong()
    val withinBudget = width <= MAX_MATH_BITMAP_WIDTH_PX &&
        height <= MAX_MATH_BITMAP_HEIGHT_PX &&
        pixels <= MAX_MATH_BITMAP_PIXELS
    if (withinBudget) {
        return MathCapturePlan(displaySize = physicalSize, bitmapSize = physicalSize, scale = 1f)
    }
    val widthScale = MAX_MATH_BITMAP_WIDTH_PX.toDouble() / width
    val heightScale = MAX_MATH_BITMAP_HEIGHT_PX.toDouble() / height
    val pixelScale = sqrt(MAX_MATH_BITMAP_PIXELS.toDouble() / pixels.toDouble())
    val scale = minOf(widthScale, heightScale, pixelScale, 1.0).toFloat()
    val bitmapWidth = (width * scale).roundToInt().coerceIn(1, MAX_MATH_BITMAP_WIDTH_PX)
    val bitmapHeight = (height * scale).roundToInt().coerceIn(1, MAX_MATH_BITMAP_HEIGHT_PX)
    return MathCapturePlan(
        displaySize = physicalSize,
        bitmapSize = IntSize(bitmapWidth, bitmapHeight),
        scale = scale,
    )
}

/**
 * 1×1 透明无交互离屏宿主：不影响父窗口尺寸（尤其是数字助手自适应高度），
 * 同时将内部的唯一共享 WebView 按当前公式精确像素尺寸布局以完成光栅化抓图。
 */
internal class OffscreenMathWebViewHost(context: Context) : FrameLayout(context) {
    var targetWidthPx: Int = (320f * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
    var targetHeightPx: Int = (64f * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    init {
        alpha = 0.004f
        clipChildren = false
        clipToPadding = false
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(1, 1)
        val childWidthSpec = MeasureSpec.makeMeasureSpec(targetWidthPx, MeasureSpec.EXACTLY)
        val childHeightSpec = MeasureSpec.makeMeasureSpec(targetHeightPx, MeasureSpec.EXACTLY)
        for (index in 0 until childCount) {
            getChildAt(index).measure(childWidthSpec, childHeightSpec)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (index in 0 until childCount) {
            getChildAt(index).layout(0, 0, targetWidthPx, targetHeightPx)
        }
    }
}

/** 快速抽样检查位图是否存在非透明像素，防止极端机型离屏抓图出现全空白。 */
internal fun bitmapHasVisiblePixels(bitmap: Bitmap): Boolean {
    val width = bitmap.width
    val height = bitmap.height
    if (width <= 0 || height <= 0) return false
    val row = IntArray(width)
    val stepY = (height / 24).coerceAtLeast(1)
    var y = 0
    while (y < height) {
        bitmap.getPixels(row, 0, width, 0, y, width, 1)
        for (pixel in row) {
            if ((pixel ushr 24) != 0) return true
        }
        y += stepY
    }
    return false
}

/** 捕获 Android WebView 平台调用的具体可恢复异常并记录结构化日志，绝不吞掉协程取消。 */
internal inline fun <T> guardWebViewPlatformCall(
    event: String,
    fallback: T,
    block: () -> T,
): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: AndroidRuntimeException) {
    Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
    fallback
} catch (failure: IllegalStateException) {
    Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
    fallback
} catch (failure: IllegalArgumentException) {
    Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
    fallback
} catch (failure: SecurityException) {
    Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
    fallback
} catch (failure: UnsupportedOperationException) {
    Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
    fallback
}

@SuppressLint("SetJavaScriptEnabled")
internal fun createSharedOffscreenKaTeXWebView(
    context: Context,
    onPageFinished: () -> Unit,
    onRenderProcessGone: (RenderProcessGoneDetail) -> Boolean,
): WebView {
    val webView = WebView(context)
    val configured = guardWebViewPlatformCall("WEBVIEW_CONFIGURE_FAILED", fallback = false) {
        configureSecureKaTeXWebView(webView, onPageFinished, onRenderProcessGone)
        true
    }
    if (!configured) {
        guardWebViewPlatformCall("WEBVIEW_CLEANUP_FAILED", fallback = Unit) { webView.destroy() }
        throw IllegalStateException("KaTeX WebView configuration failed")
    }
    return webView
}

@SuppressLint("SetJavaScriptEnabled")
private fun configureSecureKaTeXWebView(
    webView: WebView,
    onPageFinished: () -> Unit,
    onRenderProcessGone: (RenderProcessGoneDetail) -> Boolean,
) {
    webView.setBackgroundColor(AndroidColor.TRANSPARENT)
    webView.isVerticalScrollBarEnabled = false
    webView.isHorizontalScrollBarEnabled = false
    webView.isScrollbarFadingEnabled = false
    webView.overScrollMode = View.OVER_SCROLL_NEVER
    webView.isLongClickable = false
    webView.isFocusable = false
    webView.isFocusableInTouchMode = false
    webView.isHapticFeedbackEnabled = false
    webView.settings.apply {
        javaScriptEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        @Suppress("DEPRECATION")
        allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        allowUniversalAccessFromFileURLs = false
        blockNetworkLoads = true
        blockNetworkImage = true
        setSupportZoom(false)
        builtInZoomControls = false
        displayZoomControls = false
        loadWithOverviewMode = false
        useWideViewPort = true
        textZoom = 100
        domStorageEnabled = false
        @Suppress("DEPRECATION")
        databaseEnabled = false
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        mediaPlaybackRequiresUserGesture = true
        cacheMode = WebSettings.LOAD_NO_CACHE
    }
    webView.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

        @Deprecated("API 24 以下仍会回调字符串版本，同样全部拦截。")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = true

        override fun onPageFinished(view: WebView, url: String) = onPageFinished()

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean =
            onRenderProcessGone(detail)
    }
}
