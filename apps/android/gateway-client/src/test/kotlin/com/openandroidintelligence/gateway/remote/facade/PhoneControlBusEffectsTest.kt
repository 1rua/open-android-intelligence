package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.ScreenEffectNotStartedException
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PhoneControlBusEffectsTest : PhoneControlBusFixture() {
    @Test fun 动作确认回调要求屏幕派发标记且先落账的取消终态保持有效() = runTest {
        val owner = access()
        val missingFence = screen("confirm-no-fence-001")
        val plugin = request("confirm-via-plugin-01")
        val terminal = screen("confirm-after-cancel-01")
        val captured = CompletableDeferred<() -> Unit>()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                if (context.scope.requestId != missingFence.requestId) context.beforeDispatch()
                if (context.scope.requestId == terminal.requestId) {
                    captured.complete(context.confirmScreenEffect)
                    CompletableDeferred<Unit>().await()
                }
                context.confirmScreenEffect()
                error("无派发标记或非屏幕操作不能确认")
            }
        }
        val ledger = Ledger()
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(owner)
        for (request in listOf(missingFence, plugin, terminal)) {
            bus.submit(owner, task, request)
            runCurrent()
        }
        bus.submit(owner, task, cancel("cancel-before-confirm-01", terminal.requestId))
        runCurrent()
        val late = captured.await()
        assertEquals("CONTROL_REQUEST_CANCELLED", assertThrows(ControlRequestException::class.java) { late() }.code)
        val rows = ledger.rows.values.associateBy { it.requestId }
        assertEquals("CONTROL_EXECUTION_FENCE_REQUIRED", rows.getValue(missingFence.requestId).errorCode)
        assertEquals("SCREEN_EXECUTION_SCOPE_REQUIRED", rows.getValue(plugin.requestId).errorCode)
        assertEquals("CONTROL_REQUEST_CANCELLED", rows.getValue(terminal.requestId).errorCode)
        assertEquals(ControlRequestState.OUTCOME_UNKNOWN, rows.getValue(terminal.requestId).state)
        assertFalse(rows.values.any { it.screenEffectConfirmed })
    }

    @Test fun 动作确认后观察顺利完成仍交付完整结果() = runTest {
        val owner = access()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.beforeDispatch()
                context.confirmScreenEffect()
                return PhoneControlResult(ControlValue.Object(mapOf("performed" to ControlValue.Boolean(true))),
                    ui = ControlValue.Object(mapOf("snapshotId" to ControlValue.Text("snapshot-after-action"))))
            }
        }
        val bus = PhoneControlBus(this, Ledger(), executor, phoneFacadeTestStrings)
        val task = bus.create(owner)
        val request = screen("screen-confirmed-observed-01")
        bus.submit(owner, task, request)
        runCurrent()
        val receipt = JsonFields.obj(bus.receipt(owner, task, request.requestId))
        assertEquals("completed", JsonFields.string(receipt, "state"))
        assertEquals(true, JsonFields.bool(receipt, "resultAvailable"))
        assertEquals("snapshot-after-action", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "ui")), "snapshotId"))
    }

    @Test fun 成功已提交但发布时连接失权仍能在重连后读到终态() = runTest {
        val ledger = Ledger()
        val original = access()
        val request = request("success-before-disconnect")
        val executor = object : Executor() {
            override fun requireCurrentAccess(access: ControlAccessBinding) {
                if (access == original && ledger.rows.values.any {
                    it.requestId == request.requestId && it.state == ControlRequestState.COMPLETED
                }) throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
            }
        }
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(original)
        bus.submit(original, task, request)
        runCurrent()
        bus.connectionClosed(original)
        val successor = original.copy(connectionId = "successor", connectionGeneration = 2)
        val events = records(bus.history(successor, task)).filter { eventRequestId(it) == request.requestId }
        assertEquals(listOf("turn/start", "assistant/message", "turn/end"), events.map(::eventType))
        val result = Json.canonical(bus.receipt(successor, task, request.requestId))
        assertTrue(result.contains("\"status\":\"succeeded\""))
        assertFalse(result.contains("结果正文"))
        assertEquals(1, executor.calls.size)
    }

    @Test fun connectionClosedKeepsSuccessfulResultAndItsSingleTerminalTurn() = runTest {
        val executor = Executor(); val original = access()
        val bus = PhoneControlBus(this, Ledger(), executor, phoneFacadeTestStrings); val task = bus.create(original)
        val request = request("successful-request-001")
        bus.submit(original, task, request); runCurrent()
        val successor = original.copy(connectionId = "successor-connection", connectionGeneration = 2)
        val before = bus.history(successor, task) as JsonValue.JObject
        val beforeRelated = records(before).filter { eventRequestId(it) == request.requestId }
        assertEquals(1, beforeRelated.count { eventType(it) == "turn/start" })
        assertEquals(1, beforeRelated.count { eventType(it) == "assistant/message" })
        assertEquals(1, beforeRelated.count { eventType(it) == "turn/end" })
        val beforeNextTurn = JsonFields.long(before, "nextTurn")

        bus.connectionClosed(original); runCurrent()
        val receipt = bus.receipt(successor, task, request.requestId)
        val receiptText = Json.canonical(receipt)
        assertTrue(receiptText.contains("\"state\":\"completed\""))
        assertTrue(receiptText.contains("\"status\":\"succeeded\""))
        assertTrue(receiptText.contains("\"resultAvailable\":true"))
        assertTrue(receiptText.contains("结果正文"))
        val after = bus.history(successor, task) as JsonValue.JObject
        val afterRelated = records(after).filter { eventRequestId(it) == request.requestId }
        assertEquals(1, afterRelated.count { eventType(it) == "assistant/message" })
        assertEquals(1, afterRelated.count { eventType(it) == "turn/end" })
        assertEquals(beforeNextTurn, JsonFields.long(after, "nextTurn"))
        assertEquals(1, executor.calls.size)
    }

    @Test fun repeatAndTaskConflictNeverRepeatProvider() = runTest {
        val ledger = Ledger(); val executor = Executor(); val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(access()); val original = request("original-request-0001")
        bus.submit(access(), task, original); runCurrent()
        bus.submit(access(), task, original); runCurrent()
        assertEquals(1, executor.calls.size)
        val otherTask = bus.create(access())
        assertThrows(ControlRequestException::class.java) { bus.submit(access(), otherTask, original) }
        assertThrows(ControlRequestException::class.java) { bus.submit(access(), task, request(original.requestId, "不同正文")) }
        assertFalse(ledger.rows.values.any { it.toString().contains("结果正文") || it.toString().contains("不同正文") })
    }

    @Test fun cancellationBypassesPendingApprovalAndLateCancelDoesNotStopNextRequest() = runTest {
        val entered = CompletableDeferred<Unit>(); val never = CompletableDeferred<Unit>()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                if (context.scope.requestId == "awaiting-request-0001") {
                    context.awaitingConfirmation(true); entered.complete(Unit); never.await()
                }
                return super.execute(context, operation)
            }
        }
        val bus = PhoneControlBus(this, Ledger(), executor, phoneFacadeTestStrings); val task = bus.create(access())
        bus.submit(access(), task, request("awaiting-request-0001")); runCurrent(); assertTrue(entered.isCompleted)
        bus.submit(access(), task, cancel("cancel-request-00001", "awaiting-request-0001")); runCurrent()
        assertTrue(Json.canonical(bus.receipt(access(), task, "awaiting-request-0001")).contains("cancelled"))
        bus.submit(access(), task, request("following-request-01")); runCurrent()
        bus.submit(access(), task, cancel("cancel-request-00002", "awaiting-request-0001")); runCurrent()
        assertEquals(listOf("following-request-01"), executor.calls)
        assertTrue(Json.canonical(bus.receipt(access(), task, "following-request-01")).contains("completed"))
    }

    @Test fun sameAccountDifferentDeviceCannotReadTasksOrArtifacts() = runTest {
        val bus = PhoneControlBus(this, Ledger(), Executor(), phoneFacadeTestStrings); val task = bus.create(access())
        bus.submit(access(), task, request("isolated-request-001")); runCurrent()
        assertThrows(ControlRequestException::class.java) { bus.history(access("other-device"), task) }
        assertThrows(ControlRequestException::class.java) { bus.receipt(access("other-device"), task, "isolated-request-001") }
        assertFalse(Json.canonical(Json.of(bus.sessions(access("other-device")))).contains(task))
    }

    @Test fun providerCannotCompleteWithoutPersistedExecutionFence() = runTest {
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation) = PhoneControlResult(ControlValue.Object(emptyMap()))
        }
        val bus = PhoneControlBus(this, Ledger(), executor, phoneFacadeTestStrings); val task = bus.create(access())
        bus.submit(access(), task, request("missing-fence-000001")); runCurrent()
        val result = Json.canonical(bus.receipt(access(), task, "missing-fence-000001"))
        assertTrue(result.contains("CONTROL_EXECUTION_FENCE_REQUIRED")); assertFalse(result.contains("\"state\":\"completed\""))
    }

    @Test fun 只有未结算屏幕动作的未派发证据才能覆盖未知推断() = runTest {
        val owner = access()
        lateinit var bus: PhoneControlBus
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.beforeDispatch()
                when (context.scope.requestId) {
                    "effect-untyped-0001" -> throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
                    "effect-cancellation" -> throw CancellationException()
                    "effect-terminal-0001" -> bus.submit(owner, context.scope.task.taskSessionId,
                        cancel("cancel-effect-terminal", "effect-terminal-0001"))
                }
                throw ScreenEffectNotStartedException("LOCAL_AUTHORIZATION_CHANGED")
            }
        }
        val ledger = Ledger()
        bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings)
        val task = bus.create(owner)
        for (request in listOf(screen("effect-proven-0001"), screen("effect-untyped-0001"), screen("effect-cancellation"),
            screen("effect-terminal-0001"), request("effect-plugin-0001"))) {
            bus.submit(owner, task, request)
            runCurrent()
            val row = ledger.rows.values.single { it.requestId == request.requestId }
            val proven = request.requestId == "effect-proven-0001"
            assertEquals(request.requestId, if (proven) ControlRequestState.DENIED else ControlRequestState.OUTCOME_UNKNOWN, row.state)
            assertEquals(if (proven) ControlExecutionStatus.NOT_STARTED else ControlExecutionStatus.UNKNOWN, row.execution)
            assertTrue(row.executionFence)
            val code = when (request.requestId) {
                "effect-terminal-0001" -> "CONTROL_REQUEST_CANCELLED"
                "effect-plugin-0001", "effect-cancellation" -> "CONTROL_EXECUTION_FAILED"
                else -> "LOCAL_AUTHORIZATION_CHANGED"
            }
            assertEquals(code, row.errorCode)
        }
    }

    @Test fun smsEffectConsumesThePersistedFenceOnceAndKeepsUnknownAfterSecondAttempt() = runTest {
        val ledger = Ledger()
        var effects = 0
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.consumeSmsSendEffect(); effects++
                context.consumeSmsSendEffect(); effects++
                return PhoneControlResult(ControlValue.Object(emptyMap()))
            }
        }
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings); val task = bus.create(access())
        val request = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to "sms-repeated-effect-01",
            "op" to "plugin.invoke", "args" to mapOf("pluginId" to "org.openandroidintelligence.sms",
                "capabilityId" to "org.openandroidintelligence.sms.send@1.0.0", "method" to "send",
                "params" to mapOf("subscriptionId" to 2, "recipient" to "+15550001", "text" to "私密短信"))))))
        bus.submit(access(), task, request); runCurrent()
        assertEquals(1, effects)
        val row = ledger.rows.values.single { it.requestId == request.requestId }
        assertTrue(row.executionFence)
        assertEquals(ControlRequestState.OUTCOME_UNKNOWN, row.state)
        assertEquals(ControlExecutionStatus.UNKNOWN, row.execution)
        assertEquals("SMS_EFFECT_ALREADY_CONSUMED", row.errorCode)
        bus.submit(access(), task, request); runCurrent()
        assertEquals(1, effects)
        assertFalse(ledger.rows.values.any { it.toString().contains("私密短信") })
    }

    @Test fun ordinaryDispatchCheckRemainsRepeatableForExistingReadAndNativeProviders() = runTest {
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.beforeDispatch(); context.beforeDispatch()
                return PhoneControlResult(ControlValue.Object(emptyMap()))
            }
        }
        val bus = PhoneControlBus(this, Ledger(), executor, phoneFacadeTestStrings); val task = bus.create(access())
        bus.submit(access(), task, request("ordinary-repeat-0001")); runCurrent()
        assertTrue(Json.canonical(bus.receipt(access(), task, "ordinary-repeat-0001")).contains("completed"))
    }

    @Test fun typedSmsUnknownRetainsOnlyMetadataAndOrdinaryPluginStatusDoesNotChangeCompletion() = runTest {
        val ledger = Ledger()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                val sms = (operation as ControlOperation.PluginInvoke).pluginId == "org.openandroidintelligence.sms"
                if (sms) context.consumeSmsSendEffect() else context.beforeDispatch()
                calls += context.scope.requestId
                return PhoneControlResult(ControlValue.Object(mapOf("status" to ControlValue.Text("outcome_unknown"))),
                    artifacts = if (sms) listOf(ControlArtifact("unknown-file", "text/plain", "1", "私密产物".encodeToByteArray())) else emptyList(),
                    completion = if (sms) PhoneControlCompletion.SMS_SEND_OUTCOME_UNKNOWN else PhoneControlCompletion.SUCCEEDED)
            }
        }
        val bus = PhoneControlBus(this, ledger, executor, phoneFacadeTestStrings); val task = bus.create(access())
        val sms = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to "sms-unknown-result-01",
            "op" to "plugin.invoke", "args" to mapOf("pluginId" to "org.openandroidintelligence.sms",
                "capabilityId" to "org.openandroidintelligence.sms.send@1.0.0", "method" to "send",
                "params" to mapOf("subscriptionId" to 2, "recipient" to "+15550001", "text" to "私密正文"))))))
        bus.submit(access(), task, sms); runCurrent()
        val row = ledger.rows.values.single { it.requestId == sms.requestId }
        assertTrue(row.executionFence)
        assertEquals(ControlRequestState.OUTCOME_UNKNOWN, row.state)
        assertEquals(ControlExecutionStatus.UNKNOWN, row.execution)
        val receipt = Json.canonical(bus.receipt(access(), task, sms.requestId))
        assertTrue(receipt.contains("\"resultAvailable\":false"))
        assertFalse(receipt.contains("\"result\":"))
        assertThrows(ControlRequestException::class.java) { bus.artifact(access(), task, "unknown-file") }
        bus.submit(access(), task, sms); runCurrent(); assertEquals(1, executor.calls.size)
        val ordinary = request("ordinary-json-status-01")
        bus.submit(access(), task, ordinary); runCurrent()
        assertEquals(ControlRequestState.COMPLETED, ledger.rows.values.single { it.requestId == ordinary.requestId }.state)
    }

    @Test fun restartedBusCannotRecreateOldTaskAndStatusPublishesAssistantRecord() = runTest {
        val ledger = Ledger(); val bus = PhoneControlBus(this, ledger, Executor(), phoneFacadeTestStrings); val task = bus.create(access())
        bus.submit(access(), task, request("persisted-request-001")); runCurrent()
        val restarted = PhoneControlBus(this, ledger, Executor(), phoneFacadeTestStrings)
        assertThrows(ControlRequestException::class.java) { restarted.create(access(), task) }
        val status = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to "status-request-00001", "op" to "request.status",
            "args" to mapOf("targetRequestId" to "persisted-request-001", "targetTaskSessionId" to task)))))
        val receipt = Json.canonical(restarted.submit(access(), "control-bus", status))
        assertTrue(receipt.contains("\"resultAvailable\":false")); assertTrue(receipt.contains("completed"))
        assertTrue(Json.canonical(restarted.history(access(), "control-bus")).contains("status-request-00001"))
    }

    @Test fun v3CursorIsLastInclusiveSequenceAndPageKeepsLastRecord() = runTest {
        val bus = PhoneControlBus(this, Ledger(), Executor(), phoneFacadeTestStrings); val task = bus.create(access())
        val empty = bus.history(access(), task) as com.openandroidintelligence.gateway.schema.JsonValue.JObject
        assertEquals(com.openandroidintelligence.gateway.schema.JsonValue.JNumber("-1"), empty.fields.toMap()["cursor"])
        bus.submit(access(), task, request("cursor-request-00001")); runCurrent()
        val page = bus.history(access(), task) as com.openandroidintelligence.gateway.schema.JsonValue.JObject
        val records = (page.fields.toMap().getValue("records") as com.openandroidintelligence.gateway.schema.JsonValue.JArray).items
        val last = ((records.last() as com.openandroidintelligence.gateway.schema.JsonValue.JObject).fields.toMap().getValue("event") as com.openandroidintelligence.gateway.schema.JsonValue.JObject).fields.toMap().getValue("seq")
        assertEquals(last, page.fields.toMap()["cursor"])
        assertEquals(1, bus.eventsSince(access(), task, 1).size)
    }

    @Test fun localEmergencyStopFreezesPendingAndNewRequestsWithoutLeakingBody() = runTest {
        val never = CompletableDeferred<Unit>()
        val executor = object : Executor() {
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
                context.awaitingConfirmation(true); never.await(); return super.execute(context, operation)
            }
        }
        val bus = PhoneControlBus(this, Ledger(), executor, phoneFacadeTestStrings); val task = bus.create(access())
        bus.submit(access(), task, request("kill-request-0000001")); runCurrent(); bus.emergencyStop(); runCurrent()
        assertTrue(Json.canonical(bus.receipt(access(), task, "kill-request-0000001")).contains("cancelled"))
        assertThrows(ControlRequestException::class.java) { bus.submit(access(), task, request("kill-request-0000002")) }
        assertTrue(executor.calls.isEmpty())
    }
}
