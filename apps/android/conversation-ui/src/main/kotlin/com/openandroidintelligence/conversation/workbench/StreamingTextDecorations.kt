package com.openandroidintelligence.conversation.workbench

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest

/** 一个可见推进批次。文字进度由宿主负责，绘制与触觉副作用在此解耦。 */
data class StreamingTextPresentation(
    val batchId: Long,
    val sourceRevealStart: Int,
    val sourceRevealEnd: Int,
    val active: Boolean,
    val reduceMotion: Boolean,
    val onVisibleAdvance: (Long) -> Unit = {},
    val hapticSourceRanges: List<IntRange>? = null,
)

internal val LocalStreamingMarkdownDocument = staticCompositionLocalOf<StreamingMarkdownDocument?> { null }
internal val LocalStreamingTextPresentation = staticCompositionLocalOf<StreamingTextPresentation?> { null }
internal val LocalStreamingDecoration = staticCompositionLocalOf<StreamingDecorationState?> { null }
internal val LocalMarkdownBlockSource = staticCompositionLocalOf<MarkdownSourceText?> { null }
internal val LocalMarkdownLeafSource = staticCompositionLocalOf<MarkdownSourceText?> { null }

private const val TextFadeMillis = 165L
private const val CursorTrailMillis = 160L
private const val MaximumFadeBatches = 8
// 单帧补回大段文字时直接绘制，避免多段同时创建离屏图层并在下一帧重绘。
private const val MaximumFadeLength = 128
private val StreamingTextPresentation.largeBatch get() = sourceRevealEnd - sourceRevealStart > MaximumFadeLength

internal data class StreamingFadeBatch(val id: Long, val sourceStart: Int, val sourceEnd: Int, val enteredAt: Long)
internal data class StreamingTextLayout(
    val sourceEnd: Int,
    val coordinates: LayoutCoordinates,
    val cursor: Rect,
    val visibleRanges: List<Rect>,
    val batchId: Long,
)

/** 绘制帧只更新本状态，不读取或重新解析 Markdown。 */
@Stable
internal class StreamingDecorationState {
    // 回调每次组合都可能换实例；它不属于可观察绘制事实，不能靠整个 data class 的
    // equals 驱动重组。批次/终态/布局变化统一通过 invalidation 使 Canvas 失效。
    var presentation: StreamingTextPresentation = StreamingTextPresentation(0, 0, 0, false, false)
    var document: StreamingMarkdownDocument? = null
    var container: LayoutCoordinates? = null
    val batches = ArrayList<StreamingFadeBatch>(MaximumFadeBatches)
    private val layouts = LinkedHashMap<Any, StreamingTextLayout>()
    private val placements = mutableMapOf<Any, Offset>()
    var invalidation by mutableIntStateOf(0)
        private set
    var frameMillis by mutableLongStateOf(0L)
    var cursorPosition: Offset? = null
    var cursorVelocity = Offset.Zero
    var trailOrigin: Offset? = null
    var trailStarted = 0L
    var previousTarget: Offset? = null
    var previousBatch = Long.MIN_VALUE
    var pendingHapticBatch by mutableLongStateOf(Long.MIN_VALUE)
        private set
    private var notifiedBatch = Long.MIN_VALUE
    private var batchEnteredAt = 0L

    fun currentClockMillis(): Long = maxOf(SystemClock.uptimeMillis(), frameMillis)

    fun update(document: StreamingMarkdownDocument, next: StreamingTextPresentation) {
        this.document = document
        val changed = next.batchId != presentation.batchId
        val changedPolicy = next.active != presentation.active || next.reduceMotion != presentation.reduceMotion
        presentation = next
        if (changed) {
            batchEnteredAt = currentClockMillis()
            pendingHapticBatch = next.batchId
        }
        if (changed) updateFadeBatches(next)
        if (!next.active) trailOrigin = null
        if (next.reduceMotion) {
            batches.clear()
            trailOrigin = null
        }
        if (changed || changedPolicy) invalidation++
    }

    private fun updateFadeBatches(next: StreamingTextPresentation) {
        if (next.largeBatch) {
            batches.clear()
            return
        }
        if (next.sourceRevealEnd <= next.sourceRevealStart) {
            // 权威改写的批次没有新增范围：旧透明度和坐标不可投射到更正后的正文。
            batches.clear()
            cursorPosition = null
            previousTarget = null
            cursorVelocity = Offset.Zero
            trailOrigin = null
        }
        if (next.sourceRevealEnd > next.sourceRevealStart && !next.reduceMotion) {
            batches.add(StreamingFadeBatch(next.batchId, next.sourceRevealStart, next.sourceRevealEnd, batchEnteredAt))
            if (batches.size > MaximumFadeBatches) {
                val first = batches.removeAt(0)
                val second = batches.removeAt(0)
                batches.add(0, second.copy(sourceStart = minOf(first.sourceStart, second.sourceStart),
                    enteredAt = minOf(first.enteredAt, second.enteredAt)))
            }
        }
    }

