package com.openandroidintelligence.conversation.workbench

/** 只跟踪最近一次到达时间。新分片直接更新目标，不让长回复排队播放。 */
internal class ReplyCatchUp {
    private var lastArrival: Long? = null
    private var intervalNanos = DefaultInterval

    fun received(now: Long, live: Boolean) {
        val gap = lastArrival?.let { now - it }
        lastArrival = now
        // 同一屏幕帧合并的突发内容与恢复快照只做短过渡。
        intervalNanos = if (!live || gap == null || gap > 300_000_000L) DefaultInterval
            else gap.coerceIn(48_000_000L, 144_000_000L)
    }

    fun next(remaining: Int, previous: Long, now: Long): Int {
        // 按分片间隔分配完整字素。帧延误时直接跟上，避免反复绘制已经过时的前缀。
        val window = (lastArrival ?: previous) + intervalNanos - previous
        val elapsed = now - previous
        if (elapsed >= window) return remaining
        return (remaining * elapsed / window).toInt().coerceAtLeast(1)
    }

    companion object {
        const val ResumeMillis = 128L
        private const val DefaultInterval = ResumeMillis * 1_000_000L
    }
}
