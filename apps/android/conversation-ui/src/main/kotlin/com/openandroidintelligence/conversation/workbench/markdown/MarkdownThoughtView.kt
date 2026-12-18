package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.components.DisclosureCard
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 独立调用时的思维链流式呈现驱动器：复用与正文完全一致的 [StreamingPresentationState]
 * 逐字素推进引擎与 250ms 终态排空机制，放在 [ExpandableRegion] 外层以保留进度。
 */
@Stable
internal class LocalThoughtPresentationDriver(
    initialText: String,
    initialLive: Boolean,
) {
    private val engine = StreamingPresentationState(initialText = initialText, initialRevision = 0L)
    private var revision = 0L
    private var nextBatch = 0L
    private var lastText = initialText
    private var lastLive = initialLive

    var frame by mutableStateOf(
        StreamingPresentationFrame(
            text = engine.displayedText,
            active = initialLive,
            batchId = 0L,
            start = engine.revealOffset,
            end = engine.revealOffset,
        ),
    )
        private set

    var hasPending by mutableStateOf(false)
        private set

    fun sync(text: String, live: Boolean, nowNanos: Long) {
        if (text == lastText && live == lastLive && !engine.needsFrame) {
            if (!live && !engine.isPresenting && frame.active) {
                frame = frame.copy(active = false)
            }
            return
        }
        if (text != lastText) revision++
        lastText = text
        lastLive = live
        val advance = engine.update(
            text = text,
            revision = revision,
            origin = StreamPresentationOrigin.LIVE,
            streaming = live,
            nowNanos = nowNanos,
        )
        publish(advance, live)
    }

    fun advance(nowNanos: Long) {
        publish(engine.advance(nowNanos), lastLive)
    }

    private fun publish(advance: StreamingRevealAdvance, live: Boolean) {
        hasPending = engine.needsFrame
        val active = live || engine.isPresenting
        val previous = frame
        if (advance.changed) {
            frame = StreamingPresentationFrame(
                text = engine.displayedText,
                active = active,
                batchId = ++nextBatch,
                start = if (advance.corrected) engine.revealOffset else advance.startOffset,
                end = engine.revealOffset,
            )
        } else if (previous.active != active || previous.text != engine.displayedText) {
            frame = previous.copy(text = engine.displayedText, active = active)
        }
    }
}

/**
 * 思维链流式呈现容器：对齐 [StreamingReplyBody] 的 `mountedBatch`、`committedFrame` 门控与
 * 增量 `sourceRevealStart..sourceRevealEnd` 渐显范围，且不触发触觉回馈。
 */
@Composable
internal fun StreamingThoughtBody(
    thoughtText: String,
    frame: StreamingPresentationFrame?,
    live: Boolean,
    reduceMotion: Boolean,
    identityKey: Any,
    modifier: Modifier = Modifier,
    content: @Composable (blocks: List<TimelineBlock>, active: Boolean) -> Unit,
) {
    val mountedBatch = remember(identityKey) { frame?.batchId ?: 0L }
    val displayed = if (reduceMotion) thoughtText else (frame?.text ?: thoughtText)
    val document = rememberStreamingMarkdownDocument(displayed, narrative = true)
    var committedFrame by remember(identityKey) { mutableStateOf<StreamingPresentationFrame?>(null) }
    val renderFrame = committedPresentation(document.sourceText == displayed, frame, committedFrame)
    SideEffect { if (document.sourceText == displayed) committedFrame = frame }

    val active = live || hasLiveContent(frame, document.sourceText != displayed)
    val presentation = thoughtPresentation(renderFrame, mountedBatch, displayed, active, reduceMotion)
    StreamingMarkdownContainer(
        sourceText = displayed,
        presentation = presentation,
        document = document,
        modifier = modifier,
    ) {
        content(document.blocks, active)
    }
}