    fun register(key: Any, layout: StreamingTextLayout) {
        val host = container?.takeIf { it.isAttached }
        val origin = if (host != null && layout.coordinates.isAttached) {
            host.localPositionOf(layout.coordinates, Offset.Zero)
        } else Offset.Zero
        val oldOrigin = placements.put(key, origin)
        val old = layouts.put(key, layout)
        if (old == null || old.sourceEnd != layout.sourceEnd || old.coordinates !== layout.coordinates ||
            old.cursor != layout.cursor || old.visibleRanges != layout.visibleRanges || old.batchId != layout.batchId ||
            oldOrigin != origin) invalidation++
    }

    fun positionContainer(coordinates: LayoutCoordinates) {
        container = coordinates
    }

    fun unregister(key: Any) {
        placements.remove(key)
        if (layouts.remove(key) != null) invalidation++
    }

    fun expireFades() { invalidation++ }

    /** 推进批次仅判定一次可见性；首帧不可见就丢弃，之后滚动或重排不能补震。 */
    fun consumeVisibleBatch(batchId: Long) {
        val current = presentation
        if (batchId != current.batchId || batchId == notifiedBatch) return
        notifiedBatch = batchId
        if (current.sourceRevealEnd <= current.sourceRevealStart ||
            currentClockMillis() - batchEnteredAt > 200L) return
        val host = container?.takeIf { it.isAttached } ?: return
        val window = host.boundsInWindow()
        if (window.width <= 0f || window.height <= 0f) return
        val visible = layouts.values.any { visibleIn(it, batchId, window) }
        if (visible) current.onVisibleAdvance(batchId)
    }

    private fun visibleIn(layout: StreamingTextLayout, batchId: Long, window: Rect): Boolean =
        layout.batchId == batchId && layout.coordinates.isAttached && layout.visibleRanges.any { rect ->
                val topLeft = layout.coordinates.localToWindow(rect.topLeft)
                val bottomRight = layout.coordinates.localToWindow(rect.bottomRight)
                val actual = Rect(topLeft, bottomRight)
                actual.overlaps(window) && actual.width > 0f && actual.height > 0f
            }

    fun target(): Pair<Offset, Float>? {
        val host = container?.takeIf { it.isAttached } ?: return null
        // 叶节点上报完整消息的原文位置，按来源顺序选尾端；表格和双向文本都不能按屏幕坐标排序。
        val last = layouts.values.filter { it.coordinates.isAttached }.maxByOrNull { it.sourceEnd } ?: return null
        val origin = host.localPositionOf(last.coordinates, last.cursor.topLeft)
        return origin to last.cursor.height.coerceAtLeast(1f)
    }

    fun hasAnimation(now: Long): Boolean = !presentation.reduceMotion &&
        (batches.any { now - it.enteredAt < TextFadeMillis } ||
            trailOrigin != null && now - trailStarted < CursorTrailMillis ||
            previousTarget?.let { cursorPosition?.let { position -> (it - position).getDistance() > 0.15f } } == true)
}

/**
 * 在消息正文内部放置唯一绘制层；内容可使用 document.blocks 的任意子列表。
 * 源文、AST 与来源图属于同一个解析结果，不能由文本相似度猜测节点身份。
 */
