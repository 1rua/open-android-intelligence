package com.openandroidintelligence.conversation.workbench

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

private const val KATEX_OFFSCREEN_ASSET_BASE = "file:///android_asset/katex/"
private const val KATEX_LOG_TAG = "OaiMarkdownMath"
private const val MAX_MATH_BITMAP_WIDTH_PX = 4096
private const val MAX_MATH_BITMAP_HEIGHT_PX = 2048
private const val MAX_MATH_BITMAP_PIXELS = 4_194_304L
private const val FONT_POLL_DELAY_MS = 24L
private const val MAX_FONT_POLL_ATTEMPTS = 14
private const val BLANK_RETRY_DELAY_MS = 32L
private const val MAX_BLANK_CAPTURE_RETRIES = 2

/**
 * 窗口级共享公式渲染器注册表。
 * 同一窗口（主会话、气泡会话、数字助手浮层）内最多挂载 1 个复用离屏 WebView，
 * 进程内共享轻量图像 LRU 缓存，窗口脱离视图树时自动销毁 WebView 避免泄漏。
 */
internal object SharedKaTeXRendererRegistry {

    private val processCache = MarkdownMathBitmapCache()
    private val byRoot = WeakHashMap<ViewGroup, QueuedMathFormulaRenderer>()
    private val wholeDocumentDrawEnabled = AtomicBoolean(false)

    fun forView(view: View): MathFormulaRenderer {
        val root = view.rootView as? ViewGroup
            ?: return UnavailableMathRenderer
        synchronized(byRoot) {
            byRoot[root]?.let { return it }
            val renderer = QueuedMathFormulaRenderer(
                cache = processCache,
                driverFactory = { createAndroidOffscreenDriver(root) },
            )
            byRoot[root] = renderer
            attachDisposeOnDetach(root, renderer)
            return renderer
        }
    }

    fun clearCache() {
        processCache.clear()
    }

    fun disposeAll() {
        val renderers = synchronized(byRoot) {
            byRoot.values.toList().also { byRoot.clear() }
        }
        renderers.forEach { it.dispose() }
    }

    private fun createAndroidOffscreenDriver(root: ViewGroup): KaTeXOffscreenDriver? {
        if (wholeDocumentDrawEnabled.compareAndSet(false, true)) {
            runCatching { WebView.enableSlowWholeDocumentDraw() }
        }
        return runCatching { AndroidKaTeXWebViewDriver(root) }
            .onFailure { Log.w(KATEX_LOG_TAG, "OFFSCREEN_WEBVIEW_CREATE_FAILED:${it.javaClass.simpleName}") }
            .getOrNull()
    }

    private fun attachDisposeOnDetach(root: ViewGroup, renderer: QueuedMathFormulaRenderer) {
        root.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit

                override fun onViewDetachedFromWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    synchronized(byRoot) {
                        if (byRoot[root] === renderer) byRoot.remove(root)
                    }
                    renderer.dispose()
                }
            },
        )
    }
}

private object UnavailableMathRenderer : MathFormulaRenderer {
    override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
    override suspend fun render(request: MathRenderRequest): MathRenderOutcome = MathRenderOutcome.Unavailable
}

/**
 * 1×1 透明无交互离屏宿主：不影响父窗口尺寸（尤其是数字助手自适应高度），
 * 同时将内部的唯一共享 WebView 按当前公式精确像素尺寸布局以完成光栅化抓图。
 */
