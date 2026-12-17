package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 用合成宿主字节复现现场批次，正文大小可通过环境变量覆盖。 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteReplayLoadTest {
    private enum class Stimulus { NORMAL, WAIT_TRANSFER_READ, PAUSE_CONSUMER, PAUSE_CONSUMER_WITH_LIVE, PAUSE_RPC_DISPATCH }

    private data class Batch(val kind: String, val number: Int, val size: Int)
    private data class MessageMark(val id: String, val bytes: Int? = null, val tail: String? = null)

    @Test fun 分片暂停后有序交付回放且原连接仍可查询() = runTest {
        val batch = Batch("focused", 1, 129)
        val outcome = runScenario(Stimulus.WAIT_TRANSFER_READ, batch, 1_024, 201)
        outcome.writeLog()
        outcome.assertHealthy()
    }

    @Test fun 采样现场批次和队列容量边界() = runTest {
        val textBytes = System.getenv("OAI_REMOTE_REPLAY_TEXT_BYTES")?.toInt() ?: 1_024
        require(textBytes in 1..32_768) { "请选择 1 到 32768 字节的合成行正文" }
        val boundary = listOf(127, 128, 129).mapIndexed { index, size -> Batch("boundary", index + 1, size) }
        val observed = listOf(151, 197, 128, 83, 155, 146, 143, 112, 25)
            .mapIndexed { index, size -> Batch("field", index + 1, size) }
        var generation = 201L
        for (stimulus in Stimulus.entries) {
            for (batch in boundary + observed) {
                val outcome = runScenario(stimulus, batch, textBytes, generation++)
                outcome.writeLog()
                outcome.assertHealthy()
            }
        }
    }

    private suspend fun TestScope.runScenario(
        stimulus: Stimulus, batch: Batch, textBytes: Int, generation: Long,
    ): ReplayOutcome {
        val host = RemoteStreamTestHost()
        val identity = identity(generation)
        val rpc = RemoteRpcSession(identity, setOf("codex.appserver.v1"), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val local = RemoteLocalIds.encode("fixture-thread")
        val repo = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local })
        val scope = ConversationScope("fixture-profile", "fixture-endpoint", "fixture-account", "fixture-install")
        val observations = ReplayObservations(generation, host, { currentTime })
        val pause = CompletableDeferred<Unit>()
        val consumer = backgroundScope.launch {
            repo.observeEvents(scope).collect { event ->
                val message = (event as? VerifiedConversationEvent.TimelineUpsert)?.message ?: return@collect
                observations.delivered(mark(message))
                if (message.id == UI_PRIMER) pause.await()
            }
        }
        return observations.capture {
            try {
                repo.timeline(local, PageRequest())
                observations.begin()
                val sample = executeTraffic(stimulus, batch, textBytes, host, pause, rpc)
                val metrics = observations.delivery(sample.expected)
                val freshRpc = if (observations.hasConnectionEnd()) probeFreshConnection(identity) else null
                val lastEvent = observations.eventCount()
                rpc.close()
                runCurrent()
                ReplayOutcome(stimulus.name, batch.kind, batch.number, batch.size, textBytes,
                    host.traffic(), sample, metrics, freshRpc, observations.diagnostics(lastEvent))
            } finally {
                pause.complete(Unit)
                consumer.cancel()
                repo.close()
                rpc.close()
            }
        }
    }

    private suspend fun TestScope.executeTraffic(
        stimulus: Stimulus, batch: Batch, textBytes: Int, host: RemoteStreamTestHost,
        pause: CompletableDeferred<Unit>, rpc: RemoteRpcSession,
    ): ReplayTraffic {
        val expected = mutableListOf<MessageMark>()
        val transfer = prime(stimulus, host, expected)
        val start = System.nanoTime()
        offerReplay(stimulus, batch.size, textBytes, host, expected)
        runCurrent()
        val offeredMicros = (System.nanoTime() - start) / 1_000L
        val duringPause = if (transfer != null || hasPausedConsumer(stimulus)) {
            advanceTimeBy(HOLD_MS)
            runCurrent()
            probe(rpc)
        } else null
        val drainStart = System.nanoTime()
        if (transfer != null) host.completeTransfer(transfer)
        pause.complete(Unit)
        runCurrent()
        val afterResume = probe(rpc)
        runCurrent()
        val drainMicros = (System.nanoTime() - drainStart) / 1_000L
        return ReplayTraffic(expected, duringPause, afterResume, offeredMicros, drainMicros)
    }

    private suspend fun TestScope.prime(
        stimulus: Stimulus, host: RemoteStreamTestHost, expected: MutableList<MessageMark>,
    ): JsonValue? {
        if (hasPausedConsumer(stimulus)) {
            expected += MessageMark(UI_PRIMER)
            host.offerReply(UI_PRIMER)
            runCurrent()
        }
        if (stimulus != Stimulus.WAIT_TRANSFER_READ) return null
        val transfer = host.replyFrame(TRANSFER_PRIMER)
        expected += MessageMark(TRANSFER_PRIMER)
        host.offerTransfer(transfer)
        runCurrent()
        check(host.readRequest.isCompleted) { "分片读取未到达传输入口" }
        return transfer
    }

    private suspend fun TestScope.offerReplay(
        stimulus: Stimulus, count: Int, textBytes: Int, host: RemoteStreamTestHost, expected: MutableList<MessageMark>,
    ) {
        val body = "r".repeat(textBytes)
        var liveCount = 0
        for (index in 1..count) {
            val id = "fixture-replay-$index"
            expected += MessageMark(id)
            host.offerFrame(host.replyFrame(id, body))
            // 暂停 RPC 调度时，同一个回调批次内不运行收包协程。
            if (stimulus != Stimulus.PAUSE_RPC_DISPATCH) runCurrent()
            if (stimulus == Stimulus.PAUSE_CONSUMER_WITH_LIVE && index % 8 == 0) {
                liveCount++
                val delta = "d${liveCount.toString().padStart(3, '0')}|"
                expected += MessageMark(LIVE_ID, liveCount * delta.length, delta)
                host.offerFrame(host.deltaFrame(LIVE_ID, delta))
                runCurrent()
            }
        }
    }

    private suspend fun probe(rpc: RemoteRpcSession): String {
        try {
            val result = rpc.invoke("codex.app.call", obj("method" to "project/list", "params" to obj()), timeoutMs = 1_000L)
            check(result.at("data") is JsonValue.JArray) { "查询没有返回工作区列表" }
            return "OK"
        } catch (failure: RemoteRpcException) {
            return failure.code
        }
    }

    private suspend fun TestScope.probeFreshConnection(identity: RemoteRpcConnectionScope): String {
        val rpc = RemoteRpcSession(identity.copy(generation = identity.generation + 10_000), emptySet(),
            RemoteStreamTestHost(), backgroundScope)
        try {
            return probe(rpc)
        } finally {
            rpc.close()
        }
    }

    private fun mark(message: TimelineMessage): MessageMark {
        if (message.id != LIVE_ID) return MessageMark(message.id)
        val body = message.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
        return MessageMark(message.id, body.encodeToByteArray().size, body.takeLast(5))
    }

    private fun hasPausedConsumer(stimulus: Stimulus) =
        stimulus == Stimulus.PAUSE_CONSUMER || stimulus == Stimulus.PAUSE_CONSUMER_WITH_LIVE

    private fun identity(generation: Long) = RemoteRpcConnectionScope(
        "https://fixture-origin.example", "fixture-account", "fixture-host", "fixture-client", "fixture-connection", generation,
    )

    private class ReplayTraffic(
        val expected: List<MessageMark>,
        val rpcDuringPause: String?,
        val rpcAfterResume: String,
        val offerMicros: Long,
        val drainMicros: Long,
    )

    private class ReplayOutcome(
        val stimulus: String,
        val batchKind: String,
        val batchNumber: Int,
        val replayFrames: Int,
        val textBytes: Int,
        val transport: RemoteStreamTestHost.Traffic,
        val sample: ReplayTraffic,
        val delivery: DeliveryResult,
        val freshRpc: String?,
        val diagnostic: Map<String, Any?>,
    ) {
        fun assertHealthy() {
            val scenario = "$stimulus $batchKind/$batchNumber，共 $replayFrames 帧"
            assertEquals("$scenario 完整有序交付", sample.expected.size, delivery.orderedPrefix)
            assertEquals("$scenario 没有重复消息", sample.expected.size, delivery.receivedMessages)
            sample.rpcDuringPause?.let { assertEquals("$scenario 暂停期间 RPC 可用", "OK", it) }
            assertEquals("$scenario 恢复后 RPC 可用", "OK", sample.rpcAfterResume)
            assertNull("$scenario 连接保持", diagnostic["firstClose"])
            assertNull("$scenario 队列在预算内", diagnostic["firstQueueFull"])
        }

        fun writeLog() {
            val fields = mapOf(
                "stimulus" to stimulus,
                "batch" to batchKind,
                "batchNumber" to batchNumber,
                "replayFrames" to replayFrames,
                "textBytes" to textBytes,
                "offeredEvents" to transport.offeredEvents,
                "offeredBytes" to transport.offeredBytes,
                "callbackEvents" to transport.callbackEvents,
                "callbackBytes" to transport.callbackBytes,
                "maxFrameBytes" to transport.maxFrameBytes,
                "offerMicros" to sample.offerMicros,
                "drainMicros" to sample.drainMicros,
                "expectedMessages" to sample.expected.size,
                "receivedReplay" to delivery.receivedReplay,
                "receivedLive" to delivery.receivedLive,
                "receivedMessages" to delivery.receivedMessages,
                "orderedPrefix" to delivery.orderedPrefix,
                "firstReceivedMs" to delivery.firstReceivedMs,
                "lastReceivedMs" to delivery.lastReceivedMs,
                "rpcDuringPause" to sample.rpcDuringPause,
                "rpcAfterResume" to sample.rpcAfterResume,
                "freshRpcAfterClose" to freshRpc,
            )
            println("REMOTE_REPLAY_LOAD " + Json.canonical(Json.of(fields + diagnostic)))
        }
    }

    private data class DeliveryResult(
        val receivedReplay: Int,
        val receivedLive: Int,
        val receivedMessages: Int,
        val orderedPrefix: Int,
        val firstReceivedMs: Long?,
        val lastReceivedMs: Long?,
    )

    private class ReplayObservations(
        private val generation: Long,
        private val host: RemoteStreamTestHost,
        private val virtualTime: () -> Long,
    ) {
        private data class Event(val at: Long, val offered: Int, val payload: JsonValue)
        private val events = mutableListOf<Event>()
        private val items = mutableListOf<Pair<Long, MessageMark>>()
        private var started = 0L

        fun begin() {
            events.clear()
            started = virtualTime()
        }
        fun delivered(message: MessageMark) {
            items += (virtualTime() - started) to message
        }
        fun eventCount() = events.size
        fun hasConnectionEnd() = events.any { it.payload.text("type") == "RPC_END" }

        suspend fun <T> capture(block: suspend () -> T): T {
            val previous = GatewayLog.sink
            GatewayLog.sink = { tag, message -> if (tag == "OaiConnection") record(RemoteWireJson.parse(message)) }
            try {
                return block()
            } finally {
                GatewayLog.sink = previous
            }
        }

        private fun record(payload: JsonValue) {
            if (payload.number("generation") == generation) {
                events += Event(virtualTime() - started, host.traffic().offeredEvents, payload)
            }
        }

        fun delivery(expected: List<MessageMark>): DeliveryResult {
            val marks = items.map { it.second }
            return DeliveryResult(
                receivedReplay = marks.count { it.id.startsWith("fixture-replay-") },
                receivedLive = marks.count { it.id == LIVE_ID },
                receivedMessages = marks.size,
                orderedPrefix = expected.zip(marks).takeWhile { (wanted, actual) -> wanted == actual }.size,
                firstReceivedMs = items.firstOrNull()?.first,
                lastReceivedMs = items.lastOrNull()?.first,
            )
        }

        fun diagnostics(beforeCleanup: Int): Map<String, Any?> {
            val live = events.take(beforeCleanup)
            val ended = live.firstOrNull { it.payload.text("type") == "RPC_END" }
            val full = live.firstOrNull {
                it.payload.text("type") == "RPC_QUEUE" && it.payload.text("result") in setOf("FULL", "BYTE_LIMIT")
            }
            return mapOf(
                "firstClose" to ended?.payload?.text("reason"),
                "firstCloseMs" to ended?.at,
                "firstQueueFull" to full?.payload?.text("reason"),
                "firstQueueFullResult" to full?.payload?.text("result"),
                "firstQueueFullAtOffer" to full?.offered,
                "firstQueueFullMs" to full?.at,
                "fullDepth" to full?.payload?.number("depth"),
                "incoming" to queueMetrics("INCOMING"),
                "subscriber" to queueMetrics("SUBSCRIBER"),
            )
        }

        private fun queueMetrics(stage: String): Map<String, Long?> {
            val samples = events.map { it.payload }.filter { it.text("type") == "RPC_QUEUE" && it.text("reason") == stage }
            return mapOf(
                "peakDepth" to samples.mapNotNull { it.number("peakDepth") }.maxOrNull(),
                "peakBytes" to samples.mapNotNull { it.number("peakBytes") }.maxOrNull(),
                "maxWaitMs" to samples.mapNotNull { it.number("maxWaitMs") }.maxOrNull(),
            )
        }
    }

    private companion object {
        const val HOLD_MS = 500L
        const val UI_PRIMER = "fixture-ui-primer"
        const val TRANSFER_PRIMER = "fixture-transfer-primer"
        const val LIVE_ID = "fixture-live"
    }
}
