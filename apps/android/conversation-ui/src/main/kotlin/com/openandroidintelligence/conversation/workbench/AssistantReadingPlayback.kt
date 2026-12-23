package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import com.openandroidintelligence.conversation.assistant.AssistantReadingBinding
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.delay

/** 助手跨进程取得共享进度后才开始呈现正文，实际排版回调仍共用工作台逻辑。 */
class AssistantReadingPlayback internal constructor(
    val entries: List<TimelineEntry>,
    val presentations: StreamingPresentationRegistry,
)

private class ReadingSender(var save: ((ConversationReadingProgress, Boolean) -> Unit)?)

@Composable
fun rememberAssistantReadingPlayback(
    entries: List<TimelineEntry>,
    threadId: String?,
    binding: AssistantReadingBinding?,
    generation: GenerationState?,
    interactive: Boolean = false,
): AssistantReadingPlayback {
    val active = binding?.takeIf { it.target.conversationId == threadId }
    val owner = active?.target ?: threadId
    val loaded = active?.state?.let { it.available && !it.loading } == true
    // 旧会话销毁时只能回传给原身份，即便同一组合已收到新会话。
    val sender = remember(owner) { ReadingSender(active?.save) }
    SideEffect { sender.save = active?.save }
    val reading = remember(owner, loaded) {
        active?.takeIf { loaded }?.let { value ->
            TimelineReadingPlayback(value.state.progress) { progress, flush -> sender.save?.invoke(progress, flush) }
        }
    }
    reading?.canRecord = { entry -> entry.key !in active?.incompleteKeys.orEmpty() }
    reading?.canRecordThought = { entry -> entry.key !in active?.incompleteThoughtKeys.orEmpty() }
    DisposableEffect(reading) { onDispose { reading?.flush() } }
    SideEffect {
        if (active?.state?.emptyConversation == true && entries.isEmpty()) reading?.openedEmpty()
    }
    val restored = rememberAssistantPrefetch(entries, active?.incompleteKeys.orEmpty(), reading)
    val prepared = prepareAssistantReadingEntries(restored, active, reading, interactive)
    val presentations = rememberStreamingPresentations(prepared, owner, generation = generation)
    presentations.reading = reading
    return remember(prepared, presentations) { AssistantReadingPlayback(prepared, presentations) }
}

/** 展开前已经收到的实时正文可以续读，只有展开后到达的后缀继续按实时来源呈现。 */
@Composable
private fun rememberAssistantPrefetch(
    entries: List<TimelineEntry>,
    incomplete: Set<String>,
    reading: TimelineReadingPlayback?,
): List<TimelineEntry> {
    val prefetched = remember(reading) {
        if (reading == null) emptyMap() else entries.filter { it.isAnswerEligible() && it.key !in incomplete }
            .associateBy { it.key }
    }
    return remember(entries, incomplete, prefetched) {
        if (prefetched.isEmpty()) entries else entries.map { entry ->
            val baseline = prefetched[entry.key]?.takeUnless { entry.key in incomplete }
            if (baseline == null) entry else entry.withAssistantRestoredPrefix(baseline)
        }
    }
}

private fun TimelineEntry.withAssistantRestoredPrefix(previous: TimelineEntry): TimelineEntry {
    val metadata = presentation ?: return this
    if (metadata.origin != StreamPresentationOrigin.LIVE || metadata.snapshotTextLength >= previous.text.length) return this
    if (!TimelineReplyIdentity(previous).matchesMessage(this) || !text.startsWith(previous.text)) return this
    return copy(presentation = metadata.copy(snapshotTextLength = previous.text.length))
}

@Composable
private fun prepareAssistantReadingEntries(
    entries: List<TimelineEntry>,
    binding: AssistantReadingBinding?,
    reading: TimelineReadingPlayback?,
    interactive: Boolean,
): List<TimelineEntry> {
    val incomplete = binding?.incompleteKeys.orEmpty()
    val prepared = remember(entries, reading, incomplete, binding?.state?.loading) {
        prepareAssistantSnapshot(entries, reading, incomplete, binding?.state?.loading == true)
    }
    val next = reading?.nextKey
    val reduced = LocalMotionPolicy.current.isReduced
    LaunchedEffect(reading, next, reduced) {
        if (reading != null && next != null) {
            if (!reduced) delay(reading.turnDelayMillis)
            reading.revealTurn(next)
        }
    }
    return reading?.visible(prepared, interactive || reduced || incomplete.isNotEmpty()) ?: prepared
}

private fun prepareAssistantSnapshot(
    entries: List<TimelineEntry>,
    reading: TimelineReadingPlayback?,
    incomplete: Set<String>,
    loading: Boolean,
): List<TimelineEntry> {
    if (loading) return entries.filterNot { it.isAnswerEligible() && !it.executionFact }
    if (reading == null) return entries
    // 预算裁剪的首尾文字继续按原投影显示，不能用缺失的前缀驱动补播。
    return reading.prepare(entries).mapIndexed { i, entry ->
        if (entry.key in incomplete) entries[i] else entry
    }
}