private class OffscreenMathWebViewHost(context: Context) : FrameLayout(context) {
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

/**
 * 单个复用离屏 KaTeX WebView 驱动：
 * 首次加载常驻壳页面后，所有公式串行通过 JS 原地重排并抓取精确尺寸透明位图。
 */
internal class AndroidKaTeXWebViewDriver(
    private val rootContainer: ViewGroup,
) : KaTeXOffscreenDriver {

    private data class ActiveJob(
        val id: Long,
        val request: MathRenderRequest,
        val onSuccess: (ImageBitmap, IntSize) -> Unit,
        val onFailure: () -> Unit,
        var cancelled: Boolean = false,
        var fontPolls: Int = 0,
        var blankRetries: Int = 0,
    )

    private val host = OffscreenMathWebViewHost(rootContainer.context)
    private val webView: WebView = createSharedOffscreenKaTeXWebView(rootContainer.context) { onHostPageReady() }
    private var hostReady = false
    private var disposed = false
    private var nextJobId = 1L
    private var activeJob: ActiveJob? = null
    private var pendingRunnable: Runnable? = null

    init {
        host.addView(webView, FrameLayout.LayoutParams(host.targetWidthPx, host.targetHeightPx))
        rootContainer.addView(host, ViewGroup.LayoutParams(1, 1))
        webView.loadDataWithBaseURL(KATEX_OFFSCREEN_ASSET_BASE, buildKaTeXHostHtml(), "text/html", "utf-8", null)
    }

    override fun render(
        request: MathRenderRequest,
        onSuccess: (bitmap: ImageBitmap, size: IntSize) -> Unit,
        onFailure: () -> Unit,
    ): () -> Unit {
        val job = ActiveJob(nextJobId++, request, onSuccess, onFailure)
        if (disposed) {
            onFailure()
            return {}
        }
        clearPendingRunnable()
        activeJob = job
        if (hostReady) {
            dispatchRenderScript(job)
        }
        return { cancelJob(job) }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        clearPendingRunnable()
        activeJob?.cancelled = true
        activeJob = null
        runCatching { webView.stopLoading() }
        (host.parent as? ViewGroup)?.removeView(host)
        host.removeAllViews()
        runCatching { webView.destroy() }
    }

    private fun onHostPageReady() {
        if (disposed) return
        hostReady = true
        val job = activeJob ?: return
        if (!job.cancelled) dispatchRenderScript(job)
    }

    private fun dispatchRenderScript(job: ActiveJob) {
        if (!isJobCurrent(job)) return
        val key = job.request.key
        val script = buildKaTeXRenderScript(
            latex = key.latex,
            displayMode = key.displayMode,
            cssFontPx = job.request.cssFontPx,
            textColorArgb = key.textColorArgb,
        )
        runCatching {
            webView.evaluateJavascript(script) { raw -> handleMeasurement(job, raw) }
        }.onFailure { failJob(job) }
    }

    private fun handleMeasurement(job: ActiveJob, raw: String?) {
        if (!isJobCurrent(job)) return
        val measurement = parseMathHostMeasurement(raw)
        if (measurement == null || measurement.failed) {
            failJob(job)
            return
        }
        if (!measurement.fontsReady && job.fontPolls < MAX_FONT_POLL_ATTEMPTS) {
            job.fontPolls++
            postForJob(job, FONT_POLL_DELAY_MS) { pollHostState(job) }
            return
        }
        val size = measurement.toPhysicalSize(job.request.density)
        if (!isWithinBitmapLimits(size)) {
            failJob(job)
            return
        }
        resizeAndCapture(job, size)
    }

    private fun pollHostState(job: ActiveJob) {
        if (!isJobCurrent(job)) return
        runCatching {
            webView.evaluateJavascript(KATEX_HOST_STATE_SCRIPT) { raw -> handleMeasurement(job, raw) }
        }.onFailure { failJob(job) }
    }

    private fun resizeAndCapture(job: ActiveJob, size: IntSize) {
        if (!isJobCurrent(job)) return
        host.targetWidthPx = size.width
        host.targetHeightPx = size.height
        webView.scrollTo(0, 0)
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(size.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(size.height, View.MeasureSpec.EXACTLY),
        )
        webView.layout(0, 0, size.width, size.height)
        webView.postVisualStateCallback(
            job.id,
            object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (!isJobCurrent(job)) return
                    captureBitmap(job, size)
                }
            },
        )
    }

    private fun captureBitmap(job: ActiveJob, size: IntSize) {
        val bitmap = runCatching {
            Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888).also { target ->
                webView.draw(Canvas(target))
            }
        }.getOrNull()
        if (bitmap == null) {
            failJob(job)
            return
        }
        if (!bitmapHasVisiblePixels(bitmap)) {
            bitmap.recycle()
            if (job.blankRetries < MAX_BLANK_CAPTURE_RETRIES) {
                job.blankRetries++
                postForJob(job, BLANK_RETRY_DELAY_MS) { resizeAndCapture(job, size) }
            } else {
                failJob(job)
            }
            return
        }
        if (!isJobCurrent(job)) {
            bitmap.recycle()
            return
        }
        activeJob = null
        job.onSuccess(bitmap.asImageBitmap(), size)
    }

    private fun cancelJob(job: ActiveJob) {
        job.cancelled = true
        if (activeJob === job) {
            clearPendingRunnable()
            activeJob = null
        }
    }

    private fun failJob(job: ActiveJob) {
        if (!isJobCurrent(job)) return
        clearPendingRunnable()
        activeJob = null
        job.onFailure()
    }

    private fun isJobCurrent(job: ActiveJob): Boolean = !disposed && !job.cancelled && activeJob === job

    private fun postForJob(job: ActiveJob, delayMs: Long, action: () -> Unit) {
        clearPendingRunnable()
        val runnable = Runnable {
            pendingRunnable = null
            if (isJobCurrent(job)) action()
        }
        pendingRunnable = runnable
        webView.postDelayed(runnable, delayMs)
    }

    private fun clearPendingRunnable() {
        pendingRunnable?.let { webView.removeCallbacks(it) }
        pendingRunnable = null
    }
}

private fun isWithinBitmapLimits(size: IntSize): Boolean =
    size.width in 1..MAX_MATH_BITMAP_WIDTH_PX &&
        size.height in 1..MAX_MATH_BITMAP_HEIGHT_PX &&
        size.width.toLong() * size.height.toLong() <= MAX_MATH_BITMAP_PIXELS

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

@SuppressLint("SetJavaScriptEnabled")
private fun createSharedOffscreenKaTeXWebView(
    context: Context,
    onPageFinished: () -> Unit,
): WebView {
    val webView = WebView(context)
    return runCatching {
        configureSecureKaTeXWebView(webView, onPageFinished)
        webView
    }.onFailure { runCatching { webView.destroy() } }.getOrThrow()
}

@SuppressLint("SetJavaScriptEnabled")
private fun configureSecureKaTeXWebView(webView: WebView, onPageFinished: () -> Unit) {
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
    }
}
