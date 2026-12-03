package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.theme.Dimensions
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** 管理多工作区隔离的长按拖拽重排、边缘自动滚动与无障碍重排动作。 */
@Stable
internal class WorkspaceDragController(
    private val listState: LazyListState,
) {
    var draggedWorkspaceKey by mutableStateOf<String?>(null)
        private set
    var draggedId by mutableStateOf<String?>(null)
        private set
    var previewIds by mutableStateOf<List<String>?>(null)
        private set
    private var originalIds: List<String> = emptyList()
    private var dragStartOffset by mutableFloatStateOf(0f)
    private var dragDistance by mutableFloatStateOf(0f)
    private var dragHeight by mutableIntStateOf(0)

    private var orderedByWorkspace: Map<String, List<ConversationSummary>> = emptyMap()
    private var visibleByWorkspace: Map<String, List<ConversationSummary>> = emptyMap()
    private var collapsedKeys: List<String> = emptyList()
    private var activeWorkspaceKey: String? = null
    private var canManage: Boolean = false
    private var managing: Boolean = false
    private var managementSupported: Boolean = false
    private var organizationStoredLocally: Boolean = false
    private var onReorderWorkspace: ((String, List<String>) -> Unit)? = null
    private var onReorderActive: (List<String>) -> Unit = {}

    fun sync(
        data: WorkspaceBrowserData,
        collapsedKeys: List<String>,
        canManage: Boolean,
        managing: Boolean,
        managementSupported: Boolean,
        organizationStoredLocally: Boolean,
        onReorderWorkspace: ((String, List<String>) -> Unit)?,
        onReorderActive: (List<String>) -> Unit,
    ) {
        orderedByWorkspace = data.orderedRowsByWorkspace
        visibleByWorkspace = data.visibleRowsByWorkspace
        activeWorkspaceKey = data.activeWorkspaceKey
        this.collapsedKeys = collapsedKeys
        this.canManage = canManage
        this.managing = managing
        this.managementSupported = managementSupported
        this.organizationStoredLocally = organizationStoredLocally
        this.onReorderWorkspace = onReorderWorkspace
        this.onReorderActive = onReorderActive
    }

    fun canReorderGroup(group: WorkspaceConversationGroup): Boolean = isReorderableNow(group.isActive)

    fun isReorderableNow(isActive: Boolean): Boolean {
        if (managing) return false
        if (onReorderWorkspace != null) return true
        return isActive && (canManage || (managementSupported && organizationStoredLocally))
    }

    fun isDragged(workspaceKey: String, id: String): Boolean =
        draggedWorkspaceKey == workspaceKey && draggedId == id

    fun displayedRows(
        workspaceKey: String,
        visibleRows: List<ConversationSummary>,
        rowsById: Map<String, ConversationSummary>,
    ): List<ConversationSummary> =
        if (draggedWorkspaceKey == workspaceKey) previewIds?.mapNotNull { rowsById[it] } ?: visibleRows else visibleRows

    fun cancelIfWorkspace(workspaceKey: String) {
        if (draggedWorkspaceKey == workspaceKey && draggedId != null) cancel()
    }

    fun cancel() {
        draggedWorkspaceKey = null
        draggedId = null
        previewIds = null
        dragDistance = 0f
    }

    fun commitReorder(workspaceKey: String, isActive: Boolean, movedVisibleIds: List<String>) {
        val allIds = orderedByWorkspace[workspaceKey].orEmpty().map { it.id.value }
        val reorderedAll = reorderVisibleConversationIds(allIds, movedVisibleIds)
        val callback = onReorderWorkspace
        if (workspaceKey == activeWorkspaceKey || isActive) {
            if (callback != null) callback(workspaceKey, reorderedAll) else onReorderActive(reorderedAll)
        } else {
            callback?.invoke(workspaceKey, reorderedAll)
        }
    }

    fun moveByAccessibility(workspaceKey: String, isActive: Boolean, id: String, delta: Int): Boolean {
        if (workspaceKey in collapsedKeys || !isReorderableNow(isActive)) return false
        val ids = visibleByWorkspace[workspaceKey].orEmpty().map { it.id.value }
        val from = ids.indexOf(id)
        val to = from + delta
        if (from < 0 || to !in ids.indices) return false
        val moved = ids.toMutableList().apply { add(to, removeAt(from)) }
        commitReorder(workspaceKey, isActive, moved)
        return true
    }

    fun startDrag(workspaceKey: String, isActive: Boolean, id: String, itemKey: String) {
        if (workspaceKey in collapsedKeys || !isReorderableNow(isActive)) return
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey } ?: return
        originalIds = visibleByWorkspace[workspaceKey].orEmpty().map { it.id.value }
        previewIds = originalIds
        draggedWorkspaceKey = workspaceKey
        draggedId = id
        dragStartOffset = item.offset.toFloat()
        dragHeight = item.size
        dragDistance = 0f
    }

    fun advanceDrag(workspaceKey: String, id: String, deltaY: Float): Boolean {
        if (!isDragged(workspaceKey, id) || workspaceKey in collapsedKeys) return false
        dragDistance += deltaY
        reorderUnderPointer()
        return true
    }

    fun finishDrag(workspaceKey: String, isActive: Boolean, id: String) {
        val moved = previewIds
        val validCommit = isDragged(workspaceKey, id) &&
            workspaceKey !in collapsedKeys &&
            moved != null &&
            moved != originalIds &&
            isReorderableNow(isActive)
        if (validCommit && moved != null) commitReorder(workspaceKey, isActive, moved)
        if (isDragged(workspaceKey, id)) cancel()
    }

    fun autoScrollStep(edgeSize: Float, scrollStep: Float): Float {
        val wsKey = draggedWorkspaceKey ?: return 0f
        val ids = previewIds ?: return 0f
        val prefix = workspaceThreadRowKeyPrefix(wsKey)
        val viewport = listState.layoutInfo
        val firstVisible = ids.firstOrNull()?.let { firstId -> viewport.visibleItemsInfo.firstOrNull { it.key == prefix + firstId } }
        val lastVisible = ids.lastOrNull()?.let { lastId -> viewport.visibleItemsInfo.firstOrNull { it.key == prefix + lastId } }
        val center = dragStartOffset + dragDistance + dragHeight / 2f
        return when {
            center < viewport.viewportStartOffset + edgeSize && firstVisible == null -> -scrollStep
            center > viewport.viewportEndOffset - edgeSize && lastVisible == null -> scrollStep
            else -> 0f
        }
    }

    fun reorderUnderPointer() {
        val wsKey = draggedWorkspaceKey ?: return
        val id = draggedId ?: return
        val ids = previewIds ?: return
        val targetId = findTargetThreadIdUnderCenter(wsKey, id, ids, clampedTargetTop(wsKey, ids) + dragHeight / 2f) ?: return
        val from = ids.indexOf(id)
        val to = ids.indexOf(targetId)
        if (from >= 0 && to >= 0 && from != to) {
            previewIds = ids.toMutableList().apply { add(to, removeAt(from)) }
        }
    }

    private fun findTargetThreadIdUnderCenter(
        wsKey: String,
        draggedId: String,
        ids: List<String>,
        center: Float,
    ): String? {
        val prefix = workspaceThreadRowKeyPrefix(wsKey)
        val matched = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
            val rawKey = item.key as? String ?: return@firstOrNull false
            val itemId = rawKey.takeIf { it.startsWith(prefix) }?.removePrefix(prefix) ?: return@firstOrNull false
            itemId in ids && itemId != draggedId && center >= item.offset && center <= item.offset + item.size
        }
        return (matched?.key as? String)?.removePrefix(prefix)
    }

    private fun clampedTargetTop(workspaceKey: String, ids: List<String>): Float {
        val layoutInfo = listState.layoutInfo
        val prefix = workspaceThreadRowKeyPrefix(workspaceKey)
        val firstVisible = ids.firstOrNull()?.let { firstId -> layoutInfo.visibleItemsInfo.firstOrNull { it.key == prefix + firstId } }
        val lastVisible = ids.lastOrNull()?.let { lastId -> layoutInfo.visibleItemsInfo.firstOrNull { it.key == prefix + lastId } }
        val minTop = firstVisible?.offset?.toFloat() ?: layoutInfo.viewportStartOffset.toFloat()
        val maxTop = (lastVisible?.let { (it.offset + it.size - dragHeight).toFloat() }
            ?: (layoutInfo.viewportEndOffset - dragHeight).toFloat()).coerceAtLeast(minTop)
        return (dragStartOffset + dragDistance).coerceIn(minTop, maxTop)
    }

    fun clampedOffsetY(workspaceKey: String, itemKey: String): Int {
        val ids = previewIds ?: return 0
        val currentItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey } ?: return 0
        return (clampedTargetTop(workspaceKey, ids) - currentItem.offset.toFloat()).roundToInt()
    }

    fun rowModifier(
        workspaceKey: String,
        isActive: Boolean,
        id: String,
        itemKey: String,
        canReorder: Boolean,
        moveUpLabel: String,
        moveDownLabel: String,
    ): Modifier {
        val isDragged = isDragged(workspaceKey, id)
        return Modifier
            .zIndex(if (isDragged) 1f else 0f)
            .offset { IntOffset(0, if (isDragged) clampedOffsetY(workspaceKey, itemKey) else 0) }
            .padding(top = Dimensions.SpaceTiny)
            .testTag("workspace-thread:$workspaceKey:$id")
            .semantics {
                if (canReorder) {
                    customActions = listOf(-1 to moveUpLabel, 1 to moveDownLabel).map { (delta, label) ->
                        CustomAccessibilityAction(label) { moveByAccessibility(workspaceKey, isActive, id, delta) }
                    }
                }
            }
            .pointerInput(itemKey, canReorder) {
                if (!canReorder) return@pointerInput
                try {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { startDrag(workspaceKey, isActive, id, itemKey) },
                        onDragCancel = { if (isDragged(workspaceKey, id)) cancel() },
                        onDragEnd = { finishDrag(workspaceKey, isActive, id) },
                        onDrag = { change, amount -> if (advanceDrag(workspaceKey, id, amount.y)) change.consume() },
                    )
                } finally {
                    if (isDragged(workspaceKey, id)) cancel()
                }
            }
    }
}

