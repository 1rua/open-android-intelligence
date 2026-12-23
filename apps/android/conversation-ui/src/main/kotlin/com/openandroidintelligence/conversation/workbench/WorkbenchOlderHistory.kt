package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private const val OLDER_HISTORY_NOTICE_MS = 3_000L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkbenchOlderHistoryBox(config: WorkbenchMainPaneConfig, content: @Composable () -> Unit) {
    val state = config.state
    val history = state.historyWindow
    key(config.controller, state.activeThreadId, state.timelineRequestEpoch) {
        val pull = rememberPullToRefreshState()
        Box(Modifier.fillMaxSize().pullToRefresh(history.loadingOlder, pull, enabled = history.canLoadOlder) {
            val current = config.controller.state.value
            if (current.activeThreadId != state.activeThreadId || current.timelineRequestEpoch != state.timelineRequestEpoch) {
                return@pullToRefresh
            }
            config.handles.readingPosition.keepHistoricalPosition = true
            config.handles.readingPosition.hasBrowsedHistory = true
            config.handles.followLatestState.value = false
            config.controller.loadOlderHistory()
        }) {
            content()
            if (history.canLoadOlder && (history.loadingOlder || pull.distanceFraction > 0f)) {
                // 读取完成后立即停止旋转，指示器位置仍由 Material 3 下拉状态收回。
                key(history.loadingOlder) {
                    PullToRefreshDefaults.Indicator(pull, history.loadingOlder,
                        Modifier.align(Alignment.TopCenter).testTag("older-history-indicator"))
                }
            }
            WorkbenchOlderHistoryFailure(config)
        }
    }
}

@Composable
private fun WorkbenchOlderHistoryFailure(config: WorkbenchMainPaneConfig) {
    val failure = config.state.historyWindow.olderFailureId ?: return
    val dismiss = { config.controller.dismissOlderHistoryFailure(failure) }
    LaunchedEffect(failure) {
        delay(OLDER_HISTORY_NOTICE_MS)
        dismiss()
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = Dimensions.TimelineHorizontal)
        .testTag("older-history-failure").semantics { liveRegion = LiveRegionMode.Polite }) {
        config.olderHistoryNotice(stringResource(UiR.string.conv_older_history_load_failed), dismiss)
    }
}

/** 未提供宿主提示条时，独立工作台仍可呈现相同的文案并关闭提示。 */
@Composable
internal fun WorkbenchHistoryNotice(text: String, dismiss: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(horizontal = Dimensions.SpaceMedium), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            IconButton(onClick = dismiss) {
                Icon(Icons.Default.Close, contentDescription = stringResource(UiR.string.common_action_close))
            }
        }
    }
}

@Composable
internal fun ObserveHistoryWindow(controller: WorkbenchController, state: WorkbenchUiState, handles: WorkbenchTimelineHandles) {
    SideEffect { applyHistoryPrepend(state, handles) }
    ObserveSamePageHistory(controller, state, handles)
}

internal fun WorkbenchTimelineHandles.isPrepending(state: WorkbenchUiState): Boolean =
    readingPosition.appliedPrependVersion != state.historyWindow.prependVersion && state.historyWindow.prependVersion > 0L

private fun applyHistoryPrepend(state: WorkbenchUiState, handles: WorkbenchTimelineHandles) {
    val position = handles.readingPosition
    if (handles.isPrepending(state)) {
        position.keepHistoricalPosition = true
        position.hasBrowsedHistory = true
        position.followLatest.value = false
        restorePrependAnchor(handles)
    }
    position.appliedPrependVersion = state.historyWindow.prependVersion
}

private fun restorePrependAnchor(handles: WorkbenchTimelineHandles) {
    val list = handles.listState
    // 优先保留用户正读的消息。在滚动中若列表本身已按该键定位，就保留原来的拖动或惯性。
    val visible = list.layoutInfo.visibleItemsInfo
    val indices = handles.displayItems.mapIndexed { index, item -> item.key to index + 1 }.toMap()
    val anchor = visible.firstNotNullOfOrNull { item ->
        (item.key as? String)?.let(indices::get)?.let { index -> item to index }
    } ?: return
    val (item, index) = anchor
    if (list.isScrollInProgress && item.index == list.firstVisibleItemIndex) return
    list.requestScrollToItem(index, -item.offset)
}

@Composable
private fun ObserveSamePageHistory(controller: WorkbenchController, state: WorkbenchUiState, handles: WorkbenchTimelineHandles) {
    if (!handles.timelineReady) return
    val start = state.historyWindow.samePageTurnStartId ?: return
    LaunchedEffect(controller, state.activeThreadId, state.timelineRequestEpoch, start, handles.itemCount) {
        val position = handles.readingPosition
        // 首次定位和视口测量可能分两次完成，持续观察到第一份可以补足的布局。
        snapshotFlow {
            position.listState.layoutInfo.totalItemsCount == handles.itemCount && hasRoomForEarlierTurn(position)
        }.first { it }
        if (!controller.state.value.historyWindow.loadingOlder && !position.hasBrowsedHistory && position.followLatest.value) {
            controller.expandSamePageHistory(state.activeThreadId, state.timelineRequestEpoch, start)
        }
    }
}

private fun hasRoomForEarlierTurn(position: TimelineReadingPosition): Boolean {
    val list = position.listState
    if (list.isScrollInProgress || list.canScrollBackward || list.canScrollForward) return false
    val layout = list.layoutInfo
    val last = layout.visibleItemsInfo.lastOrNull() ?: return false
    return last.offset + last.size + layout.afterContentPadding < layout.viewportEndOffset
}
