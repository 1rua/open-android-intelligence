package com.openandroidintelligence.conversation.workbench

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt

/**
 * 页面加载完成后的测量时点（毫秒，相对 `onPageFinished`）。
 *
 * 字体是异步加载的：首帧测到的尺寸可能偏小，等 `document.fonts.ready` 之后要再测一次，
 * 因此安排多次轮询，取「最后一次非零的自然尺寸 + 历史最大的文档滚动尺寸」。
 */
private val MATH_MEASURE_DELAYS_MS = longArrayOf(0L, 80L, 180L, 320L, 600L, 1_000L, 1_600L, 2_400L, 3_200L, 3_800L)

private const val MARKDOWN_MATH_ASSET_BASE_PATH = "file:///android_asset/katex/"

/** 读取 KaTeX 页面内部测量状态的最小脚本；页面未就绪时返回空串。 */
private const val MATH_MEASURE_SCRIPT = "window.__oaiMathMeasure ? window.__oaiMathMeasure() : ''"

@Composable
internal fun InlineMathWebView(host: KaTeXWebViewHost, html: String, modifier: Modifier) {
    key(host) {
        AndroidView(
            factory = { context -> FrameLayout(context).also { container -> host.attachInline(container, html) } },
            modifier = modifier,
        )
    }
}