@Composable
internal fun rememberWorkspaceDragController(
    listState: LazyListState,
    data: WorkspaceBrowserData,
    collapsedKeys: List<String>,
    query: String,
    filter: String,
    canManage: Boolean,
    managing: Boolean,
    managementSupported: Boolean,
    organizationStoredLocally: Boolean,
    onReorderWorkspace: ((String, List<String>) -> Unit)?,
    onReorderActive: (List<String>) -> Unit,
): WorkspaceDragController {
    val controller = remember(listState) { WorkspaceDragController(listState) }
    controller.sync(data, collapsedKeys, canManage, managing, managementSupported, organizationStoredLocally, onReorderWorkspace, onReorderActive)
    val edgeSize = with(LocalDensity.current) { 48.dp.toPx() }
    val scrollStep = with(LocalDensity.current) { 12.dp.toPx() }

    LaunchedEffect(controller.draggedWorkspaceKey, controller.draggedId) {
        while (controller.draggedWorkspaceKey != null && controller.draggedId != null) {
            val scroll = controller.autoScrollStep(edgeSize, scrollStep)
            if (scroll != 0f) {
                listState.scrollBy(scroll)
                controller.reorderUnderPointer()
            }
            delay(16)
        }
    }
    val draggedWs = controller.draggedWorkspaceKey
    val draggedStillValid = isDraggedWorkspaceValid(draggedWs, collapsedKeys, data.groups, controller)
    LaunchedEffect(draggedWs, draggedStillValid) {
        if (controller.draggedId != null && !draggedStillValid) controller.cancel()
    }
    LaunchedEffect(query, filter) { if (controller.draggedId != null) controller.cancel() }
    return controller
}

private fun isDraggedWorkspaceValid(
    draggedWs: String?,
    collapsedKeys: List<String>,
    groups: List<WorkspaceConversationGroup>,
    controller: WorkspaceDragController,
): Boolean {
    if (draggedWs == null || draggedWs in collapsedKeys) return false
    return groups.firstOrNull { it.workspaceKey == draggedWs }?.let(controller::canReorderGroup) == true
}