@Composable
fun StreamingMarkdownContainer(
    sourceText: String,
    presentation: StreamingTextPresentation,
    modifier: Modifier = Modifier,
    document: StreamingMarkdownDocument? = null,
    content: @Composable () -> Unit,
) {
    val resolved = document ?: rememberStreamingMarkdownDocument(sourceText)
    val state = remember { StreamingDecorationState() }
    val latestCallback = rememberUpdatedState(presentation.onVisibleAdvance)
    val next = presentation.copy(onVisibleAdvance = { latestCallback.value(it) })
    SideEffect { state.update(resolved, next) }
    val primary = MaterialTheme.colorScheme.primary
    val lineWidth = with(androidx.compose.ui.platform.LocalDensity.current) { 1.5.dp.toPx() }
    // 一个可取消收集器在下一帧使用已经提交的真实布局判定本批次，完全离屏也会消费丢弃。
    // register/positionContainer 仅更新布局，不积压等待滚入视口的触觉事件。
    LaunchedEffect(state) {
        snapshotFlow { state.pendingHapticBatch }.collectLatest { batch ->
            if (batch != Long.MIN_VALUE) withFrameNanos { state.consumeVisibleBatch(batch) }
        }
    }
    CursorFrames(state, presentation, lineWidth)
    CompositionLocalProvider(
        LocalStreamingDecoration provides state,
        LocalStreamingMarkdownDocument provides resolved,
        LocalStreamingTextPresentation provides next,
    ) {
        Box(
            modifier.onGloballyPositioned {
                state.positionContainer(it)
            }.drawWithContent {
                drawStreamingCursor(state, primary, lineWidth)
            },
        ) { content() }
    }
}

@Composable
private fun CursorFrames(state: StreamingDecorationState, presentation: StreamingTextPresentation, lineWidth: Float) {
    val epoch = state.invalidation
    LaunchedEffect(state, epoch, presentation.active, presentation.reduceMotion) {
        if (!presentation.active && state.batches.isEmpty()) return@LaunchedEffect
        var previousTime = 0L
        do {
            withFrameNanos { frame ->
                val wallNow = SystemClock.uptimeMillis()
                val frameDelta = if (previousTime == 0L) 0L else ((frame - previousTime) / 1_000_000L).coerceIn(0L, 100L)
                val now = maxOf(wallNow, state.frameMillis + frameDelta)
                updateTarget(state, presentation, lineWidth, previousTime, frame, now)
                previousTime = frame
                state.frameMillis = now
                if (state.batches.removeAll { now - it.enteredAt >= TextFadeMillis }) state.expireFades()
                if (now - state.trailStarted >= CursorTrailMillis) state.trailOrigin = null
            }
        } while (state.hasAnimation(state.currentClockMillis()))
    }
}

private fun updateTarget(
    state: StreamingDecorationState, presentation: StreamingTextPresentation, lineWidth: Float,
    previousTime: Long, frame: Long, now: Long,
) {
    val target = state.target()?.first
    val current = state.cursorPosition
    val changedText = state.previousBatch != state.presentation.batchId
    if (target != null) {
        val dt = if (previousTime == 0L) 1f / 60f else ((frame - previousTime) / 1_000_000_000f).coerceIn(0f, 0.032f)
        val oldTarget = state.previousTarget
        val layoutChanged = oldTarget != null && !changedText && (target - oldTarget).getDistance() > 0.5f
        val distant = current != null && (target - current).getDistance() > 96f
        if (current == null || presentation.reduceMotion || layoutChanged) {
            state.cursorPosition = target
            state.cursorVelocity = Offset.Zero
            state.trailOrigin = null
        } else {
            interpolateCursor(state, current, target, changedText, lineWidth, dt, now, oldTarget, distant)
        }
        state.previousTarget = target
        state.previousBatch = state.presentation.batchId
    }
}

private fun interpolateCursor(
    state: StreamingDecorationState, current: Offset, target: Offset, changedText: Boolean,
    lineWidth: Float, dt: Float, now: Long, oldTarget: Offset?, distant: Boolean,
) {
    if (changedText && oldTarget != null && (target - oldTarget).getDistance() > 0.25f) {
        // 换行允许光标继续插值，轨迹仅留在目标附近，绝不横贯整条气泡。
        state.trailOrigin = if (distant) target + Offset(-lineWidth * 4, 0f) else current
        state.trailStarted = now
    }
    val stiffness = 500f
    val damping = 38f
    val acceleration = (target - current) * stiffness - state.cursorVelocity * damping
    state.cursorVelocity += acceleration * dt
    state.cursorPosition = current + state.cursorVelocity * dt
}

