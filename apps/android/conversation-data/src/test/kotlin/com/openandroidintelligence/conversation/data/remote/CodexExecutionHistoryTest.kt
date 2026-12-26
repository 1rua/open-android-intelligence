package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.inTimelineOrder
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexExecutionHistoryTest : ExecutionOrderFixture() {
    @Test
    fun `Codex实时原生turnId与历史数字turn序号对齐时活跃工具保持RUNNING不被误改UNKNOWN`() = runTest {
        val projection = RemoteTimelineProjection(local, clock = { 1_000L })
        // 1. 实时链路先用原生 turnId 投影运行中的工具
        projection.accept(codex("turn/started", "turn" to obj("id" to "turn_native_active")))
        projection.accept(
            codex(
                "item/started",
                "turnId" to "turn_native_active",
                "item" to obj("id" to "cmd-live-1", "type" to "commandExecution", "command" to "./gradlew test"),
            ),
        )

        // 2. 随后加载同一会话的 dsh/sessionHistory：历史事件里的 turn 为数字 1，而分页 activeTurnId 为原生 ID
        projection.accept(durable(1, "turn/start", obj("turn" to 0), time = 500L), history = true)
        projection.accept(durable(2, "tool/call", obj("turn" to 0, "callId" to "cmd-old-0", "name" to "bash"), time = 510L), history = true)
        projection.accept(durable(3, "turn/end", obj("turn" to 0, "reason" to obj("kind" to "completed")), time = 520L), history = true)
        projection.accept(durable(4, "turn/start", obj("turn" to 1), time = 1_000L), history = true)
        projection.accept(durable(5, "tool/call", obj("turn" to 1, "callId" to "cmd-live-1", "name" to "commandExecution", "command" to "./gradlew test"), time = 1_010L), history = true)
        projection.accept(durable(6, "tool/call", obj("turn" to 1, "callId" to "cmd-live-2", "name" to "read_file"), time = 1_020L), history = true)
        projection.finishHistoricalReplay(activeGenerationId = "turn_native_active")

        val oldRow = projection.rows.getValue("history-tool:cmd-old-0")
        assertEquals("已结束旧轮次缺结果工具仍应收敛为 UNKNOWN", NativeExecutionStatus.UNKNOWN, oldRow.executionSteps.single().status)

        val activeRow1 = projection.rows.getValue("history-tool:cmd-live-1")
        assertEquals("已绑定原生轮次的工具卡必须保留原生 generationId", "turn_native_active", activeRow1.generationId)
        assertEquals("活跃回合工具绝不能因数字 turn 与原生 activeTurnId 失配被改成 UNKNOWN", NativeExecutionStatus.RUNNING, activeRow1.executionSteps.single().status)

        val activeRow2 = projection.rows.getValue("history-tool:cmd-live-2")
        assertEquals("同活跃数字回合内的其他运行中工具也应保持 RUNNING", NativeExecutionStatus.RUNNING, activeRow2.executionSteps.single().status)

        // 3. 冷打开场景：仓储首次加载仅含数字 turn=1 历史记录且分页声明原生 activeTurnId，同样保持 RUNNING
        val coldRecords = listOf(
            durable(1, "turn/start", obj("turn" to 1), time = 2_000L),
            durable(2, "tool/call", obj("turn" to 1, "callId" to "cmd-cold-1", "name" to "commandExecution"), time = 2_010L),
        )
        val repo = historyRepository("codex") { request ->
            codexHistoryPage(
                obj("cursor" to 2, "nextTurn" to 1, "activeTurnId" to "turn_native_cold", "records" to coldRecords),
                isLatestPage = request.cursor == null,
            )
        }
        try {
            val page = repo.timeline(local, PageRequest())
            val coldStep = page.messages.single { it.id == "history-tool:cmd-cold-1" }.executionSteps.single()
            assertEquals(NativeExecutionStatus.RUNNING, coldStep.status)
        } finally {
            repo.close()
        }
    }

    @Test
    fun `Codex向上翻页时会话级活跃轮次不能让已结束的旧工具保持RUNNING`() = runTest {
        val activeTurnId = "turn_native_current"
        val recentRecords = listOf(
            durable(3, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed"))),
            durable(4, "turn/start", obj("turn" to 2)),
            durable(5, "tool/call", obj("turn" to 2, "callId" to "current-call", "name" to "commandExecution")),
        )
        val olderRecords = listOf(
            durable(1, "turn/start", obj("turn" to 1)),
            durable(2, "tool/call", obj("turn" to 1, "callId" to "older-call", "name" to "commandExecution")),
        )
        // 旧页截在工具调用后，服务端仍可在两页返回同一个会话级 activeTurnId。
        val repo = historyRepository("codex") { request ->
            val latest = request.cursor == null
            codexHistoryPage(
                obj(
                    "cursor" to 5, "nextTurn" to 2, "activeTurnId" to activeTurnId,
                    "records" to if (latest) recentRecords else olderRecords, "hasMore" to latest,
                ),
                isLatestPage = latest,
            )
        }
        try {
            val latest = repo.timeline(local, PageRequest())
            val current = latest.messages.single { it.id == "history-tool:current-call" }
            assertEquals(NativeExecutionStatus.RUNNING, current.executionSteps.single().status)

            val older = repo.timeline(local, PageRequest(cursor = checkNotNull(latest.nextCursor)))
            val old = older.messages.single { it.id == "history-tool:older-call" }
            assertEquals(NativeExecutionStatus.UNKNOWN, old.executionSteps.single().status)
            assertEquals("1", old.generationId)

            val refreshed = repo.fetchReconciliationSnapshot(local)
            assertEquals(activeTurnId, refreshed.activeGenerationId)
            val stillRunning = refreshed.messages.single { it.id == current.id }
            assertEquals(NativeExecutionStatus.RUNNING, stillRunning.executionSteps.single().status)
        } finally {
            repo.close()
        }
    }

    @Test
    fun `Codex首屏只有覆盖日志末尾且未结束轮次匹配Host末轮时才可推断轮次身份`() = runTest {
        val records = listOf(
            durable(4, "turn/start", obj("turn" to 2)),
            durable(5, "tool/call", obj("turn" to 2, "callId" to "unconfirmed-call", "name" to "commandExecution")),
        )
        for ((cursor, nextTurn) in listOf(6 to 2, 5 to 3)) {
            val repo = historyRepository("codex") { request ->
                codexHistoryPage(
                    obj("cursor" to cursor, "nextTurn" to nextTurn, "activeTurnId" to "turn_native_current", "records" to records),
                    isLatestPage = request.cursor == null,
                )
            }
            try {
                val page = repo.timeline(local, PageRequest())
                assertEquals("cursor=$cursor，nextTurn=$nextTurn", NativeExecutionStatus.UNKNOWN, page.messages.single().executionSteps.single().status)
            } finally {
                repo.close()
            }
        }
    }

    @Test
    fun `Codex首屏数字轮次的用户与过程行和实时原生终答归于同一轮`() = runTest {
        val nativeTurn = "turn_native_current"
        val records = listOf(
            durable(4, "turn/start", obj("turn" to 2)),
            durable(5, "user/message", obj("turn" to 2, "message" to obj("id" to "current-user", "content" to listOf(obj("type" to "text", "source" to obj("kind" to "user"), "text" to "排查问题"))))),
            durable(6, "assistant/message", obj("turn" to 2, "message" to obj("id" to "current-process", "content" to listOf(obj("type" to "text", "source" to obj("kind" to "model"), "text" to "正在检查"))))),
            durable(7, "tool/call", obj("turn" to 2, "callId" to "current-call", "name" to "commandExecution")),
        )
        // 最新页可能截在轮中，首条记录并不是 turn/start。
        for (pageRecords in listOf(records, records.drop(1))) {
            val frames = MutableSharedFlow<JsonValue>()
            val repo = historyRepository("codex", followFrames = frames) { request ->
                codexHistoryPage(
                    obj("cursor" to 7, "nextTurn" to 2, "activeTurnId" to nativeTurn, "records" to pageRecords),
                    isLatestPage = request.cursor == null,
                )
            }
            try {
                val firstPage = repo.timeline(local, PageRequest())
                assertEquals(3, firstPage.messages.size)
                assertEquals(NativeExecutionStatus.RUNNING, firstPage.messages.single { it.id == "history-tool:current-call" }.executionSteps.single().status)
                assertEquals(nativeTurn, repo.generationSnapshot.value.generationId)
                assertEquals(GenerationState.RUNNING, repo.generationSnapshot.value.state)

                frames.emit(codex("item/agentMessage/delta", "turnId" to nativeTurn, "itemId" to "current-answer", "delta" to "检查"))
                frames.emit(codex("item/completed", "turnId" to nativeTurn, "item" to obj("id" to "current-answer", "type" to "agentMessage", "text" to "检查完成")))
                frames.emit(codex("turn/completed", "turn" to obj("id" to nativeTurn, "status" to "completed")))
                runCurrent()
                assertEquals(nativeTurn, repo.generationSnapshot.value.generationId)
                assertEquals(GenerationState.COMPLETED, repo.generationSnapshot.value.state)

                val messages = repo.fetchReconciliationSnapshot(local).messages.associateBy { it.id }
                val answer = messages.getValue("current-answer")
                assertEquals("CONFIRMED", answer.state)
                assertEquals(nativeTurn, answer.generationId)
                assertEquals(GenerationState.COMPLETED, repo.generationSnapshot.value.state)
                assertEquals(NativeExecutionStatus.UNKNOWN, messages.getValue("history-tool:current-call").executionSteps.single().status)
                for (historical in firstPage.messages) {
                    assertEquals("首屏行 ${historical.id} 应与实时终答共用原生轮次", answer.generationId, historical.generationId)
                    val replayed = messages.getValue(historical.id)
                    assertEquals(answer.generationId, replayed.generationId)
                    assertEquals(historical.orderSequence, replayed.orderSequence)
                }
            } finally {
                repo.close()
            }
        }
    }

    @Test fun `冷开先收 Codex 终答再补首屏时本地序号不能与宿主序号混排`() {
        val projection = RemoteTimelineProjection(local, backend = "codex")
        val turn = "turn_native"
        projection.accept(codex("item/agentMessage/delta", "turnId" to turn, "itemId" to "answer", "delta" to "done"))
        projection.accept(codex("turn/completed", "turn" to obj("id" to turn, "status" to "completed")))
        projection.accept(durable(4, "turn/start", obj("turn" to 2)), history = true)
        for ((seq, role, id) in listOf(Triple(5, "user", "prompt"), Triple(6, "assistant", "progress"))) {
            val source = obj("kind" to if (role == "user") "user" else "model")
            val block = obj("type" to "text", "source" to source, "text" to id)
            val message = obj("id" to id, "content" to listOf(block))
            projection.accept(durable(seq, "$role/message", obj("turn" to 2, "message" to message)), history = true)
        }
        projection.accept(durable(7, "tool/call", obj("turn" to 2, "callId" to "call", "name" to "commandExecution")), history = true)
        projection.finishHistoricalReplay(activeGenerationId = turn, inferTrailingActiveTurnAlias = false, latestTurnNumber = 2L)
        val ordered = projection.rows.values.toList().inTimelineOrder()
        assertEquals(setOf(turn), ordered.map { it.generationId }.toSet())
        assertEquals(listOf("prompt", "progress", "history-tool:call", "answer"), ordered.map { it.id })
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test
    fun `Codex实时终态先于冷打开首屏时按已验证轮次结束答复`() {
        val projection = RemoteTimelineProjection(local)
        val nativeTurn = "turn_native_current"
        projection.accept(codex("item/agentMessage/delta", "turnId" to nativeTurn, "itemId" to "answer", "delta" to "检查完成"))
        projection.accept(codex("turn/completed", "turn" to obj("id" to nativeTurn, "status" to "completed")))
        projection.accept(durable(4, "turn/start", obj("turn" to 2)), history = true)
        projection.accept(durable(5, "tool/call", obj("turn" to 2, "callId" to "tool", "name" to "commandExecution")), history = true)

        projection.finishHistoricalReplay(
            activeGenerationId = nativeTurn,
            inferTrailingActiveTurnAlias = false,
            latestTurnNumber = 2L,
        )

        assertEquals(nativeTurn, projection.generationId)
        assertEquals(GenerationState.COMPLETED, projection.generationState)
        assertEquals("CONFIRMED", projection.rows.getValue("answer").state)
        assertEquals(NativeExecutionStatus.UNKNOWN, projection.rows.getValue("history-tool:tool").executionSteps.single().status)
    }

    @Test
    fun `Codex刷新用已对齐轮次的结束记录补回漏收的终态`() {
        val projection = RemoteTimelineProjection(local)
        val nativeTurn = "turn_native_current"
        projection.accept(durable(4, "turn/start", obj("turn" to 2)), history = true)
        projection.accept(durable(5, "tool/call", obj("turn" to 2, "callId" to "tool", "name" to "commandExecution")), history = true)
        projection.finishHistoricalReplay(
            activeGenerationId = nativeTurn,
            inferTrailingActiveTurnAlias = false,
            latestTurnNumber = 2L,
        )
        assertEquals(GenerationState.RUNNING, projection.generationState)
        projection.accept(codex("item/agentMessage/delta", "turnId" to nativeTurn, "itemId" to "answer", "delta" to "检查完成"))

        val ended = durable(6, "turn/end", obj("turn" to 2, "reason" to obj("kind" to "completed")))
        projection.accept(ended, history = true)
        projection.finishHistoricalReplay(inferTrailingActiveTurnAlias = false)
        assertEquals(GenerationState.RUNNING, projection.generationState)

        projection.accept(ended, history = true)
        projection.finishHistoricalReplay(inferTrailingActiveTurnAlias = false, latestTurnNumber = 2L)
        assertEquals(nativeTurn, projection.generationId)
        assertEquals(GenerationState.COMPLETED, projection.generationState)
        assertEquals("CONFIRMED", projection.rows.getValue("answer").state)
    }

    @Test
    fun `Codex内部条目在实时与历史入口使用统一过滤判定且codex_compaction不产生工具卡`() = runTest {
        val projection = RemoteTimelineProjection(local)
        projection.accept(codex("turn/started", "turn" to obj("id" to "T-filter")))
        assertTrue(projection.accept(codex("item/started", "item" to obj("id" to "c-live", "type" to "contextCompaction"))).isEmpty())
        assertTrue(projection.accept(codex("item/completed", "item" to obj("id" to "c-live", "type" to "contextCompaction"))).isEmpty())
        assertTrue(projection.accept(codex("item/completed", "item" to obj("id" to "h-live", "type" to "hookPrompt"))).isEmpty())
        assertTrue(projection.rows.isEmpty())

        val historyRecords = listOf(
            durable(1, "turn/start", obj("turn" to 1), time = 1_000L),
            durable(2, "tool/call", obj("turn" to 1, "callId" to "cmp-1", "name" to "codex.compaction"), time = 1_010L),
            durable(
                3,
                "tool/result",
                obj(
                    "turn" to 1,
                    "message" to obj(
                        "role" to "tool",
                        "content" to listOf(
                            obj("type" to "tool-result", "toolCallId" to "cmp-1", "output" to "Context compacted"),
                        ),
                    ),
                ),
                time = 1_020L,
            ),
            durable(4, "tool/call", obj("turn" to 1, "callId" to "hk-1", "name" to "hookPrompt"), time = 1_025L),
            durable(5, "tool/call", obj("turn" to 1, "callId" to "real-cmd-1", "name" to "commandExecution", "command" to "echo ok"), time = 1_030L),
            durable(6, "tool/result", obj("turn" to 1, "callId" to "real-cmd-1", "output" to "ok"), time = 1_040L),
            durable(7, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed")), time = 1_050L),
        )
        val repo = historyRepository("codex", historyRecords, activityKnown = true)
        try {
            val page = repo.timeline(local, PageRequest())
            assertEquals("codex.compaction 与 hookPrompt 历史条目不得新增工具卡", listOf("history-tool:real-cmd-1"), page.messages.map { it.id })
            assertEquals(1, page.messages.sumOf { it.executionSteps.size })
            assertEquals("ok", page.messages.single().executionSteps.single().output)
        } finally {
            repo.close()
        }
    }

    @Test
    fun `缺少配对ID的裸tool_result即使携带真实工具名在实时与历史链路均绝不创建新卡片`() {
        // 1. 实时链路
        val liveProjection = RemoteTimelineProjection(local)
        liveProjection.accept(durable(1, "turn/start", obj("turn" to 1)))
        val liveCallEvents = liveProjection.accept(
            durable(2, "tool/call", obj("callId" to "call-01", "name" to "read_file", "arguments" to """{"path":"a.kt"}""")),
        )
        assertEquals(1, liveCallEvents.filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().size)
        val liveUnpairedResult = liveProjection.accept(
            durable(3, "tool/result", obj("name" to "read_file", "output" to "orphan output")),
        )
        assertTrue("缺少配对 ID 的裸 tool/result 即使带真实 name 也绝不能产生 event:3 新卡", liveUnpairedResult.isEmpty())
        assertTrue(liveProjection.rows.isEmpty())

        // 2. 历史链路：仅保留 history-tool:call-01（绝不出现 history-tool:event:3），回合结束后自然标注 UNKNOWN
        val historyProjection = RemoteTimelineProjection(local)
        historyProjection.accept(durable(1, "turn/start", obj("turn" to 1)), history = true)
        historyProjection.accept(
            durable(2, "tool/call", obj("turn" to 1, "callId" to "call-01", "name" to "read_file", "arguments" to """{"path":"a.kt"}""")),
            history = true,
        )
        val histUnpairedResult = historyProjection.accept(
            durable(3, "tool/result", obj("turn" to 1, "name" to "read_file", "output" to "orphan output")),
            history = true,
        )
        assertTrue("历史链路缺少配对 ID 的裸 tool/result 不得新增卡片", histUnpairedResult.isEmpty())
        historyProjection.accept(durable(4, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed"))), history = true)

        assertEquals(listOf("history-tool:call-01"), historyProjection.rows.keys.toList())
        val step = historyProjection.rows.getValue("history-tool:call-01").executionSteps.single()
        assertEquals("call-01", step.stepId)
        assertEquals("无匹配结果的原调用在回合结束后应标注 UNKNOWN", NativeExecutionStatus.UNKNOWN, step.status)
    }

    @Test
    fun `Codex先收outputDelta后收带完整aggregatedOutput的item_completed优先保留终态完整输出`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(codex("turn/started", "turn" to obj("id" to "T-delta-priority")))

        // 1. 缓冲路径：先收到 outputDelta（尚未 item/started），再收到携带两行 aggregatedOutput 的 item/completed
        val bufferedDeltaEvents = projection.accept(
            codex("item/commandExecution/outputDelta", "turnId" to "T-delta-priority", "itemId" to "cmd-buf-1", "delta" to "第一行"),
        )
        assertTrue(bufferedDeltaEvents.isEmpty())
        val completedStep = projection.accept(
            codex(
                "item/completed",
                "turnId" to "T-delta-priority",
                "item" to obj(
                    "id" to "cmd-buf-1",
                    "type" to "commandExecution",
                    "command" to "printf '第一行\\n第二行'",
                    "aggregatedOutput" to "第一行\n第二行",
                    "status" to "completed",
                ),
            ),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals(NativeExecutionStatus.COMPLETED, completedStep.status)
        assertEquals("终态完整输出必须优先保留，不得被先前缓冲的增量覆盖", "第一行\n第二行", completedStep.output)

        // 2. 缓冲回填路径：若终态 item/completed 未携带输出，则回填先前累计的增量输出
        projection.accept(
            codex("item/commandExecution/outputDelta", "turnId" to "T-delta-priority", "itemId" to "cmd-buf-2", "delta" to "第一行"),
        )
        val backfilledStep = projection.accept(
            codex(
                "item/completed",
                "turnId" to "T-delta-priority",
                "item" to obj(
                    "id" to "cmd-buf-2",
                    "type" to "commandExecution",
                    "command" to "echo 第一行",
                    "status" to "completed",
                ),
            ),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals(NativeExecutionStatus.COMPLETED, backfilledStep.status)
        assertEquals("终态未带输出时应回填先前累计的增量输出", "第一行", backfilledStep.output)

        verifyRegisteredOutputDelta(projection)
    }

    private fun verifyRegisteredOutputDelta(projection: RemoteTimelineProjection) {
        // 3. 已登记路径：item/started -> outputDelta("第一行") -> item/completed(aggregatedOutput="第一行\n第二行")
        projection.accept(
            codex("item/started", "turnId" to "T-delta-priority", "item" to obj("id" to "cmd-reg-3", "type" to "commandExecution", "command" to "cmd")),
        )
        projection.accept(
            codex("item/commandExecution/outputDelta", "turnId" to "T-delta-priority", "itemId" to "cmd-reg-3", "delta" to "第一行"),
        )
        val regCompleted = projection.accept(
            codex(
                "item/completed",
                "turnId" to "T-delta-priority",
                "item" to obj("id" to "cmd-reg-3", "type" to "commandExecution", "aggregatedOutput" to "第一行\n第二行", "status" to "completed"),
            ),
        ).filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
        assertEquals(NativeExecutionStatus.COMPLETED, regCompleted.status)
        assertEquals("第一行\n第二行", regCompleted.output)
    }

    @Test
    fun `分页返回历史隐藏事实但不将其当成删除或正文`() = runTest {
        val visible = durable(1, "assistant/message", obj("id" to "reply", "text" to "暂存回答"))
        val hidden = durable(2, "assistant/message", obj("id" to "reply", "isMeta" to true, "text" to "宿主内部正文"))
        val repo = historyRepository("harness", listOf(visible, hidden))
        try {
            val page = repo.timeline(local, PageRequest())
            assertEquals(setOf("reply"), page.projectionRetractions.keys)
            assertTrue(page.messages.isEmpty())
            assertTrue(page.deletedMessageIds.isEmpty())
        } finally {
            repo.close()
        }
    }

    @Test
    fun `同页图片不能重新显示已撤下的助手正文`() = runTest {
        val hidden = durable(1, "assistant/message", obj("id" to "reply", "isMeta" to true, "text" to "宿主内部正文"))
        val incomplete = durable(2, "assistant/message", obj("id" to "reply", "content" to listOf(
            obj("type" to "text", "text" to "无来源正文"), obj("type" to "image", "id" to "image-1"),
        )))
        val repo = historyRepository("codex", listOf(hidden, incomplete))
        try {
            val page = repo.timeline(local, PageRequest())
            assertEquals(setOf("reply"), page.projectionRetractions.keys)
            assertTrue(page.messages.isEmpty())
            assertTrue(page.deletedMessageIds.isEmpty())
        } finally {
            repo.close()
        }
    }
}
