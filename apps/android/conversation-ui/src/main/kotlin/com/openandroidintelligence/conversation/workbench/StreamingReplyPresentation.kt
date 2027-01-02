package com.openandroidintelligence.conversation.workbench

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.LocalStreamingHapticFeedbackEnabled
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced

/** 宿主自己的生命周期控制呈现，不停止仓储接收、同步或持久化。 */
@Composable
fun rememberStreamingPresentations(
    entries: List<TimelineEntry>,
    owner: Any?,
    enabled: Boolean = true,
    generation: GenerationState? = null,
    readSharedProgress: (() -> ConversationReadingProgress?)? = null,
): StreamingPresentationRegistry {
    val view = LocalView.current
    val registry = remember(owner) { StreamingPresentationRegistry(entries) }
    var foreground by remember(view) { mutableStateOf(view.windowVisibility == View.VISIBLE) }
    DisposableEffect(view, registry) {
        val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle
        fun update() {
            foreground = view.windowVisibility == View.VISIBLE &&
                (lifecycle == null || lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            if (!foreground) registry.hide()
        }
        val listener = LifecycleEventObserver { _, _ -> update() }
        lifecycle?.addObserver(listener)
        val visibilityListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { update() }
        val observer = view.viewTreeObserver
        observer.addOnWindowFocusChangeListener(visibilityListener)
        update()
        onDispose {
            lifecycle?.removeObserver(listener)
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(visibilityListener)
        }
    }
    DisposableEffect(registry) { onDispose { registry.close() } }
    val visible = enabled && foreground
    registry.prepare(entries, visible, readSharedProgress)
    val incoming by rememberUpdatedState(entries to generation)
    LaunchedEffect(registry, visible) {
        // 收到多份快照时，在下一次屏幕刷新取最新进度，连续到达也不重启等待。
        if (!visible) registry.accept(incoming.first, false, 0L, incoming.second)
        else snapshotFlow { incoming }.collect {
            withFrameNanos { now -> registry.accept(incoming.first, true, now, incoming.second) }
        }
    }
    // 只在有待显内容时请求帧。网络空闲、后台和终态排空后不留下循环。
    val pending = registry.hasPending
    LaunchedEffect(registry, visible, pending) {
        if (visible) while (registry.hasPending) {
            withFrameNanos { registry.advance(it) }
        }
    }
    return registry
}

@Composable
internal fun rememberWorkbenchPresentations(
    controller: WorkbenchController, state: WorkbenchUiState, entries: List<TimelineEntry>, reading: TimelineReadingPlayback?,
    loading: Boolean, enabled: Boolean,
): StreamingPresentationRegistry {
    val presentations = rememberStreamingPresentations(entries, Triple(controller, state.activeThreadId, loading),
        enabled = enabled, generation = state.generation, readSharedProgress = { state.activeThreadId?.let(controller::cachedReadingProgress) })
    presentations.reading = reading
    return presentations
}

/** 返回一次性、可丢弃的触觉回调；不排队、不创建每字任务。 */
@Composable
internal fun rememberStreamingHapticAdvance(
    frame: StreamingPresentationFrame, registry: StreamingPresentationRegistry,
): (Long) -> Unit {
    val view = LocalView.current
    val enabled by rememberUpdatedState(LocalStreamingHapticFeedbackEnabled.current)
    val current by rememberUpdatedState(frame)
    val throttle = remember(view) { StreamingHapticThrottle() }
    DisposableEffect(view) { onDispose { throttle.reset() } }
    return remember(view, throttle, registry) {
        { batchId ->
            val value = current
            val fresh = value.batchId == batchId && registry.consumeHaptic(batchId, value)
            if (fresh && enabled && value.hapticEligible &&
                view.isShown && view.hasWindowFocus() && view.isHapticFeedbackEnabled &&
                view.findViewTreeLifecycleOwner()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != false &&
                throttle.shouldTrigger(System.nanoTime(), value.advancedGraphemes.coerceAtLeast(1), true)
            ) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
    }
}

/**
 * 共享正文呈现入口：事实条目保持完整，只有 displayedText 进入 Markdown 叶节点。
 * 普通消息和执行段最终回答都通过它接入，避免列表分组状态被临时吐字影响。
 */
@Composable
internal fun StreamingReplyBody(
    entry: TimelineEntry,
    registry: StreamingPresentationRegistry?,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
    finalOnly: Boolean = false,
    displayKey: String = entry.key,
    content: @Composable (List<TimelineBlock>, Boolean) -> Unit,
) {
    val current = registry?.frameFor(entry)
    val receivedSource = remember(displayKey) { StreamingReplySource() }
    val sourceStart = if (finalOnly) current?.sourceStart ?: receivedSource.start(entry) else 0
    val frame = current ?: rememberEarlierReply(entry, registry, sourceStart)
    // 列表回收或呈现容器切换会重建局部绘制状态；挂载时已有的批次只作为稳定基线。
    // 取原始进度而非可能仍等待后台解析的 renderFrame，避免解析完成后补播旧范围。
    val mountedBatch = remember(registry, displayKey) { frame?.batchId ?: 0L }
    val prefix = frame?.text ?: entry.text
    val displayed = prefix.drop(sourceStart)
    if (entry.replyQuestions.isNotEmpty() && entry.text.startsWith(prefix)) {
        ReplyQuestionBody(entry, sourceStart, displayed, modifier.onGloballyPositioned { layout ->
            registry?.recordVisibleReply(entry, sourceStart, displayed, layout)
        })
        return
    }
    val (document, renderFrame) = rememberParsedPresentation(displayed, frame)
    // 已消费完源文仍需等待最后一次 Markdown 解析真正上屏，之后才结束光标。
    val active = hasLiveContent(frame, document.sourceText != displayed)
    val haptic = if (current != null && renderFrame != null) {
        rememberStreamingHapticAdvance(renderFrame, requireNotNull(registry))
    } else {
        null
    }
    val presentation = replyPresentation(renderFrame, mountedBatch, sourceStart, active, LocalMotionPolicy.current.isReduced, haptic)
    // 最终回答的来源起点已经由完整事实确认；半截展示前缀绝不能重新猜测执行标签。
    StreamingMarkdownContainer(
        sourceText = displayed,
        presentation = presentation,
        modifier = modifier.onGloballyPositioned { layout ->
            registry?.recordVisibleReply(entry, sourceStart, document.sourceText, layout)
        },
        document = document,
    ) { content(document.blocks, active) }
}

private fun StreamingPresentationRegistry.recordVisibleReply(
    entry: TimelineEntry, sourceStart: Int, text: String, layout: LayoutCoordinates,
) {
    if (text.isNotBlank() && layout.showsReplyTail() && entry.text.startsWith(text, sourceStart)) {
        recordDrawn(entry, sourceStart + text.length)
    }
}

/** 活跃回复和审批立即显示，旧轮有已读前缀时由它自己的显示进度补完。 */
@Composable
private fun rememberEarlierReply(
    entry: TimelineEntry, registry: StreamingPresentationRegistry?, sourceStart: Int,
): StreamingPresentationFrame? {
    if (registry == null || !registry.canRecord) return null
    val reading = registry.reading ?: return null
    val driver = remember(reading, entry.key, registry.foregroundEpoch, reading.sharedRevision, sourceStart) {
        reading.earlierOffset(entry)?.let {
            LocalStreamingPresentationDriver(entry.text.take(maxOf(it, sourceStart)), initialLive = false, recovering = true)
        }
    } ?: return null
    return rememberLocalStreamingFrame(driver, entry.text, live = false, sourceStart = sourceStart)
}

internal fun LayoutCoordinates.showsReplyTail(): Boolean {
    if (!isAttached || size.width == 0 || size.height == 0) return false
    val viewport = boundsInWindow()
    if (viewport.isEmpty) return false
    val end = localToWindow(Offset(0f, size.height.toFloat())).y
    return end <= viewport.bottom + 1f
}

internal fun hasLiveContent(frame: StreamingPresentationFrame?, waiting: Boolean) =
    frame?.active == true || (frame != null && waiting)

private fun replyPresentation(
    renderFrame: StreamingPresentationFrame?, mountedBatch: Long, sourceStart: Int, active: Boolean,
    reduced: Boolean, haptic: ((Long) -> Unit)?,
): StreamingTextPresentation {
    val newBatch = renderFrame != null && renderFrame.batchId > mountedBatch
    return StreamingTextPresentation(
        batchId = renderFrame?.batchId ?: 0L,
        sourceRevealStart = ((if (newBatch) renderFrame.start else renderFrame?.end ?: 0) - sourceStart).coerceAtLeast(0),
        sourceRevealEnd = ((renderFrame?.end ?: 0) - sourceStart).coerceAtLeast(0),
        active = active,
        reduceMotion = reduced,
        onVisibleAdvance = { id -> if (newBatch) haptic?.invoke(id) },
        hapticSourceRanges = if (newBatch) liveRanges(renderFrame, sourceStart) else emptyList(),
    )
}

private fun liveRanges(frame: StreamingPresentationFrame, sourceStart: Int) =
    frame.liveSourceRanges.mapNotNull { range ->
            val start = maxOf(range.first, sourceStart)
            if (range.last < start) null else (start - sourceStart)..(range.last - sourceStart)
    }
