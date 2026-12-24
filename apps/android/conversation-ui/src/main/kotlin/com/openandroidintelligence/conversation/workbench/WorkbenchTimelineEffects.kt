package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlin.math.exp
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.components.workbenchHistoryFailureText
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchHistoryFailure
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.state.canShowStandaloneHistoryDiff
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.concurrent.atomic.AtomicBoolean

/** 主工作台时间线派生态与读写句柄，避免顶层组合堆积零散状态。 */
internal class WorkbenchTimelineHandles(
    val readingPosition: TimelineReadingPosition,
    val entries: List<TimelineEntry>,
    val hasDiffOnlyHistory: Boolean,
    val displayItems: List<TimelineDisplayItem>,
    val presentations: StreamingPresentationRegistry,
    val executionTiming: ExecutionTimingStore,
    val fileDiffSheetState: FileDiffSheetState,
    val freshEntryKeys: Set<String>,
    val toolCardRevealTracker: ToolCardRevealTracker,
    val timelineReady: Boolean,
    val readingLoading: Boolean,
    val isThinking: Boolean,
    val creatingThreadInThisThread: Boolean,
    val itemCount: Int,
    val lastItemIndex: Int,
    val latestItemVisible: State<Boolean>,
    val timelineDragged: State<Boolean>,
    val firstFrameModifier: Modifier,
) {
    val listState: LazyListState get() = readingPosition.listState
    val followLatestState: MutableState<Boolean> get() = readingPosition.followLatest

    fun latestScrollTarget(): Int? {
        val total = listState.layoutInfo.totalItemsCount
        if (total <= 0) return lastItemIndex.takeIf { it >= 0 }
        return minOf(lastItemIndex, total - 1).takeIf { it >= 0 }
    }
}

private data class TimelineTailMetrics(
    val timelineReady: Boolean,
    val isThinking: Boolean,
    val creatingThreadInThisThread: Boolean,
    val itemCount: Int,
    val lastItemIndex: Int,
)

private fun computeTimelineTailMetrics(
    state: WorkbenchUiState,
    entries: List<TimelineEntry>,
    displayItemCount: Int,
    hasDiffOnlyHistory: Boolean,
): TimelineTailMetrics {
    val timelineReady = state.timeline is Loadable.Ready || hasDiffOnlyHistory
    val isThinking = (state.generation == GenerationState.QUEUED || state.generation == GenerationState.RUNNING) &&
        entries.none { !it.isUser && it.isStreaming }
    val creatingHere = state.creatingThread && state.creationSourceThreadId == state.activeThreadId
    val itemCount = 1 + displayItemCount + (if (creatingHere) 1 else 0) + (if (isThinking) 1 else 0)
    return TimelineTailMetrics(timelineReady, isThinking, creatingHere, itemCount, itemCount - 1)
}

