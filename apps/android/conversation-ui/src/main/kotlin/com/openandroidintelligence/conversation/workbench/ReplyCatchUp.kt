package com.openandroidintelligence.conversation.workbench

/** 对已经拿到的整段回复按累计进度取样。首尾柔和过渡，长文中段接近匀速。 */
internal class ReplyCatchUp(private val size: Int, private val duration: Double = durationFor(size)) {
    private var elapsed = 0.0
    private val slope = (72.0 * duration / size.coerceAtLeast(1)).coerceIn(0.08, 0.88)
    private val ramp = (0.34 / duration).coerceIn(0.05, 0.38)
    private var displayed = 0

    fun next(seconds: Double): Int {
        if (finished) return 0
        elapsed += seconds
        val x = (elapsed / duration).coerceAtMost(1.0)
        val u = minOf(x, 1.0 - x)
        val integral = if (u < ramp) u * u / (2 * ramp) else u - ramp / 2
        val eased = slope * u + (1 - slope) * integral / (1 - ramp)
        val target = (size * (if (x <= 0.5) eased else 1 - eased)).toInt()
        return (target - displayed).also { displayed = target }
    }

    val finished get() = displayed == size

    companion object {
        // 用户确认的预览曲线，单位为完整字素和秒。中间长度连续插值，避免跨档跳变。
        private val samples = listOf(0 to 0.0, 1 to 0.018, 12 to 0.12, 30 to 0.27, 80 to 0.68, 150 to 1.26,
            400 to 3.03, 500 to 3.65, 1000 to 4.5, 4000 to 6.95)

        fun durationFor(size: Int): Double {
            for (i in 1 until samples.size) {
                val (upper, seconds) = samples[i]
                if (size > upper) continue
                val (lower, previous) = samples[i - 1]
                return previous + (seconds - previous) * (size - lower) / (upper - lower)
            }
            return 6.95 + (size - 4000) / 1150.0
        }
    }
}