private fun thoughtPresentation(
    renderFrame: StreamingPresentationFrame?, mountedBatch: Long, displayed: String, active: Boolean, reduceMotion: Boolean,
): StreamingTextPresentation {
    val newBatch = !reduceMotion && renderFrame != null && renderFrame.batchId > mountedBatch
    val revealStart = if (newBatch) renderFrame!!.start else renderFrame?.end ?: displayed.length
    val revealEnd = renderFrame?.end ?: displayed.length

    return StreamingTextPresentation(
        batchId = renderFrame?.batchId ?: 0L,
        sourceRevealStart = revealStart.coerceIn(0, displayed.length),
        sourceRevealEnd = revealEnd.coerceIn(0, displayed.length),
        active = active,
        reduceMotion = reduceMotion,
        onVisibleAdvance = {},
        hapticSourceRanges = emptyList(),
    )
}

/**
 * 思维链呈现卡片 (Thought Card)：展示推理思考过程（规格 §4.1）。
 *
 * 状态与交互：
 * - **流式**：默认展开，标题「正在思考」+ 加载指示器，正文接入 [StreamingThoughtBody] 逐字素渐显与光标，liveRegion=Polite；
 * - **完成**：自动收起，标题「已思考 · N 字 · 可选耗时 · 点击展开/收起」；
 * - **中断**（未闭合但消息已不再流式）：标题「思考已中断 · N 字 · 点击展开」，warning 色 + 图标；
 * - **空内容**：流式中只显示光标，结束后显示「无思考内容」；
 * - 用户点击标题后记录 override，后续流式完成不再强制重置展开状态。
 *
 * 正文走 [MarkdownParser.parseNarrative] + [MarkdownDocumentView]：
 * 不识别 `<think>` / `<tool_call>`，避免思考正文里再嵌套出思考卡；
 * 通过 [LocalMarkdownCompact] 使用主题的紧凑正文字阶。
 *
 * @param timingKey 宿主提供的耗时观察 key（`<entryKey>#<blockIndex>`）；
 *   为 null 时不显示耗时。
 * @param observeTiming 过程卡已在外层观察步骤耗时时传入 false。
 */
@Composable
fun MarkdownThoughtBlockView(
    block: TimelineBlock.ThoughtBlock,
    isStreaming: Boolean = false,
    modifier: Modifier = Modifier,
    timingKey: String? = null,
    thoughtKey: String? = timingKey,
    presentations: StreamingPresentationRegistry? = LocalStreamingPresentationRegistry.current,
    observeTiming: Boolean = true,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val live = isStreaming && !block.isComplete
    val expandable = block.thought.isNotBlank() || live
    // 记录手动选择，流式回复结束时不覆盖已经展开或收起的状态。
    var userExpanded by remember { mutableStateOf<Boolean?>(null) }
    val expanded = userExpanded ?: live
    if (observeTiming) ObserveExecutionTiming(timingKey, live)
    val duration = timingKey?.let { LocalExecutionTiming.current?.durationOf(it) }
    val stream = rememberThoughtStream(block.thought, live, reduced, thoughtKey, presentations)
    val labels = thoughtToggleLabels(expandable, expanded)

    DisclosureCard(
        expanded = expandable && expanded,
        onExpandedChange = if (expandable) { { next -> userExpanded = next } } else null,
        modifier = modifier.fillMaxWidth(),
        enabled = expandable,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        toggleClickLabel = labels.first,
        toggleStateDescription = labels.second,
        header = {
            ThoughtHeader(block, live, expanded, expandable, duration)
        },
        expandedContent = {
            ThoughtContent(block.thought, live, reduced, stream)
        },
    )
}

@Composable
private fun thoughtToggleLabels(expandable: Boolean, expanded: Boolean): Pair<String?, String?> {
    if (!expandable) return null to null
    val action = if (expanded) UiR.string.conv_thought_action_collapse_label else UiR.string.conv_thought_action_expand_label
    val state = if (expanded) UiR.string.conv_assistant_state_expanded else UiR.string.conv_assistant_state_collapsed
    return stringResource(action) to stringResource(state)
}

private data class ThoughtStream(val frame: StreamingPresentationFrame?, val identity: Any)