@Composable
internal fun rememberWorkbenchTimelineHandles(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    settingsOpen: Boolean,
): WorkbenchTimelineHandles {
    val readingPositions = remember(controller.localConversationScope) { mutableMapOf<String?, TimelineReadingPosition>() }
    val readingPosition = remember(controller.localConversationScope, state.activeThreadId) {
        readingPositions.getOrPut(state.activeThreadId) { TimelineReadingPosition() }
    }
    val reading = rememberReadingPlayback(controller, state.activeThreadId, state.timeline is Loadable.Empty && state.historyHydrated, !settingsOpen)
    val readingLoading = state.activeThreadId != null && reading == null
    val entries = rememberReadingEntries(state, reading, !settingsOpen)
    val groupedItems = rememberTimelineDisplayItems(
        entries, state.activeThreadId, state.generation, state.generationId,
        turnFileChangesByGeneration = state.turnFileChangesByGeneration,
        agentQuestions = state.agentQuestions,
    )
    val displayItems = rememberTimelineRows(groupedItems, state.activeThreadId)
    val presentations = rememberWorkbenchPresentations(controller, state, entries, reading, readingLoading, !settingsOpen)
    // 历史读取失败时也保留已经能展示的独立 Diff 卡。
    val hasDiffOnlyHistory = state.displayedTimeline.canShowStandaloneHistoryDiff() && displayItems.any {
        it is TimelineDisplayItem.Single && it.turnFileChanges != null
    }
    val metrics = computeTimelineTailMetrics(state, entries, displayItems.size, hasDiffOnlyHistory)
    val ready = metrics.timelineReady && !readingLoading
    val displayKeyList = remember(displayItems) { displayItems.map { it.key } }
    val freshEntryKeys = rememberFreshTimelineKeys(
        threadId = state.activeThreadId,
        keys = displayKeyList.takeIf { ready || state.timeline is Loadable.Empty },
    )
    val toolCardRevealTracker = rememberToolCardRevealTracker(
        threadId = state.activeThreadId,
        displayItems = displayItems,
        ready = ready || state.timeline is Loadable.Empty,
    )
    val latestItemVisible = remember(readingPosition.listState, metrics.lastItemIndex) {
        derivedStateOf { readingPosition.listState.layoutInfo.visibleItemsInfo.any { it.index == metrics.lastItemIndex } }
    }
    val fileDiffSheetState = rememberFileDiffSheetState()
    LaunchedEffect(state.activeThreadId) { fileDiffSheetState.dismiss() }

    return WorkbenchTimelineHandles(
        readingPosition = readingPosition, entries = entries, hasDiffOnlyHistory = hasDiffOnlyHistory,
        displayItems = displayItems, presentations = presentations,
        executionTiming = rememberExecutionTimingStore(state.activeThreadId), fileDiffSheetState = fileDiffSheetState,
        freshEntryKeys = freshEntryKeys, toolCardRevealTracker = toolCardRevealTracker,
        timelineReady = ready, readingLoading = readingLoading, isThinking = metrics.isThinking,
        creatingThreadInThisThread = metrics.creatingThreadInThisThread,
        itemCount = metrics.itemCount, lastItemIndex = metrics.lastItemIndex,
        latestItemVisible = latestItemVisible,
        timelineDragged = readingPosition.listState.interactionSource.collectIsDraggedAsState(),
        firstFrameModifier = rememberFirstFrameEvidenceModifier(controller, state),
    )
}

@Composable
private fun rememberFirstFrameEvidenceModifier(
    controller: WorkbenchController,
    state: WorkbenchUiState,
): Modifier {
    val firstFrameRecorded = remember(controller, state.activeThreadId, state.timelineRequestEpoch) {
        AtomicBoolean(false)
    }
    return Modifier.drawWithContent {
        drawContent()
        if (state.timelineOpenedAtNs > 0 && state.timelineDataSource != null && firstFrameRecorded.compareAndSet(false, true)) {
            GatewayLog.protocolEvidence(
                "timeline.first_draw",
                mapOf(
                    "conversationId" to state.activeThreadId,
                    "epoch" to state.timelineRequestEpoch,
                    "source" to state.timelineDataSource,
                    "elapsedNs" to System.nanoTime() - state.timelineOpenedAtNs,
                ),
            )
        }
    }
}

@Composable
internal fun ObserveWorkbenchTimelineEffects(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    handles: WorkbenchTimelineHandles,
    snackbar: SnackbarHostState,
    bottomDockHeightPx: MutableIntState,
    reduceMotion: Boolean,
    showConnectionStatus: Boolean = true,
) {
    ObserveTimelineLayoutEvidence(state.activeThreadId, handles.displayItems, handles.listState)
    ObserveReadingAnchor(handles.readingPosition, handles.displayItems)
    ObserveHistoryWindow(controller, state, handles)
    ObserveWorkbenchNoticeSnackbar(controller, state, snackbar, showConnectionStatus)
    ObserveTimelineFollowState(state, handles, bottomDockHeightPx, reduceMotion)
}

