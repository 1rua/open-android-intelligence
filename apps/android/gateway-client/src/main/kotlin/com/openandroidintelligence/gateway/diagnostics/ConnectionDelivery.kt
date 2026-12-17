package com.openandroidintelligence.gateway.diagnostics

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicIntegerArray

/** 只登记正在交付的阶段计数。极短突发也可能在慢操作定时器触发前结束连接。 */
object ConnectionDelivery {
    enum class Stage(val field: String) {
        CARRIER_SEND("carrierSend"),
        REPOSITORY_SEND("repositorySend"),
        REPOSITORY_CONSUME("repositoryConsume"),
        REPOSITORY_ON_EVENT("repositoryCallback"),
        TRANSFER_CLOSE("transferClose"),
    }

    private class Counters {
        val stages = AtomicIntegerArray(Stage.entries.size)
        var active = 0
    }

    private val pending = ConcurrentHashMap<Long, Counters>()

    suspend fun <T> observe(generation: Long, stage: Stage, action: suspend () -> T): T {
        pending.compute(generation) { _, previous ->
            (previous ?: Counters()).apply {
                active++
                stages.incrementAndGet(stage.ordinal)
            }
        }
        try {
            return action()
        } finally {
            pending.computeIfPresent(generation) { _, counts ->
                counts.stages.decrementAndGet(stage.ordinal)
                counts.active--
                counts.takeIf { it.active > 0 }
            }
        }
    }

    internal fun snapshot(generation: Long): Map<String, Int> {
        val counts = pending[generation] ?: return emptyMap()
        return Stage.entries.associate { it.field to counts.stages.get(it.ordinal) }
    }
}
