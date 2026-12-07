package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import com.openandroidintelligence.conversation.components.M3ExpandableExpressiveCard
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 当前折叠块嵌套深度，用于区分嵌套折叠卡片的层级表面色。 */
internal val LocalMarkdownDetailsDepth = compositionLocalOf { 0 }

/** 当前块在所属文档内的结构路径，确保同消息内多个或嵌套折叠块独立维护展开态。 */
internal val LocalMarkdownBlockPath = compositionLocalOf { "" }

/** 单个折叠块在所属容器中的身份快照，供流式标题补全期间无感迁移已选展开态。 */
internal data class DetailsSlotSnapshot(
    val summary: String,
    val key: String,
)

/** 文档级折叠展开态与流式标题迁移存储：外层收起再展开、插入前言或流式补全标题均保留原卡片展开选择。 */
internal class DetailsExpansionStore(
    val expandedByKey: SnapshotStateMap<String, Boolean>,
    val lastSlotsByContainer: MutableMap<String, List<DetailsSlotSnapshot>> = mutableMapOf(),
)

internal val LocalDetailsExpansionStore = compositionLocalOf<DetailsExpansionStore?> { null }

private val DetailsExpansionMapSaver = listSaver<SnapshotStateMap<String, Boolean>, Any>(
    save = { map ->
        buildList(map.size * 2) {
            map.forEach { (key, value) ->
                add(key)
                add(value)
            }
        }
    },
    restore = { flat ->
        mutableStateMapOf<String, Boolean>().apply {
            var index = 0
            while (index + 1 < flat.size) {
                val key = flat[index] as? String
                val value = flat[index + 1] as? Boolean
                if (key != null && value != null) put(key, value)
                index += 2
            }
        }
    },
)

/** 为单篇 Markdown 文档提供独立的折叠展开态作用域。 */
@Composable
internal fun ProvideMarkdownDetailsState(content: @Composable () -> Unit) {
    val expandedMap = rememberSaveable(saver = DetailsExpansionMapSaver) {
        mutableStateMapOf()
    }
    val store = remember(expandedMap) { DetailsExpansionStore(expandedMap) }
    CompositionLocalProvider(
        LocalDetailsExpansionStore provides store,
        LocalMarkdownBlockPath provides "",
        content = content,
    )
}

/**
 * Markdown `<details>` / `<summary>` 折叠卡片视图：
 * 复用 [M3ExpandableExpressiveCard]（内部消费 [ExpandableRegion]）与 [LocalMotionPolicy] 动效策略，
 * 保持与思维链卡、工具卡一致的 MD3 视觉体系。
 */
@Composable
fun MarkdownDetailsBlockView(
    block: TimelineBlock.DetailsBlock,
    isStreaming: Boolean,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val compact = LocalMarkdownCompact.current
    val depth = LocalMarkdownDetailsDepth.current
    val path = LocalMarkdownBlockPath.current
    val (expanded, onExpandedChange) = rememberDetailsExpansion(path, block.isOpen)
    val chevronRotation = rememberExpandChevronRotation(expanded = expanded, reduced = reduced, label = "details-chevron")
    // 嵌套折叠卡按奇偶层交替容器色，避免多层折叠卡片视觉上融成一片
    val containerColor = if (depth % 2 == 0) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }

    M3ExpandableExpressiveCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        modifier = modifier.fillMaxWidth(),
        containerColor = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        collapsedCornerRadius = AppRadius.Card,
        expandedCornerRadius = AppRadius.Card,
        pressedCornerRadius = AppRadius.Large,
        toggleClickLabel = stringResource(
            if (expanded) UiR.string.conv_md_details_action_collapse else UiR.string.conv_md_details_action_expand,
        ),
        toggleStateDescription = stringResource(
            if (expanded) UiR.string.conv_assistant_state_expanded else UiR.string.conv_assistant_state_collapsed,
        ),
        header = { DetailsHeader(block.summary, colors, isStreaming && !expanded, compact, chevronRotation) },
        expandedContent = { DetailsBody(block.blocks, isStreaming, colors, compact, depth, path) },
    )
}

@Composable
private fun rememberDetailsExpansion(path: String, defaultOpen: Boolean): Pair<Boolean, (Boolean) -> Unit> {
    val store = LocalDetailsExpansionStore.current
    var fallbackExpanded by rememberSaveable(path, defaultOpen) { mutableStateOf(defaultOpen) }
    val expanded = if (store != null) store.expandedByKey[path] ?: defaultOpen else fallbackExpanded
    val onExpandedChange: (Boolean) -> Unit = { next ->
        if (store != null) store.expandedByKey[path] = next else fallbackExpanded = next
    }
    return expanded to onExpandedChange
}