@Composable
private fun ObserveTimelineLayoutEvidence(
    activeThreadId: String?,
    displayItems: List<TimelineDisplayItem>,
    listState: LazyListState,
) {
    LaunchedEffect(activeThreadId, displayItems, listState) {
        if (!GatewayLog.protocolEvidenceEnabled) return@LaunchedEffect
        val userRows = displayItems.filterIsInstance<TimelineDisplayItem.Single>()
            .filter { it.entry.isUser }.takeLast(64).map { item ->
                mapOf(
                    "uiKey" to item.key, "messageId" to item.entry.key,
                    "clientMessageId" to item.entry.clientMessageId?.value,
                    "generationId" to item.entry.generationId,
                    "state" to item.entry.messageStatus?.name,
                    "pendingAcceptance" to item.entry.pendingAcceptance,
                )
            }
        snapshotFlow {
            val layout = listState.layoutInfo
            Triple(
                layout.viewportStartOffset,
                layout.viewportEndOffset,
                layout.visibleItemsInfo.take(64).map { item ->
                    mapOf("uiKey" to item.key.toString(), "index" to item.index, "offset" to item.offset, "size" to item.size)
                },
            )
        }.distinctUntilChanged().collect { (start, end, visible) ->
            GatewayLog.protocolEvidence(
                "T9.list_layout",
                mapOf(
                    "conversationId" to activeThreadId, "itemCount" to displayItems.size,
                    "viewportStart" to start, "viewportEnd" to end,
                    "userRows" to userRows, "visibleItems" to visible,
                ),
            )
        }
    }
}

@Composable
private fun ObserveReadingAnchor(
    readingPosition: TimelineReadingPosition,
    displayItems: List<TimelineDisplayItem>,
) {
    val displayKeySet = remember(displayItems) { displayItems.mapTo(hashSetOf()) { it.key } }
    val currentDisplayKeys by rememberUpdatedState(displayKeySet)
    LaunchedEffect(readingPosition) {
        snapshotFlow {
            readingPosition.listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                val key = item.key as? String
                key != null && key in currentDisplayKeys
            }?.let { item -> TimelineReadingAnchor(item.key as String, -item.offset) }
        }.distinctUntilChanged().collect { anchor ->
            if (anchor != null) readingPosition.anchor = anchor
        }
    }
}

@Composable
private fun ObserveWorkbenchNoticeSnackbar(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    snackbar: SnackbarHostState,
    showConnectionStatus: Boolean,
) {
    val subscriptionFailure = state.streamFailureDetail?.takeIf { it.conversationId == state.activeThreadId }
    val visibleNotice = state.notice?.takeUnless {
        it.startsWith("EVENTS_FAILED:") && (subscriptionFailure != null || !showConnectionStatus)
    }
    val historyFailure = WorkbenchHistoryFailure.fromNotice(visibleNotice)
    if (historyFailure != null) {
        ObserveCachedHistoryFailure(controller, state, snackbar, historyFailure)
        return
    }
    val noticeLabel = when (visibleNotice) {
        "EVENTS_FAILED:EVENT_STREAM_FAILED" -> stringResource(UiR.string.conv_failure_subscription)
        null -> null
        else -> LocalContext.current.noticeText(visibleNotice)
    }
    LaunchedEffect(visibleNotice, noticeLabel) {
        if (visibleNotice != null && noticeLabel != null) {
            snackbar.showSnackbar(noticeLabel)
            if (controller.state.value.notice == visibleNotice) controller.dismissNotice()
        }
    }
}

@Composable
private fun ObserveCachedHistoryFailure(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    snackbar: SnackbarHostState,
    failure: WorkbenchHistoryFailure,
) {
    val text = workbenchHistoryFailureText(failure)
    val retry = stringResource(UiR.string.common_action_retry)
    val epoch = state.timelineRequestEpoch
    val threadId = state.activeThreadId
    LaunchedEffect(controller, threadId, epoch, failure, text, retry) {
        val result = snackbar.showSnackbar(text, retry, withDismissAction = true)
        val current = controller.state.value
        // 提示的重试仅归属触发这次历史读取的会话。
        if (current.activeThreadId != threadId || current.timelineRequestEpoch != epoch) return@LaunchedEffect
        if (current.notice != failure.noticeCode) return@LaunchedEffect
        controller.dismissNotice()
        if (result == SnackbarResult.ActionPerformed) controller.retryTimeline()
    }
}