private fun androidx.compose.ui.graphics.drawscope.ContentDrawScope.drawStreamingCursor(
    state: StreamingDecorationState, primary: androidx.compose.ui.graphics.Color, lineWidth: Float,
) {
    drawContent()
    // 连续推进时下一帧可能已换批次，直接用刚画完的布局判定可见性。离屏批次仍由帧回调丢弃。
    state.consumeVisibleBatch(state.presentation.batchId)
    state.invalidation
    state.frameMillis
    if (!state.presentation.active) return
    val target = state.target() ?: return
    val position = if (state.presentation.reduceMotion) target.first else state.cursorPosition ?: target.first
    val height = target.second
    val trail = state.trailOrigin
    if (trail != null && !state.presentation.reduceMotion) {
        val age = ((state.currentClockMillis() - state.trailStarted).toFloat() / CursorTrailMillis).coerceIn(0f, 1f)
        val distance = position - trail
        val scale = minOf(1f, height * 2.5f / distance.getDistance().coerceAtLeast(1f))
        val start = position - distance * scale * (1f - age)
        drawLine(primary.copy(alpha = 0.20f * (1f - age)), start + Offset(0f, height * 0.5f),
            position + Offset(0f, height * 0.5f), strokeWidth = lineWidth * (1f + (1f - age)))
    }
    drawLine(primary, position, position + Offset(0f, height), strokeWidth = lineWidth)
}

internal fun sourceOffsetsFor(result: MarkdownInlineResult, source: MarkdownSourceText?): IntArray =
    IntArray(result.annotated.length) { index ->
        // 内联公式由自身真实组件边界参与渐入和触觉；父 Text 不能重复处理占位替代文本。
        if (result.inlineMath.any { index in it.start until it.end }) return@IntArray -1
        val local = result.sourceOffsets.getOrNull(index) ?: index
        source?.offsets?.getOrNull(local) ?: -1
    }

/** 公式作为一个实际测量的绘制对象，测量变化只更新坐标，不生成新的文字推进。 */
@Composable
internal fun streamingAtomicModifier(
    source: MarkdownSourceText?,
    modifier: Modifier,
    measured: Boolean = true,
    contentBounds: Rect? = null,
): Modifier {
    val state = LocalStreamingDecoration.current ?: return modifier
    if (source == null) return modifier
    val key = remember { Any() }
    val progress = LocalStreamingTextPresentation.current ?: state.presentation
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    fun publish() {
        val position = coordinates?.takeIf { it.isAttached } ?: return
        if (!measured) return
        val width = position.size.width.toFloat()
        val height = position.size.height.toFloat()
        val bounds = contentBounds ?: Rect(0f, 0f, width, height)
        // 公式内容后续增长仍是可见推进；只消费 LaTeX 正文映射，不因闭合定界符或测量回调补震。
        val added = newlyVisible(source, progress)
        state.register(key, StreamingTextLayout(
            source.end, position, Rect(bounds.right, bounds.top, bounds.right + 1f, bounds.bottom),
            if (added) listOf(bounds) else emptyList(), progress.batchId,
        ))
    }
    SideEffect { publish() }
    DisposableEffect(state, key) { onDispose { state.unregister(key) } }
    return modifier.onGloballyPositioned { coordinates = it; publish() }.graphicsLayer {
        state.invalidation
        state.frameMillis
        alpha = atomicAlpha(state, source.start)
    }
}

private fun newlyVisible(source: MarkdownSourceText, progress: StreamingTextPresentation): Boolean {
    val liveRanges = progress.hapticSourceRanges ?: listOf(progress.sourceRevealStart until progress.sourceRevealEnd)
    return source.text.indices.any { index ->
        !source.text[index].isWhitespace() && liveRanges.any { source.offsets[index] in it }
    }
}

private fun atomicAlpha(state: StreamingDecorationState, start: Int): Float {
    val batch = state.batches.lastOrNull { start in it.sourceStart until it.sourceEnd }
    if (state.presentation.reduceMotion || batch == null) return 1f
    val age = ((state.currentClockMillis() - batch.enteredAt).toFloat() / TextFadeMillis).coerceIn(0f, 1f)
    return fadeOpacity(batch, age)
}

// 让首字立即可辨，后续文字沿已确认的预览曲线由浅到深，首尾都平缓。
private fun fadeOpacity(batch: StreamingFadeBatch, age: Float): Float {
    val initial = if (batch.sourceStart == 0) 0.5f else 0.085f
    return initial + (1f - initial) * age * age * (3f - 2f * age)
}