@Composable
private fun DetailsHeader(
    summary: String?,
    colors: MarkdownColors,
    streamingHeader: Boolean,
    compact: Boolean,
    chevronRotation: Float,
) {
    val headerStyle = if (compact) {
        AppTextStyles.Thought.copy(fontWeight = FontWeight.Medium)
    } else {
        MaterialTheme.typography.titleSmall
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (!summary.isNullOrBlank()) {
            MarkdownInlineText(
                text = summary,
                colors = colors,
                isStreaming = streamingHeader,
                selectable = false,
                style = headerStyle,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        } else {
            Text(
                text = stringResource(UiR.string.conv_md_details_default_summary),
                style = headerStyle,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        Icon(
            imageVector = Icons.Default.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .size(Dimensions.SmallIcon)
                .rotate(chevronRotation),
        )
    }
}

/** 过滤无需渲染的空白段落，供顶层文档与折叠块正文复用。 */
internal fun filterVisibleMarkdownBlocks(blocks: List<TimelineBlock>): List<TimelineBlock> =
    blocks.filterNot { it is TimelineBlock.Paragraph && it.text.isBlank() }

/** 按稳定内容身份键顺序渲染块列表，插入前言不串位，同名卡独立，流式标题补全平滑迁移展开态。 */
@Composable
internal fun MarkdownBlockColumn(
    blocks: List<TimelineBlock>,
    isStreaming: Boolean,
    colors: MarkdownColors,
    pathPrefix: String,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val store = LocalDetailsExpansionStore.current
    val childPaths = resolveStableBlockPaths(blocks, pathPrefix)
    if (store != null) {
        reconcileStreamingDetailsSlots(store, pathPrefix, blocks, childPaths)
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(if (compact) Dimensions.SpaceTiny else Dimensions.SpaceSmall),
    ) {
        blocks.forEachIndexed { index, child ->
            val isLast = isStreaming && index == blocks.lastIndex
            val childPath = childPaths[index]
            key(childPath) {
                CompositionLocalProvider(LocalMarkdownBlockPath provides childPath) {
                    MarkdownBlockView(child, isLast, colors)
                }
            }
        }
    }
}

private fun resolveStableBlockPaths(blocks: List<TimelineBlock>, pathPrefix: String): List<String> {
    val summaryCounts = HashMap<String, Int>()
    var quoteCount = 0
    return blocks.mapIndexed { index, child ->
        when (child) {
            is TimelineBlock.DetailsBlock -> {
                val summary = child.summary?.trim().orEmpty()
                val occurrence = summaryCounts.getOrDefault(summary, 0)
                summaryCounts[summary] = occurrence + 1
                "$pathPrefix/s:${encodeDetailsPathSegment(summary)}#$occurrence"
            }
            is TimelineBlock.Blockquote -> "$pathPrefix/q${quoteCount++}"
            else -> "$pathPrefix/$index"
        }
    }
}

/** 对折叠标题片段做可逆百分号编码，保证任意含 `/`、`#`、`:`、`%` 的标题均无法与嵌套路径冲突。 */
private fun encodeDetailsPathSegment(segment: String): String {
    if (segment.isEmpty()) return ""
    val out = StringBuilder(segment.length + 8)
    for (ch in segment) {
        when (ch) {
            '%' -> out.append("%25")
            '/' -> out.append("%2F")
            '#' -> out.append("%23")
            ':' -> out.append("%3A")
            else -> out.append(ch)
        }
    }
    return out.toString()
}

private fun reconcileStreamingDetailsSlots(
    store: DetailsExpansionStore,
    containerKey: String,
    blocks: List<TimelineBlock>,
    childPaths: List<String>,
) {
    val currentSlots = buildList {
        blocks.forEachIndexed { index, block ->
            if (block is TimelineBlock.DetailsBlock) {
                add(DetailsSlotSnapshot(block.summary?.trim().orEmpty(), childPaths[index]))
            }
        }
    }
    val previousSlots = store.lastSlotsByContainer[containerKey]
    if (previousSlots != null && currentSlots.isNotEmpty()) {
        migrateGrownSummaryKeys(store.expandedByKey, previousSlots, currentSlots)
    }
    store.lastSlotsByContainer[containerKey] = currentSlots
}

private fun migrateGrownSummaryKeys(
    expandedByKey: SnapshotStateMap<String, Boolean>,
    previousSlots: List<DetailsSlotSnapshot>,
    currentSlots: List<DetailsSlotSnapshot>,
) {
    val currentKeys = currentSlots.mapTo(HashSet()) { it.key }
    val limit = minOf(previousSlots.size, currentSlots.size)
    for (index in 0 until limit) {
        val prev = previousSlots[index]
        val curr = currentSlots[index]
        val isGrownPrefix = prev.key != curr.key &&
            prev.key !in currentKeys &&
            (prev.summary.isEmpty() || curr.summary.startsWith(prev.summary))
        if (isGrownPrefix) migrateKeySubtree(expandedByKey, prev.key, curr.key)
    }
}

private fun migrateKeySubtree(
    expandedByKey: SnapshotStateMap<String, Boolean>,
    oldKey: String,
    newKey: String,
) {
    if (!expandedByKey.containsKey(newKey)) {
        expandedByKey.remove(oldKey)?.let { expandedByKey[newKey] = it }
    }
    val oldPrefix = "$oldKey/d"
    val descendants = expandedByKey.keys.filter { it.startsWith(oldPrefix) }
    for (descendant in descendants) {
        val migrated = "$newKey/d${descendant.removePrefix(oldPrefix)}"
        if (!expandedByKey.containsKey(migrated)) {
            expandedByKey.remove(descendant)?.let { expandedByKey[migrated] = it }
        }
    }
}

@Composable
private fun DetailsBody(
    blocks: List<TimelineBlock>,
    isStreaming: Boolean,
    colors: MarkdownColors,
    compact: Boolean,
    depth: Int,
    parentPath: String,
) {
    val visibleBlocks = remember(blocks) { filterVisibleMarkdownBlocks(blocks) }
    if (visibleBlocks.isEmpty()) return

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(Dimensions.StrokeHairline)
            .background(MaterialTheme.colorScheme.outlineVariant),
    )
    CompositionLocalProvider(LocalMarkdownDetailsDepth provides depth + 1) {
        MarkdownBlockColumn(
            blocks = visibleBlocks,
            isStreaming = isStreaming,
            colors = colors,
            pathPrefix = "$parentPath/d",
            compact = compact,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
        )
    }
}
