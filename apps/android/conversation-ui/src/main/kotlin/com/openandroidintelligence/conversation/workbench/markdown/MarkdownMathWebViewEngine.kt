package com.openandroidintelligence.conversation.workbench

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val KATEX_OFFSCREEN_ASSET_BASE = "file:///android_asset/katex/"
private const val MATH_DISK_CACHE_SUBDIR = "markdown_math_cache/v1"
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
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val byRoot = WeakHashMap<ViewGroup, QueuedMathFormulaRenderer>()
    private val wholeDocumentDrawEnabled = AtomicBoolean(false)

    @Volatile
    private var diskCache: FileMathFormulaDiskCache? = null

    fun forView(view: View): MathFormulaRenderer {
        val root = view.rootView as? ViewGroup
            ?: return UnavailableMathRenderer
        synchronized(byRoot) {
            byRoot[root]?.let { return it }
            val disk = ensureDiskCacheLocked(root.context)
            val renderer = QueuedMathFormulaRenderer(
                cache = processCache,
                driverFactory = { onInvalidated -> createAndroidOffscreenDriver(root, onInvalidated) },
                onError = { event, failure ->
                    Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
                },
                diskCache = disk,
                persistScope = persistScope,
                driverDispatcher = Dispatchers.Main.immediate,
            )
            byRoot[root] = renderer
            attachDisposeOnDetach(root, renderer)
            return renderer
        }
    }

    fun warmUp(context: Context) {
        synchronized(byRoot) { ensureDiskCacheLocked(context) }
    }

    fun clearCache() {
        processCache.clear()
        diskCache?.clear()
    }

    private fun ensureDiskCacheLocked(context: Context): FileMathFormulaDiskCache {
        diskCache?.let { return it }
        val appContext = context.applicationContext ?: context
        // 目录路径延迟到 Dispatchers.IO 读写时解析，同时后台预加载轻量尺寸索引，确保主线程零磁盘 I/O。
        return FileMathFormulaDiskCache(
            directoryProvider = { File(appContext.cacheDir, MATH_DISK_CACHE_SUBDIR) },
            deferredCleanupScope = persistScope,
        ).also { created ->
            diskCache = created
            persistScope.launch { created.preloadSizeIndex() }
        }
    }

    fun disposeAll() {
        val renderers = synchronized(byRoot) {
            byRoot.values.toList().also { byRoot.clear() }
        }
        renderers.forEach { it.dispose() }
    }

    private fun createAndroidOffscreenDriver(
        root: ViewGroup,
        onInvalidated: (didCrash: Boolean) -> Unit,
    ): KaTeXOffscreenDriver? {
        // 本应用仅数学公式使用 WebView；启用整页绘制确保 1×1 离屏宿主内超宽公式不被视口裁剪。
        if (wholeDocumentDrawEnabled.compareAndSet(false, true)) {
            guardWebViewPlatformCall("WHOLE_DOCUMENT_DRAW_ENABLE_FAILED", fallback = Unit) {
                WebView.enableSlowWholeDocumentDraw()
            }
        }
        return guardWebViewPlatformCall("OFFSCREEN_WEBVIEW_CREATE_FAILED", fallback = null) {
            AndroidKaTeXWebViewDriver(root, onInvalidated)
        }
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

/** 在工作台或数字助手窗口进入时提前异步预热公式尺寸索引，零主线程磁盘 I/O。 */
fun warmUpMarkdownMathDiskCache(context: Context) {
    SharedKaTeXRendererRegistry.warmUp(context)
}

/** 历史含真实公式消息首次可见布局前短暂等待磁盘尺寸索引就绪，不含公式（如普通美元金额）的消息不等待。 */
@Composable
internal fun rememberMathDiskSizesReady(isStreaming: Boolean, text: String, parsedBlocks: List<TimelineBlock>? = null): Boolean {
    if (isStreaming) return true
    val hasMath = remember(text, parsedBlocks) {
        if (parsedBlocks != null) hasParsedMathInBlocks(parsedBlocks) else hasParsedMathInMarkdown(text)
    }
    if (!hasMath) return true
    val view = LocalView.current
    val renderer = LocalMathFormulaRenderer.current ?: remember(view) { SharedKaTeXRendererRegistry.forView(view) }
    if (!renderer.supportsDiskRestore) return true
    val readyFlow = renderer.sizeIndexReady ?: return true
    val indexReady by readyFlow.collectAsState()
    if (indexReady) return true
    var waitDone by remember(renderer) { mutableStateOf(false) }
    LaunchedEffect(renderer) {
        renderer.awaitSizeIndexReady()
        waitDone = true
    }
    return indexReady || waitDone
}

private val mathProbeColors = MarkdownColors(
    textColor = Color.Unspecified, boldColor = Color.Unspecified, italicColor = Color.Unspecified,
    codeColor = Color.Unspecified, codeBackground = Color.Unspecified, linkColor = Color.Unspecified,
)

private fun hasParsedMathInMarkdown(text: String): Boolean {
    if (text.indexOf('$') < 0 && !text.contains("\\(") && !text.contains("\\[")) return false
    return hasParsedMathInBlocks(MarkdownParser.parse(text))
}

private fun hasParsedMathInBlocks(blocks: List<TimelineBlock>): Boolean = blocks.any(::blockContainsParsedMath)

private fun blockContainsParsedMath(block: TimelineBlock): Boolean = when (block) {
    is TimelineBlock.MathBlock -> block.latex.isNotBlank()
    is TimelineBlock.Paragraph -> hasParsedInlineMath(block.text)
    is TimelineBlock.Heading -> hasParsedInlineMath(block.text)
    is TimelineBlock.Blockquote -> hasParsedMathInBlocks(block.blocks)
    is TimelineBlock.ListBlock -> block.items.any { hasParsedInlineMath(it.text) }
    is TimelineBlock.Table -> block.headers.any(::hasParsedInlineMath) || block.rows.any { row -> row.any(::hasParsedInlineMath) }
    else -> false
}

private fun hasParsedInlineMath(text: String): Boolean {
    if (text.indexOf('$') < 0 && !text.contains("\\(")) return false
    return buildMarkdownInline(text, mathProbeColors).inlineMath.isNotEmpty()
}

/**
 * 单个复用离屏 KaTeX WebView 驱动：
 * 首次加载常驻壳页面后，所有公式串行通过 JS 原地重排并抓取精确尺寸透明位图。
 */
internal class AndroidKaTeXWebViewDriver(
    private val rootContainer: ViewGroup,
    private val onInvalidated: (didCrash: Boolean) -> Unit = {},
) : KaTeXOffscreenDriver {

    private data class ActiveJob(
        val id: Long,
        val request: MathRenderRequest,
        val onSuccess: (ImageBitmap, IntSize) -> Unit,
        val onFailure: (Boolean) -> Unit,
        var cancelled: Boolean = false,
        var fontPolls: Int = 0,
        var blankRetries: Int = 0,
    )

    private val host = OffscreenMathWebViewHost(rootContainer.context)
    private val webView: WebView = createSharedOffscreenKaTeXWebView(
        context = rootContainer.context,
        onPageFinished = { onHostPageReady() },
        onRenderProcessGone = { detail -> handleRenderProcessGone(detail) },
    )
    private var hostReady = false
    private var disposed = false
    private var nextJobId = 1L
    private var activeJob: ActiveJob? = null
    private var pendingRunnable: Runnable? = null

    init {
        val mounted = guardWebViewPlatformCall("OFFSCREEN_WEBVIEW_MOUNT_FAILED", fallback = false) {
            host.addView(webView, FrameLayout.LayoutParams(host.targetWidthPx, host.targetHeightPx))
            rootContainer.addView(host, ViewGroup.LayoutParams(1, 1))
            webView.loadDataWithBaseURL(KATEX_OFFSCREEN_ASSET_BASE, buildKaTeXHostHtml(), "text/html", "utf-8", null)
            true
        }
        if (!mounted) {
            dispose()
            throw IllegalStateException("Offscreen KaTeX WebView mount failed")
        }
    }

    override fun render(
        request: MathRenderRequest,
        onSuccess: (bitmap: ImageBitmap, size: IntSize) -> Unit,
        onFailure: (permanent: Boolean) -> Unit,
    ): () -> Unit {
        val job = ActiveJob(nextJobId++, request, onSuccess, onFailure)
        if (disposed) {
            onFailure(false)
            return {}
        }
        clearPendingRunnable()
        activeJob = job
        if (hostReady) dispatchRenderScript(job)
        return { cancelJob(job) }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        clearPendingRunnable()
        activeJob?.cancelled = true
        activeJob = null
        guardWebViewPlatformCall("WEBVIEW_STOP_FAILED", fallback = Unit) { webView.stopLoading() }
        (host.parent as? ViewGroup)?.removeView(host)
        host.removeAllViews()
        guardWebViewPlatformCall("WEBVIEW_DESTROY_FAILED", fallback = Unit) { webView.destroy() }
    }

    private fun handleRenderProcessGone(detail: RenderProcessGoneDetail): Boolean {
        val didCrash = detail.didCrash()
        Log.w(KATEX_LOG_TAG, "OFFSCREEN_RENDER_PROCESS_GONE:didCrash=$didCrash")
        dispose()
        // 无论忙碌或空闲态渲染进程退出，都必须通知上层清空失效驱动并区分系统回收与真实崩溃。
        onInvalidated(didCrash)
        // 返回 true 阻止系统因离屏 WebView 渲染进程回收而杀死宿主 App 或数字助手进程。
        return true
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
        evaluateJsForJob(job, script) { raw -> handleMeasurement(job, raw) }
    }

    private fun handleMeasurement(job: ActiveJob, raw: String?) {
        if (!isJobCurrent(job)) return
        val measurement = parseMathHostMeasurement(raw)
        if (measurement == null) {
            failJob(job, permanent = false)
            return
        }
        if (measurement.failed) {
            // 仅公式语法错误或 trust 拒绝记为永久失败；KaTeX 未就绪属于暂态错误，不得污染缓存。
            failJob(job, permanent = measurement.isPermanentFailure)
            return
        }
        if (!measurement.fontsReady && job.fontPolls < MAX_FONT_POLL_ATTEMPTS) {
            job.fontPolls++
            postForJob(job, FONT_POLL_DELAY_MS) { pollHostState(job) }
            return
        }
        val plan = computeMathCapturePlan(measurement.toPhysicalSize(job.request.density))
        if (plan == null) {
            failJob(job, permanent = true)
            return
        }
        resizeAndCapture(job, plan)
    }

    private fun pollHostState(job: ActiveJob) {
        if (!isJobCurrent(job)) return
        evaluateJsForJob(job, KATEX_HOST_STATE_SCRIPT) { raw -> handleMeasurement(job, raw) }
    }

    private fun evaluateJsForJob(job: ActiveJob, script: String, onResult: (String?) -> Unit) {
        val dispatched = guardWebViewPlatformCall("WEBVIEW_EVAL_JS_FAILED", fallback = false) {
            webView.evaluateJavascript(script, onResult)
            true
        }
        if (!dispatched) failJob(job, permanent = false)
    }

    private fun resizeAndCapture(job: ActiveJob, plan: MathCapturePlan) {
        if (!isJobCurrent(job)) return
        val layoutSize = plan.displaySize
        host.targetWidthPx = layoutSize.width
        host.targetHeightPx = layoutSize.height
        webView.scrollTo(0, 0)
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(layoutSize.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(layoutSize.height, View.MeasureSpec.EXACTLY),
        )
        webView.layout(0, 0, layoutSize.width, layoutSize.height)
        webView.postVisualStateCallback(
            job.id,
            object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (!isJobCurrent(job)) return
                    captureBitmap(job, plan)
                }
            },
        )
    }

    private fun captureBitmap(job: ActiveJob, plan: MathCapturePlan) {
        val bitmap = drawWebViewToBitmap(plan) ?: run {
            failJob(job, permanent = false)
            return
        }
        if (!bitmapHasVisiblePixels(bitmap)) {
            bitmap.recycle()
            if (job.blankRetries < MAX_BLANK_CAPTURE_RETRIES) {
                job.blankRetries++
                postForJob(job, BLANK_RETRY_DELAY_MS) { resizeAndCapture(job, plan) }
            } else {
                failJob(job, permanent = false)
            }
            return
        }
        if (!isJobCurrent(job)) {
            bitmap.recycle()
            return
        }
        activeJob = null
        job.onSuccess(bitmap.asImageBitmap(), plan.displaySize)
    }

    private fun drawWebViewToBitmap(plan: MathCapturePlan): Bitmap? =
        guardWebViewPlatformCall("OFFSCREEN_BITMAP_DRAW_FAILED", fallback = null) {
            Bitmap.createBitmap(plan.bitmapSize.width, plan.bitmapSize.height, Bitmap.Config.ARGB_8888).also { target ->
                val canvas = Canvas(target)
                if (plan.scale < 1f) canvas.scale(plan.scale, plan.scale)
                webView.draw(canvas)
            }
        }

    private fun cancelJob(job: ActiveJob) {
        job.cancelled = true
        if (activeJob === job) {
            clearPendingRunnable()
            activeJob = null
        }
    }

    private fun failJob(job: ActiveJob, permanent: Boolean) {
        if (!isJobCurrent(job)) return
        clearPendingRunnable()
        activeJob = null
        job.onFailure(permanent)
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