/** 已排版 Text 的唯一范围绘制器：保留原 Text 的选择、链接和无障碍节点。 */
@Composable
internal fun streamingTextModifier(
    text: String,
    sourceOffsets: IntArray,
    modifier: Modifier,
    onLayout: (TextLayoutResult) -> Unit = {},
): Pair<Modifier, (TextLayoutResult) -> Unit> {
    val state = LocalStreamingDecoration.current ?: return modifier to onLayout
    val key = remember { Any() }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val current = LocalStreamingTextPresentation.current ?: state.presentation
    val activeRanges = remember(text, sourceOffsets, current.batchId, current.hapticSourceRanges) {
        (current.hapticSourceRanges ?: listOf(current.sourceRevealStart until current.sourceRevealEnd)).flatMap {
            visibleSourceRanges(text, sourceOffsets, it.first, it.last + 1)
        }
    }
    fun publish() {
        registerTextLayout(state, layout, coordinates, text, sourceOffsets, key, activeRanges, current)
    }
    SideEffect { publish() }
    DisposableEffect(state, key) { onDispose { state.unregister(key) } }
    // 路径只在文字布局或批次变化时生成；动画帧只读取透明度，不重扫全文或重建 AnnotatedString。
    val fadingPaths = remember(text, sourceOffsets, layout) { mutableMapOf<StreamingFadeBatch, List<Path>>() }
    val layoutModifier = modifier.onGloballyPositioned { coordinates = it; publish() }
    val needsFadeLayer = needsFade(state, sourceOffsets, current)
    // DstOut 只读取掩码的透明度，颜色沿用主题的遮罩角色。
    val mask = MaterialTheme.colorScheme.scrim
    val decorated = if (!needsFadeLayer) layoutModifier else fadeText(
        state, layoutModifier, { layout }, text, sourceOffsets, fadingPaths, mask,
    )
    return decorated to { measured -> layout = measured; onLayout(measured); publish() }
}

private fun registerTextLayout(
    state: StreamingDecorationState, layout: TextLayoutResult?, coordinates: LayoutCoordinates?,
    text: String, sourceOffsets: IntArray, key: Any, activeRanges: List<IntRange>, current: StreamingTextPresentation,
) {
    val measured = layout ?: return
    val position = coordinates ?: return
    if (!position.isAttached) return
    if (measured.layoutInput.text.text != text) return
    val cursor = measured.getCursorRect(text.length.coerceAtMost(measured.layoutInput.text.length))
    state.register(key, StreamingTextLayout(sourceOffsets.maxOrNull() ?: -1, position, cursor,
        activeRanges.map { measured.getPathForRange(it.first, it.last + 1).getBounds() }, current.batchId))
}

private fun needsFade(state: StreamingDecorationState, sourceOffsets: IntArray, current: StreamingTextPresentation): Boolean {
    if (current.reduceMotion || current.largeBatch) return false
    val fadeRanges = state.batches.map { it.sourceStart until it.sourceEnd } +
        if (state.presentation.batchId != current.batchId) listOf(current.sourceRevealStart until current.sourceRevealEnd) else emptyList()
    return sourceOffsets.any { offset -> fadeRanges.any { offset in it } }
}

private fun fadeText(
    state: StreamingDecorationState, layoutModifier: Modifier, layout: () -> TextLayoutResult?, text: String,
    sourceOffsets: IntArray, fadingPaths: MutableMap<StreamingFadeBatch, List<Path>>, mask: androidx.compose.ui.graphics.Color,
): Modifier = layoutModifier
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            state.invalidation
            state.frameMillis
            if (state.presentation.reduceMotion) return@drawWithContent
            val measured = layout() ?: return@drawWithContent
            val now = state.currentClockMillis()
            fadingPaths.keys.retainAll(state.batches.toSet())
            state.batches.forEach { batch ->
                val age = ((now - batch.enteredAt).toFloat() / TextFadeMillis).coerceIn(0f, 1f)
                if (age < 1f) {
                    val paths = fadingPaths.getOrPut(batch) {
                        visibleSourceRanges(text, sourceOffsets, batch.sourceStart, batch.sourceEnd).map {
                            measured.getPathForRange(it.first, it.last + 1)
                        }
                    }
                    paths.forEach { path ->
                        drawPath(path, mask.copy(alpha = 1f - fadeOpacity(batch, age)), blendMode = BlendMode.DstOut)
                    }
                }
            }
        }

/** 空白及 Markdown 隐藏语法不会成为触觉事件；同一范围只由真实渲染节点报告。 */
internal fun visibleSourceRanges(text: String, offsets: IntArray, start: Int, end: Int): List<IntRange> {
    if (end <= start) return emptyList()
    val ranges = ArrayList<IntRange>()
    var rangeStart = -1
    for (index in text.indices) {
        val visible = offsets.getOrNull(index)?.let { it in start until end } == true && !text[index].isWhitespace()
        if (visible && rangeStart < 0) rangeStart = index
        if (!visible && rangeStart >= 0) { ranges.add(rangeStart until index); rangeStart = -1 }
    }
    if (rangeStart >= 0) ranges.add(rangeStart until text.length)
    return ranges
}
