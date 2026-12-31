package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin

/** 展示进度仅用于排版，完整会话事实由上层保管。 */
internal data class StreamingPresentationFrame(
    val text: String,
    val active: Boolean = false,
    val batchId: Long = 0L,
    val start: Int = 0,
    val end: Int = 0,
    val hapticEligible: Boolean = false,
    val advancedGraphemes: Int = 0,
    val liveSourceRanges: List<IntRange> = emptyList(),
    val sourceStart: Int = 0,
)

/** 列表中的思考卡和正文共享宿主的帧时钟与可见状态。 */
internal val LocalStreamingPresentationRegistry = staticCompositionLocalOf<StreamingPresentationRegistry?> { null }

/** 推进思考和旧轮正文的可见前缀。这些呈现没有触觉回馈。 */
@Stable
internal class LocalStreamingPresentationDriver(
    initialText: String,
    initialLive: Boolean,
    private var recovering: Boolean = false,
) {
    private val engine = StreamingPresentationState(initialText = initialText, initialRevision = 0L)
    private var revision = 0L
    private var nextBatch = 0L
    private var lastLive = initialLive

    var frame by mutableStateOf(StreamingPresentationFrame(initialText, initialLive, start = initialText.length, end = initialText.length))
        private set
    var hasPending by mutableStateOf(false)
        private set
    val receivedText get() = engine.receivedText

    fun sync(
        text: String, live: Boolean, nowNanos: Long, origin: StreamPresentationOrigin = StreamPresentationOrigin.LIVE,
        snapshotTextLength: Int = 0, sourceStart: Int = 0,
    ) {
        if (text != receivedText) revision++
        val ended = lastLive && !live
        lastLive = live
        val advance = engine.update(text, revision, origin, live, nowNanos, revealFromOffset = sourceStart,
            snapshotTextLength = snapshotTextLength, resume = recovering)
        // 思考正文收到结束标记时也要同步收尾，历史续读保留原有进度。
        publish(engine.finishLiveReply(advance, ended, recovering))
        recovering = false
    }

    fun advance(nowNanos: Long) = publish(engine.advance(nowNanos))

    fun moveToReadOffset(offset: Int) = publish(engine.moveToReadOffset(offset))

    private fun publish(advance: StreamingRevealAdvance) {
        hasPending = engine.needsFrame
        val active = lastLive || engine.isPresenting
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

@Composable
internal fun rememberLocalStreamingFrame(
    driver: LocalStreamingPresentationDriver, text: String, live: Boolean, enabled: Boolean = true, sourceStart: Int = 0,
): StreamingPresentationFrame {
    LaunchedEffect(driver, text, live, enabled, sourceStart) {
        if (enabled) withFrameNanos { driver.sync(text, live, it, sourceStart = sourceStart) }
    }
    LaunchedEffect(driver, driver.hasPending, enabled) {
        while (enabled && driver.hasPending) withFrameNanos { driver.advance(it) }
    }
    return driver.frame
}