@Composable
internal fun MathWebView(host: KaTeXWebViewHost, html: String) {
    key(host) {
        AndroidView(
            factory = { host.webView.also { host.loadDataWithBaseURL(html) } },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * 一次 WebView 测量结果：自然尺寸（`#math` 盒子自身）与文档滚动尺寸（兜底参考）。
 * 单位都是 WebView CSS 像素。
 */
internal data class MathMeasurement(
    val natural: IntSize,
    val document: IntSize,
    val failed: Boolean,
    val contentBounds: Rect? = null,
)

/**
 * 解析 `evaluateJavascript` 回传的 `"nw,nh,sw,sh,failed"`。
 *
 * `evaluateJavascript` 返回的是 JSON 编码后的字符串（带外层引号），这里剥掉引号后按逗号切分。
 * 非数字、字段不足或空值一律返回 null，调用方视为「还没测到」。
 */
internal fun parseMathMeasurement(raw: String?): MathMeasurement? {
    val parts = raw?.trim()?.removeSurrounding("\"")?.split(',') ?: return null
    if (parts.size < 5) return null
    val naturalWidth = parts[0].trim().toIntOrNull() ?: return null
    val naturalHeight = parts[1].trim().toIntOrNull() ?: return null
    val documentWidth = parts[2].trim().toIntOrNull() ?: return null
    val documentHeight = parts[3].trim().toIntOrNull() ?: return null
    return MathMeasurement(
        natural = IntSize(naturalWidth, naturalHeight),
        document = IntSize(documentWidth, documentHeight),
        failed = parts[4].trim() == "1",
        contentBounds = parseMathContentBounds(parts),
    )
}

private fun parseMathContentBounds(parts: List<String>): Rect? {
    if (parts.size < 9) return null
    val (left, top, width, height) = parts.subList(5, 9).map { part ->
        part.trim().toFloatOrNull()?.takeIf(Float::isFinite) ?: return null
    }
    if (width <= 0f || height <= 0f) return null
    return Rect(left, top, left + width, top + height)
}

/** 优先用自然尺寸（不受 viewport 大小让位），测不到时退回文档滚动尺寸。 */
internal fun MathMeasurement.toPhysicalSize(density: Float): IntSize {
    val cssWidth = if (natural.width > 0) natural.width else document.width
    val cssHeight = if (natural.height > 0) natural.height else document.height
    return IntSize(
        (cssWidth * density).roundToInt().coerceAtLeast(0),
        (cssHeight * density).roundToInt().coerceAtLeast(0),
    )
}

/**
 * 创建并持有一个仅用于公式渲染的 WebView。
 *
 * `onPageFinished` 之后按 [MATH_MEASURE_DELAYS_MS] 多次轮询尺寸（字体加载会改变排版），
 * 页面内不会回调原生：所有通信都是 Kotlin 主动 `evaluateJavascript`。
 */
internal class KaTeXWebViewHost(context: Context) {

    var onMeasurement: ((MathMeasurement) -> Unit)? = null
    var onUnavailable: (() -> Unit)? = null

    val webView: WebView = createKaTeXWebView(context) { scheduleMeasurements() }

    private var disposed = false
    private var lastLoadedHtml: String? = null
    private val measureRunnable = Runnable { measureOnce() }

    init {
        // WebView 内的横向滚动不经过 Compose 坐标回调；滚动后重新读取实际字形在视口内的位置。
        webView.setOnScrollChangeListener { _, _, _, _, _ -> measureOnce() }
        webView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) measureOnce()
        }
    }

    fun loadDataWithBaseURL(html: String) {
        if (disposed || html == lastLoadedHtml) return
        lastLoadedHtml = html
        webView.loadDataWithBaseURL(MARKDOWN_MATH_ASSET_BASE_PATH, html, "text/html", "utf-8", null)
    }

    fun attachInline(container: FrameLayout, html: String) {
        // 前一个公式退回正文时，后一个公式可能换占位。容器随占位销毁，视图随公式复用。
        (webView.parent as? ViewGroup)?.removeView(webView)
        container.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loadDataWithBaseURL(html)
    }

    private fun scheduleMeasurements() {
        if (disposed) return
        for (delayMs in MATH_MEASURE_DELAYS_MS) {
            webView.postDelayed(measureRunnable, delayMs)
        }
    }

    private fun measureOnce() {
        if (disposed) return
        runCatching {
            webView.evaluateJavascript(MATH_MEASURE_SCRIPT) { raw ->
                if (disposed) return@evaluateJavascript
                val measurement = parseMathMeasurement(raw) ?: return@evaluateJavascript
                if (measurement.failed) {
                    onUnavailable?.invoke()
                } else {
                    onMeasurement?.invoke(measurement)
                }
            }
        }.onFailure {
            onUnavailable?.invoke()
        }
    }

    /** 解绑视图、取消待执行的测量并销毁 WebView；重复调用是安全的。 */
    fun dispose() {
        if (disposed) return
        disposed = true
        onMeasurement = null
        onUnavailable = null
        webView.removeCallbacks(measureRunnable)
        runCatching { webView.stopLoading() }
        (webView.parent as? ViewGroup)?.removeView(webView)
        runCatching { webView.destroy() }
    }
}

/**
 * 记住一个公式 WebView 会话：html（含 latex/颜色/字号）变化时重建，离开组合时销毁。
 */
@Composable
internal fun rememberKaTeXWebViewSession(
    html: String,
    onMeasurement: (MathMeasurement) -> Unit,
    onUnavailable: () -> Unit,
): KaTeXWebViewHost? {
    val context = LocalContext.current
    val currentOnMeasurement by rememberUpdatedState(onMeasurement)
    val currentOnUnavailable by rememberUpdatedState(onUnavailable)
    val host = remember(context, html) {
        runCatching { KaTeXWebViewHost(context) }
            .onFailure { Log.w("OaiMarkdownMath", "WEBVIEW_CREATE_FAILED:${it.javaClass.simpleName}") }
            .getOrNull()
    }
    DisposableEffect(host) {
        onDispose { host?.dispose() }
    }
    SideEffect {
        host?.onMeasurement = { currentOnMeasurement(it) }
        host?.onUnavailable = { currentOnUnavailable() }
    }
    return host
}

/**
 * 只加载本地资源、不能联网、不能跳转的公式 WebView。
 *
 * - `blockNetworkLoads = true`：从系统层面禁止 WebView 发起网络请求；
 * - `allowFileAccess = false` / `allowContentAccess = false`：不开放文件系统，只读 assets；
 * - 所有 URL 跳转一律拦截，且不注册 `JavascriptInterface`；
 * - 关闭滚动条、缩放、长按选择与焦点，触摸只用于横向查看超宽公式。
 */
@SuppressLint("SetJavaScriptEnabled")
private fun createKaTeXWebView(context: Context, onPageFinished: () -> Unit): WebView {
    val webView = WebView(context)
    return runCatching {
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
            // assets 在 allowFileAccess=false 下仍可通过 file:///android_asset 读取；
            // 关闭文件系统访问与 file URL 跨源访问，进一步收窄攻击面。
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            blockNetworkLoads = true
            blockNetworkImage = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            loadWithOverviewMode = false
            // 必须启用 wide viewport：否则 WebView 不认页面里的 viewport meta，
            // 会把布局视口当成物理像素再整体缩到 1/density（实测 visualViewport.scale≈0.381），
            // 公式就会比正文字号小一半以上。启用后 1 CSS px = 1dp，测量再乘 density 即物理像素。
            useWideViewPort = true
            textZoom = 100
            domStorageEnabled = false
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

            override fun onPageFinished(view: WebView, url: String) {
                onPageFinished()
            }
        }
        webView
    }.onFailure { runCatching { webView.destroy() } }.getOrThrow()
}