@Composable
private fun ObserveTimelineFollowState(
    state: WorkbenchUiState,
    handles: WorkbenchTimelineHandles,
    bottomDockHeightPx: MutableIntState,
    reduceMotion: Boolean,
) {
    val listState = handles.listState
    var followLatest by handles.followLatestState
    val dragged = handles.timelineDragged.value
    LaunchedEffect(dragged) {
        if (dragged) {
            handles.readingPosition.hasBrowsedHistory = true
            handles.readingPosition.keepHistoricalPosition = false
            followLatest = false
        }
    }
    LaunchedEffect(state.activeThreadId, listState, handles.timelineReady) {
        if (!handles.timelineReady) return@LaunchedEffect
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .distinctUntilChanged()
            .collect { (scrolling, below) ->
                if (!scrolling && !below && listState.layoutInfo.totalItemsCount > 1 && !handles.readingPosition.keepHistoricalPosition) followLatest = true
            }
    }
    ApplyInitialReadingPosition(state, handles)
    ObserveTailGrowthFollow(state, handles, reduceMotion)
    ObserveBottomDockHeightFollow(handles, bottomDockHeightPx)
}

@Composable
private fun ApplyInitialReadingPosition(state: WorkbenchUiState, handles: WorkbenchTimelineHandles) {
    var applied by remember(handles.readingPosition, state.timelineRequestEpoch, handles.timelineReady) {
        mutableStateOf(false)
    }
    // 加载中发送的本地消息可能比小窗还高。首批完整历史就位时先显示它之前的最新历史。
    val openingKeys = remember(handles.readingPosition, state.timelineRequestEpoch) { mutableSetOf<String>() }
    SideEffect {
        if (state.openingSubmissionRows.isNotEmpty()) handles.displayItems.mapTo(openingKeys) { it.key }
        if (!handles.timelineReady || applied) return@SideEffect
        val savedAnchor = handles.readingPosition.anchor
        if (!handles.readingPosition.opened || handles.followLatestState.value) {
            val target = if (handles.readingPosition.opened) handles.lastItemIndex
                else firstHistoryTarget(handles.displayItems, openingKeys)
            if (target > 0) handles.scrollToReply(target, savedAnchor)
        } else if (savedAnchor != null) {
            val index = handles.displayItems.indexOfFirst { it.key == savedAnchor.key }
            if (index >= 0) handles.listState.requestScrollToItem(index + 1, savedAnchor.offset)
        }
        handles.readingPosition.opened = true
        applied = true
    }
}

// 一条长回复可占多屏。只在切回同一条时保留行内位置，避免跳回这一条的开头。
private fun WorkbenchTimelineHandles.scrollToReply(target: Int, anchor: TimelineReadingAnchor?) {
    val offset = anchor?.takeIf { it.key == displayItems.getOrNull(target - 1)?.key }?.offset
    listState.requestScrollToItem(target, offset ?: 0)
}

private fun firstHistoryTarget(items: List<TimelineDisplayItem>, openingKeys: Set<String>): Int {
    if (openingKeys.isEmpty()) return items.size
    val lastHistory = items.indexOfLast { it.key !in openingKeys }
    // 第一项是工作台顶部的状态区域。
    return if (lastHistory >= 0) lastHistory + 1 else items.size
}

@Composable
private fun ObserveTailGrowthFollow(
    state: WorkbenchUiState,
    handles: WorkbenchTimelineHandles,
    reduceMotion: Boolean,
) {
    val tailKey = resolveTimelineTailKey(handles)
    val tailSignature = handles.itemCount to tailKey
    var previousTailSignature by remember(state.activeThreadId, handles.timelineReady) {
        mutableStateOf<Pair<Int, String>?>(null)
    }
    LaunchedEffect(state.activeThreadId, handles.timelineReady, tailSignature) {
        val previous = previousTailSignature
        previousTailSignature = tailSignature
        if (!canFollowTailChange(handles, previous)) return@LaunchedEffect
        val liveTailChange = isLiveTailTransition(handles, previous?.second, tailKey)
        // 已完成的历史按轮次淡入，不能让上一轮的滚动动画抢掉新一轮定位。
        if (reduceMotion || !liveTailChange) handles.listState.requestScrollToItem(handles.lastItemIndex)
        else handles.listState.animateScrollToItem(handles.lastItemIndex)
    }
}

