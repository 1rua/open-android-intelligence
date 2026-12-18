package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.ScreenControlLeaseManager
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class PhoneControlBusTest : PhoneControlBusFixture() {
    @Test fun 插件或窗口异常只结束当前请求并保留其他请求与连接() = runTest {
        val ledger = Ledger()
        val owner = access()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                if (context.scope.requestId == "bad-before-dispatch") throw AssertionError("私有窗口参数")
                if (context.scope.requestId == "bad-after-dispatch-1") {
                    context.beforeDispatch()
                    throw LinkageError("私有插件路径")
                }
                return super.execute(context, operation)
            }
        }
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(owner)
        val second = bus.create(owner)
        bus.submit(owner, task, request("bad-before-dispatch"))
        bus.submit(owner, task, request("bad-after-dispatch-1"))
        bus.submit(owner, task, request("healthy-after-errors"))
        bus.submit(owner, second, request("healthy-other-session"))
        runCurrent()
        val receipts = ledger.rows.values.associateBy { it.requestId }
        assertEquals(ControlExecutionStatus.NOT_STARTED, receipts.getValue("bad-before-dispatch").execution)
        assertEquals("CONTROL_EXECUTION_FAILED", receipts.getValue("bad-before-dispatch").errorCode)
        assertEquals(ControlRequestState.OUTCOME_UNKNOWN, receipts.getValue("bad-after-dispatch-1").state)
        assertEquals(ControlRequestState.COMPLETED, receipts.getValue("healthy-after-errors").state)
        assertEquals(ControlRequestState.COMPLETED, receipts.getValue("healthy-other-session").state)
        assertFalse(Json.canonical(bus.history(owner, task)).contains("私有"))
    }

    @Test fun 首次结算存储异常后仍保留本机拒绝与决定事件() = runTest {
        val rows = Ledger()
        val ledger = object : ControlMetadataLedger {
            private var fail = true
            override fun <T> transaction(change: (MutableMap<String, ControlRequestMetadata>) -> T): T = rows.transaction { next ->
                change(next).also {
                    if (fail && next.values.any { it.errorCode == "LOCAL_USER_REJECTED" }) {
                        fail = false
                        error("模拟结算写入失败")
                    }
                }
            }
        }
        val owner = access()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.awaitingConfirmation(true)
                throw ControlRequestException("LOCAL_USER_REJECTED")
            }
        }
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(owner)
        val req = request("local-decline-retry-01")
        bus.submit(owner, task, req)
        runCurrent()
        assertEquals("LOCAL_USER_REJECTED", rows.rows.values.single { it.requestId == req.requestId }.errorCode)
        assertEquals(1, records(bus.history(owner, task)).count { eventType(it) == "approval/decided" })
    }

    @Test fun 大账本目录仅访问已发布快照且可复用无变化投影() = runTest {
        val owner = access()
        val ledger = object : ControlMetadataLedger {
            var snapshots = 0
            var writes = 0
            private var rows = (1..800).associate { index ->
                val row = ControlRequestMetadata(owner.principal.storageKey, "archived-$index", "old-task", "plugin.invoke",
                    "摘要", ControlRequestState.COMPLETED, ControlExecutionStatus.SUCCEEDED)
                row.key to row
            }
            override fun <T> read(query: (Map<String, ControlRequestMetadata>) -> T): T {
                snapshots++
                return query(rows)
            }
            override fun <T> transaction(change: (MutableMap<String, ControlRequestMetadata>) -> T): T {
                writes++
                val next = rows.toMutableMap()
                return change(next).also { rows = next.toMap() }
            }
        }
        val bus = PhoneControlBus(this, ledger, Executor(), phoneFacadeTestStrings)
        repeat(24) { bus.create(owner, "task-$it") }
        val firstDirectory = bus.sessions(owner)
        val firstProjection = bus.controlProjections(owner)
        val reads = ledger.snapshots
        val writes = ledger.writes
        assertEquals(25, firstDirectory.size)
        repeat(4) {
            assertSame(firstDirectory, bus.sessions(owner))
            assertSame(firstProjection, bus.controlProjections(owner))
        }
        assertEquals(writes, ledger.writes)
        assertEquals(8, ledger.snapshots - reads)
        bus.submit(owner, "task-0", request("fresh-visible-row-01"))
        runCurrent()
        assertNotSame(firstProjection, bus.controlProjections(owner))
    }

    @Test fun 本机拒绝会结束审批观察且从未进入执行栅栏() = runTest {
        val decision = CompletableDeferred<Unit>()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.awaitingConfirmation(true)
                decision.await()
                throw ControlRequestException("LOCAL_USER_REJECTED")
            }
        }
        val ledger = Ledger()
        val owner = access()
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(owner)
        val pending = request("local-rejected-001")
        bus.submit(owner, task, pending)
        runCurrent()
        assertEquals(ControlRequestState.AWAITING_CONFIRMATION, ledger.rows.values.last().state)

        decision.complete(Unit)
        runCurrent()
        val related = records(bus.history(owner, task)).filter { eventRequestId(it) == pending.requestId }
        assertEquals(listOf("turn/start", "approval/asked", "approval/decided", "assistant/message", "turn/end"), related.map(::eventType))
        assertEquals(JsonFields.string(eventData(related[1]), "id"), JsonFields.string(eventData(related[2]), "id"))
        assertEquals(true, JsonFields.bool(eventData(related[2]), "localOnly"))
        val row = ledger.rows.values.last()
        assertEquals(ControlRequestState.DENIED, row.state)
        assertEquals(ControlExecutionStatus.NOT_STARTED, row.execution)
        assertEquals("LOCAL_USER_REJECTED", row.errorCode)
        assertFalse(row.executionFence)
    }

    @Test fun connectionClosedBeforeTurnPublishesMinimalClosedHistoryForSuccessorAccess() = runTest {
        val ledger = Ledger(); val executor = Executor(); val original = access()
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings); val task = bus.create(original)
        val secret = "不应进入连接关闭历史正文"
        val closed = request("connection-closed-0001", secret)
        bus.submit(original, task, closed)
        // 保持 job 尚未调度，复现 accepted 后短连接先断开、历史里还没有 turn/start 的真实窗口。
        assertEquals(ControlRequestState.ACCEPTED, ledger.rows.values.single { it.requestId == closed.requestId }.state)
        bus.connectionClosed(original); runCurrent()

        val row = ledger.rows.values.single { it.requestId == closed.requestId }
        assertEquals(ControlRequestState.CANCELLED, row.state)
        assertEquals(ControlExecutionStatus.NOT_STARTED, row.execution)
        assertEquals("REMOTE_CONNECTION_CLOSED", row.errorCode)

        // 重连沿用同一主体与授权代次，只更换临时连接标识；官方历史仍应可读。
        val successor = original.copy(connectionId = "successor-connection", connectionGeneration = 2)
        val page = bus.history(successor, task)
        val messageId = assertClosedHistory(page, closed.requestId, secret)
        val listed = bus.sessions(successor).map { it as JsonValue.JObject }.single { JsonFields.string(it, "sessionId") == task }
        assertEquals(false, JsonFields.bool(listed, "running"))

        bus.connectionClosed(original); runCurrent()
        val afterRepeat = records(bus.history(successor, task)).filter { eventRequestId(it) == closed.requestId }
        assertEquals(1, afterRepeat.count { eventType(it) == "turn/start" })
        assertEquals(1, afterRepeat.count { eventType(it) == "assistant/message" })
        assertEquals(1, afterRepeat.count { eventType(it) == "turn/end" })
        val repeatedMessage = JsonFields.obj(JsonFields.field(eventData(afterRepeat.single { eventType(it) == "assistant/message" }), "message"))!!
        assertEquals(messageId, JsonFields.string(repeatedMessage, "id"))
        assertEquals(listOf("block-start", "text-delta", "block-end", "finish"), streamTypes(afterRepeat.single { eventType(it) == "assistant/message" }))

        bus.submit(successor, task, closed); runCurrent()
        assertTrue(executor.calls.isEmpty())
        assertThrows(ControlRequestException::class.java) {
            bus.history(successor.copy(authorizationEpoch = successor.authorizationEpoch + 1), task)
        }
    }

    @Test fun connectionClosedAfterExecutionFenceClosesExistingTurnAsUnknownWithoutDuplicatingIt() = runTest {
        val entered = CompletableDeferred<Unit>(); val never = CompletableDeferred<Unit>()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.beforeDispatch(); calls += context.scope.requestId; entered.complete(Unit); never.await()
                return PhoneControlResult(ControlValue.Object(emptyMap()))
            }
        }
        val ledger = Ledger(); val original = access()
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings); val task = bus.create(original)
        val secret = "已进入执行端口但不进入历史"
        val request = request("connection-fenced-0001", secret)
        bus.submit(original, task, request); runCurrent(); assertTrue(entered.isCompleted)
        assertEquals(ControlRequestState.RUNNING, ledger.rows.values.single { it.requestId == request.requestId }.state)

        bus.connectionClosed(original); runCurrent()
        val successor = original.copy(connectionId = "successor-connection", connectionGeneration = 2)
        val page = bus.history(successor, task)
        val related = records(page).filter { eventRequestId(it) == request.requestId }
        assertEquals(1, related.count { eventType(it) == "turn/start" })
        assertEquals(1, related.count { eventType(it) == "assistant/message" })
        assertEquals(1, related.count { eventType(it) == "turn/end" })
        val message = JsonFields.obj(JsonFields.field(eventData(related.single { eventType(it) == "assistant/message" }), "message"))!!
        val text = JsonFields.string(JsonFields.objects(message, "content").single(), "text")!!
        assertTrue(text.contains("\"state\":\"outcome_unknown\""))
        assertTrue(text.contains("\"status\":\"unknown\""))
        assertTrue(text.contains("\"resultAvailable\":false"))
        assertTrue(text.contains("REMOTE_CONNECTION_CLOSED"))
        assertFalse(Json.canonical(page).contains(secret))
        assertEquals(ControlRequestState.OUTCOME_UNKNOWN, ledger.rows.values.single { it.requestId == request.requestId }.state)
    }

    @Test fun 动作已确认但观察等待时断线会结束观察且重连只读到成功事实() = runTest {
        val original = access()
        val successor = original.copy(connectionId = "screen-successor", connectionGeneration = 2)
        var originalCurrent = true
        val observation = CompletableDeferred<PhoneControlResult>()
        var observationStopped = false
        val cancelled = mutableListOf<ControlRequestScope>()
        val executor = object : Executor() {
            override fun requireCurrentAccess(access: ControlAccessBinding) {
                if (access == original && !originalCurrent) throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
            }
            override fun cancel(scope: ControlRequestScope) { cancelled += scope }
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.beforeDispatch()
                calls += context.scope.requestId
                context.confirmScreenEffect()
                return try { observation.await() } finally { observationStopped = true }
            }
        }
        val ledger = Ledger()
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(original)
        val request = screen("screen-confirmed-close-01")
        bus.submit(original, task, request)
        runCurrent()
        assertEquals(ControlRequestState.RUNNING, ledger.rows.values.last().state)

        originalCurrent = false
        bus.connectionClosed(original)
        runCurrent()
        val receipt = JsonFields.obj(bus.receipt(successor, task, request.requestId))
        assertCompletedWithoutObservation(receipt)
        assertTrue(observationStopped)
        assertEquals(listOf(request.requestId), cancelled.map { it.requestId })
        assertTrue(ledger.rows.values.last().screenEffectConfirmed)

        bus.connectionClosed(original)
        assertEquals(receipt, bus.submit(successor, task, request))
        runCurrent()
        val events = records(bus.history(successor, task)).filter { eventRequestId(it) == request.requestId }
        assertEquals(listOf("turn/start", "assistant/message", "turn/end"), events.map(::eventType))
        val message = JsonFields.obj(JsonFields.field(eventData(events[1]), "message"))
        assertEquals(Json.canonical(requireNotNull(receipt)), JsonFields.string(JsonFields.objects(message, "content").single(), "text"))
        assertEquals(listOf(request.requestId), executor.calls)
    }

    @Test fun 断线先于确认落账时使用租约已记录的成功事实() = runTest {
        val original = access()
        val successor = original.copy(connectionId = "screen-successor", connectionGeneration = 2)
        val request = screen("screen-confirmed-before-ledger")
        val leases = ScreenControlLeaseManager({ 1_000_000L }, testScheduler.timeSource)
        val ready = CompletableDeferred<Unit>()
        var originalCurrent = true
        val executor = object : Executor() {
            override fun requireCurrentAccess(access: ControlAccessBinding) {
                if (access == original && !originalCurrent) throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
            }
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult =
                leases.withLease(context.scope.requestId, 1_060_000L, {}, recordDispatch = context.beforeDispatch,
                    effectConfirmation = context.screenEffectConfirmation) { lease ->
                    lease.dispatchSystemEffect { calls += context.scope.requestId; true }
                    lease.confirmSystemEffect()
                    ready.complete(Unit)
                    awaitCancellation()
                }
        }
        val ledger = Ledger()
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(original)
        bus.submit(original, task, request)
        runCurrent()
        assertTrue(ready.isCompleted)
        assertFalse(ledger.rows.values.last().screenEffectConfirmed)

        originalCurrent = false
        bus.connectionClosed(original)
        runCurrent()
        val receipt = JsonFields.obj(bus.receipt(successor, task, request.requestId))
        assertCompletedWithoutObservation(receipt)
        assertTrue(ledger.rows.values.last().screenEffectConfirmed)
        assertEquals(receipt, bus.submit(successor, task, request))
        assertEquals(listOf(request.requestId), executor.calls)
    }

    @Test fun 动作确认后取消和急停保留成功且忽略迟到的观察结果() = runTest {
        val owner = access()
        for (interrupt in listOf("request.cancel", "session/cancel", "emergencyStop")) {
            val request = screen("screen-confirmed-interrupt-01")
            val pending = CompletableDeferred<Continuation<PhoneControlResult>>()
            val bytes = "仅用于检验迟到观察".encodeToByteArray()
            val late = PhoneControlResult(ControlValue.Object(mapOf("performed" to ControlValue.Boolean(true))),
                artifacts = listOf(ControlArtifact("late-observation", "text/plain", "v1", bytes)),
                ui = ControlValue.Object(mapOf("snapshotId" to ControlValue.Text("late-snapshot"))))
            var cancelled = 0
            val executor = object : Executor() {
                override fun cancel(scope: ControlRequestScope) { cancelled++ }
                override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                    context.beforeDispatch()
                    context.confirmScreenEffect()
                    return suspendCoroutine { pending.complete(it) }
                }
            }
            val bus = PhoneControlBus(this, Ledger(), executor, phoneFacadeTestStrings)
            val task = bus.create(owner)
            bus.submit(owner, task, request)
            runCurrent()
            assertTrue(pending.isCompleted)
            try {
                when (interrupt) {
                    "request.cancel" -> bus.submit(owner, task, cancel("cancel-confirmed-001", request.requestId))
                    "session/cancel" -> bus.cancelTask(owner, task)
                    else -> bus.emergencyStop()
                }
                assertCompletedWithoutObservation(JsonFields.obj(bus.receipt(owner, task, request.requestId)))
            } finally {
                pending.await().resume(late)
            }
            runCurrent()
            assertCompletedWithoutObservation(JsonFields.obj(bus.receipt(owner, task, request.requestId)))
            assertEquals(1, cancelled)
            assertTrue(bytes.all { it == 0.toByte() })
            assertThrows(ControlRequestException::class.java) { bus.artifact(owner, task, "late-observation") }
        }
    }

    private fun assertClosedHistory(page: JsonValue, requestId: String, secret: String): String? {
        val related = records(page).filter { eventRequestId(it) == requestId }
        val starts = related.filter { eventType(it) == "turn/start" }
        val messages = related.filter { eventType(it) == "assistant/message" }
        val ends = related.filter { eventType(it) == "turn/end" }
        assertEquals(1, starts.size)
        assertEquals(1, messages.size)
        assertEquals(1, ends.size)
        val turn = JsonFields.long(eventData(starts.single()), "turn")
        assertEquals(turn, JsonFields.long(eventData(ends.single()), "turn"))
        assertEquals(turn?.plus(1), JsonFields.long(page as JsonValue.JObject, "nextTurn"))

        val assistantRecord = messages.single()
        assertEquals(listOf("block-start", "text-delta", "block-end", "finish"), streamTypes(assistantRecord))
        val message = JsonFields.obj(JsonFields.field(eventData(assistantRecord), "message"))!!
        val messageId = JsonFields.string(message, "id")
        assertEquals(requestId, messageId)
        val text = JsonFields.string(JsonFields.objects(message, "content").single(), "text")!!
        assertTrue(text.contains("\"state\":\"cancelled\""))
        assertTrue(text.contains("\"error\":{\"code\":\"REMOTE_CONNECTION_CLOSED\""))
        assertFalse(Json.canonical(page).contains(secret))
        val projections = JsonFields.obj(JsonFields.field(page, "projections"))!!
        val values = JsonFields.obj(JsonFields.field(projections, "values"))!!
        val execution = JsonFields.obj(JsonFields.field(values, "execution"))!!
        assertEquals("idle", JsonFields.string(execution, "status"))
        return messageId
    }
}