/** 流式驱动留在折叠区域外，收起过程时继续接收进度。 */
@Composable
private fun rememberThoughtStream(
    text: String,
    live: Boolean,
    reduced: Boolean,
    key: String?,
    presentations: StreamingPresentationRegistry?,
): ThoughtStream {
    if (presentations != null && key != null) return ThoughtStream(presentations.thoughtFrameFor(key, live), key)
    val driver = remember(key) {
        LocalThoughtPresentationDriver(initialText = if (live && !reduced) "" else text, initialLive = live)
    }
    LaunchedEffect(driver, text, live, reduced) {
        if (!reduced) withFrameNanos { driver.sync(text, live, it) }
    }
    LaunchedEffect(driver, driver.hasPending, reduced) {
        if (!reduced) {
            while (driver.hasPending) withFrameNanos { driver.advance(it) }
        }
    }
    return ThoughtStream(driver.frame, key ?: driver)
}

@Composable
private fun thoughtLabel(
    text: String, live: Boolean, interrupted: Boolean, expanded: Boolean, duration: Long?,
): String {
    if (live) {
        return stringResource(if (expanded) UiR.string.conv_thought_live_expanded else UiR.string.conv_thought_live_collapsed)
    }
    if (text.isBlank()) {
        return stringResource(if (interrupted) UiR.string.conv_thought_interrupted_empty else UiR.string.conv_thought_empty)
    }
    val durationSuffix = duration?.let { " · ${formatExecutionDuration(it)}" } ?: ""
    val action = if (expanded) UiR.string.conv_thought_action_click_collapse else UiR.string.conv_thought_action_click_expand
    return stringResource(
        if (interrupted) UiR.string.conv_thought_interrupted_with_content else UiR.string.conv_thought_completed_with_content,
        text.length,
        durationSuffix,
        stringResource(action),
    )
}

@Composable
private fun ThoughtHeader(
    block: TimelineBlock.ThoughtBlock,
    live: Boolean,
    expanded: Boolean,
    expandable: Boolean,
    duration: Long?,
) {
    val interrupted = !live && !block.isComplete
    val headerColor = when {
        live -> MaterialTheme.colorScheme.primary
        interrupted -> LocalAppStateColors.current.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val rotation = com.openandroidintelligence.conversation.components.rememberExpandChevronRotation(
        expanded = expanded,
        label = "thought-chevron",
    )
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Text(
            text = thoughtLabel(block.thought, live, interrupted, expanded, duration),
            style = AppTextStyles.Thought,
            color = headerColor,
            modifier = Modifier.weight(1f),
        )
        if (live) TypingDots()
        if (interrupted) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = stringResource(UiR.string.conv_thought_interrupted_cd),
                tint = headerColor,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
        }
        if (expandable) {
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(Dimensions.SmallIcon).rotate(rotation),
            )
        }
    }
}

@Composable
private fun ThoughtContent(text: String, live: Boolean, reduced: Boolean, stream: ThoughtStream) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(
            start = Dimensions.SpaceCompact,
            end = Dimensions.SpaceCompact,
            bottom = Dimensions.SpaceCompact,
        ),
    ) {
        Spacer(Modifier.height(Dimensions.SpaceSmall))
        if (text.isBlank()) {
            if (live) StreamingCursor()
            return@Column
        }
        CompositionLocalProvider(LocalMarkdownCompact provides true) {
            val body = if (live) Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
                else Modifier.fillMaxWidth()
            // 末帧排空时仍保留流式容器，避免最后一批文字的渐入被重置。
            if (!reduced && (live || stream.frame != null)) {
                StreamingThoughtBody(
                    thoughtText = text,
                    frame = stream.frame,
                    live = live,
                    reduceMotion = reduced,
                    identityKey = stream.identity,
                    modifier = body,
                ) { blocks, active -> MarkdownDocumentView(blocks = blocks, isStreaming = active) }
            } else {
                val blocks = remember(text) { MarkdownParser.parseNarrative(text) }
                MarkdownDocumentView(blocks = blocks, isStreaming = false, modifier = body)
            }
        }
    }
}