private fun resolveTimelineTailKey(handles: WorkbenchTimelineHandles): String = when {
    handles.isThinking -> "thinking_indicator"
    handles.creatingThreadInThisThread -> "creating_thread"
    else -> handles.displayItems.lastOrNull()?.key ?: "opening_history_status"
}

private fun canFollowTailChange(handles: WorkbenchTimelineHandles, previous: Pair<Int, String>?): Boolean =
    handles.timelineReady && previous != null && handles.followLatestState.value && handles.lastItemIndex > 0

private fun isLiveTailTransition(
    handles: WorkbenchTimelineHandles,
    previousKey: String?,
    tailKey: String,
): Boolean = handles.isThinking || handles.creatingThreadInThisThread ||
    (previousKey != tailKey && handles.displayItems.lastOrNull()?.hasLiveEntrance() == true)

@Composable
private fun ObserveBottomDockHeightFollow(
    handles: WorkbenchTimelineHandles,
    bottomDockHeightPx: MutableIntState,
) {
    LaunchedEffect(handles.readingPosition) {
        var previousHeight = bottomDockHeightPx.intValue
        snapshotFlow { bottomDockHeightPx.intValue }
            .distinctUntilChanged()
            .collect { height ->
                val previous = previousHeight
                previousHeight = height
                val delta = height - previous
                if (previous > 0 && delta > 0 && handles.followLatestState.value) {
                    withFrameNanos { }
                    scrollForDockGrowth(handles, delta)
                }
            }
    }
}

private suspend fun scrollForDockGrowth(handles: WorkbenchTimelineHandles, delta: Int) {
    if (!handles.followLatestState.value || !handles.listState.canScrollForward) return
    if (handles.listState.isScrollInProgress && !handles.timelineDragged.value) {
        handles.latestScrollTarget()?.takeIf { it > 0 }?.let { handles.listState.scrollToItem(it) }
    } else {
        handles.listState.scrollBy(delta.toFloat())
    }
}

/** 同行换行时只追随还差的距离。复用一个帧循环，手动拖动随时打断跟随。 */
@Composable
internal fun rememberTailGrowthFollow(handles: WorkbenchTimelineHandles, reduced: Boolean): (String, Int) -> Unit {
    val scope = rememberCoroutineScope()
    val position = handles.readingPosition
    val growth = remember(position) { TailGrowth() }
    val dragged = handles.timelineDragged
    return { key, height ->
        val delta = growth.measure(key, height)
        if (delta > 0 && position.followLatest.value && !dragged.value) {
            growth.distance += delta
            if (growth.job?.isActive != true) {
                growth.job = scope.launch { growth.follow(position, reduced) }
            }
        }
    }
}

private class TailGrowth {
    var distance = 0f
    var job: Job? = null
    private var previousKey: String? = null
    private var previousHeight = 0

    fun measure(key: String, height: Int): Int {
        val delta = if (key == previousKey) height - previousHeight else 0
        if (key != previousKey) {
            job?.cancel()
            distance = 0f
        }
        previousKey = key
        previousHeight = height
        return delta
    }

    private fun nextStep(last: Long, now: Long, reduced: Boolean): Float {
        if (reduced) return distance
        val seconds = if (last == 0L) 0.016f else (now - last) / 1_000_000_000f
        return minOf(distance, maxOf(1f, distance * (1f - exp(-seconds / 0.058f))))
    }

    suspend fun follow(position: TimelineReadingPosition, reduced: Boolean) {
        var last = 0L
        try {
            // 新一轮入场的定位动画负责先让末项可见，不能被第一行文字的高度回调抢断。
            while (position.listState.isScrollInProgress && position.followLatest.value) withFrameNanos { }
            while (distance > 0 && position.followLatest.value) {
                val now = withFrameNanos { it }
                if (!position.followLatest.value) break
                val step = nextStep(last, now, reduced)
                distance -= step
                val consumed = position.listState.scrollBy(step)
                if (consumed < step - 0.5f) break
                last = now
            }
        } finally {
            distance = 0f
        }
    }
}
