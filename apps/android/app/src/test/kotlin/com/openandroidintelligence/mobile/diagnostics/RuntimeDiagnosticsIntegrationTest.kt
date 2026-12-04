package com.openandroidintelligence.mobile.diagnostics

import android.app.Application
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.TestDocumentKeys
import com.openandroidintelligence.mobile.assistant.AssistantHandoffRejectKind
import com.openandroidintelligence.mobile.assistant.AssistantHandoffResult
import com.openandroidintelligence.mobile.plugins.RemotePhoneControlComposition
import com.openandroidintelligence.mobile.plugins.SMS_PLUGIN_ID
import com.openandroidintelligence.mobile.plugins.withSmsDiagnosticsHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RuntimeDiagnosticsIntegrationTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun connectionOutcomeAndHandoffRecordOnlyKnownMetadata() = runTest {
        val store = RuntimeLogStore(directory.root, RuntimeLogProcess.MAIN)
        val diagnostics = RuntimeDiagnostics(store)
        val channel = TestChannel()
        assertSame(channel, diagnostics.connect { channel })
        diagnostics.tunnel(RuntimeLogEvent.CONNECTION_REUSED, channel)
        diagnostics.sessionSelected(replacing = true)
        diagnostics.handoff(AssistantHandoffResult.Rejected("短信原文", AssistantHandoffRejectKind.TIMEOUT))
        val failure = RemoteRpcException("Bearer secret-connection-token")
        val observed = runCatching { diagnostics.connect { throw failure } }.exceptionOrNull()
        assertSame(failure, observed)
        assertEquals(
            listOf(
                RuntimeLogEvent.CONNECTION_ATTEMPT to null,
                RuntimeLogEvent.CONNECTION_ESTABLISHED to RuntimeLogCode.LAN,
                RuntimeLogEvent.CONNECTION_REUSED to RuntimeLogCode.LAN,
                RuntimeLogEvent.SESSION_SWITCHED to null,
                RuntimeLogEvent.ASSISTANT_HANDOFF_RESULT to RuntimeLogCode.TIMEOUT,
                RuntimeLogEvent.CONNECTION_ATTEMPT to null,
                RuntimeLogEvent.CONNECTION_FAILED to RuntimeLogCode.FAILED,
            ), store.snapshot().records.map { it.event to it.code },
        )
        assertNoPrivateFields()
    }

    @Test fun recordsOnlyCurrentAssistantPreparationFailures() {
        val store = RuntimeLogStore(directory.root, RuntimeLogProcess.MAIN)
        val diagnostics = RuntimeDiagnostics(store)
        val conflict = AssistantHandoffResult.Rejected("草稿原文", AssistantHandoffRejectKind.CONFLICT)
        assertSame(conflict, diagnostics.recordHandoffPreparation({ false }) { conflict })
        assertSame(conflict, diagnostics.recordHandoffPreparation({ true }) { conflict })
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)

        val recorded = store.snapshot().records.filter { it.event == RuntimeLogEvent.ASSISTANT_HANDOFF_RESULT }
        assertEquals(listOf(RuntimeLogCode.CONFLICT), recorded.map { it.code })
        assertFalse(directory.root.listFiles().orEmpty().any { it.readText().contains("草稿原文") })
    }

    @Test fun phoneLogsOneDispatchAndPreservesUnknownSendOutcome() = runTest {
        val store = RuntimeLogStore(directory.root, RuntimeLogProcess.MAIN)
        var dispatches = 0
        val observed = observingExecutor(store) { context ->
            context.consumeSmsSendEffect()
            PhoneControlResult(ControlValue.Object(mapOf("content" to ControlValue.Text("短信原文"))),
                completion = PhoneControlCompletion.SMS_SEND_OUTCOME_UNKNOWN)
        }
        val result = observed.execute(executionContext { dispatches++ }, sendOperation())
        assertEquals(1, dispatches)
        assertEquals(PhoneControlCompletion.SMS_SEND_OUTCOME_UNKNOWN, result.completion)
        // 同步记录执行结束标记，使之前后台队列的记录可读。
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED, RuntimeLogCode.FAILED)
        assertEquals(listOf(RuntimeLogCode.PLUGIN_INVOKE, RuntimeLogCode.SEND_OUTCOME_UNKNOWN), store.snapshot().records
            .filter { it.event in setOf(RuntimeLogEvent.CAPABILITY_DISPATCHED, RuntimeLogEvent.CAPABILITY_RESULT) }.map { it.code })
        assertNoPrivateFields()
    }

    @Test fun deniedFenceIsNotLoggedAsDispatchAndFailureIsPreserved() = runTest {
        val store = RuntimeLogStore(directory.root, RuntimeLogProcess.MAIN)
        val denied = ControlRequestException("LOCAL_USER_REJECTED")
        val observed = observingExecutor(store) { context ->
            context.consumeSmsSendEffect()
            error("授权拒绝时不得到达发送")
        }
        assertSame(denied, runCatching { observed.execute(executionContext { throw denied }, sendOperation()) }.exceptionOrNull())
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED, RuntimeLogCode.FAILED)
        val capability = store.snapshot().records.filter { it.event != RuntimeLogEvent.CONNECTION_FAILED }
        assertEquals(listOf(RuntimeLogEvent.CAPABILITY_RESULT to RuntimeLogCode.DENIED), capability.map { it.event to it.code })
    }

    @Test fun locallyDisabledCapabilityIsDeniedAtThePhoneExecutionBoundary() = withSmsDiagnosticsHost { fixture ->
        runBlocking {
            fixture.host.setCapabilityPolicy(SMS_PLUGIN_ID, fixture.entry.key, CapabilityPolicy(enabled = false))
            val store = RuntimeLogStore(directory.root, RuntimeLogProcess.MAIN)
            val context = executionContext { error("读取请求不能进入短信发送") }.copy(
                beforeDispatch = { error("关闭能力后不能派发") },
            )
            val operation = ControlOperation.PluginInvoke(SMS_PLUGIN_ID, fixture.entry.key, "query",
                ControlValue.Object(mapOf("query" to ControlValue.Text("private-capability-query"))),
            )
            RemotePhoneControlComposition(fixture.app, this, fixture.host, fixture.grants,
                confirmLocally = { _, _, _ -> error("关闭能力后不能询问确认") }, metadataKeyProvider = TestDocumentKeys,
            ).use { phone ->
                phone.register(context.access) { true }.use {
                    val executor = DiagnosticPhoneControlExecutor(phone, RuntimeDiagnostics(store))
                    val error = runCatching { executor.execute(context, operation) }.exceptionOrNull() as ControlRequestException
                    assertEquals("LOCAL_CAPABILITY_DISABLED", error.code)
                    assertEquals(0, fixture.reads())
                }
            }
            store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)
            val records = store.snapshot().records.filter { it.event != RuntimeLogEvent.CONNECTION_FAILED }
            assertEquals(listOf(Triple(RuntimeLogLevel.WARN, RuntimeLogEvent.CAPABILITY_RESULT, RuntimeLogCode.DENIED)),
                records.map { Triple(it.level, it.event, it.code) })
            val rawLog = directory.root.resolve("runtime-log-v1.jsonl").readText()
            assertFalse(rawLog.contains("LOCAL_CAPABILITY_DISABLED"))
            assertFalse(rawLog.contains("private-capability-query"))
            assertNoPrivateFields()
        }
    }

    private fun assertNoPrivateFields() {
        val bytes = directory.root.listFiles().orEmpty().filter { it.isFile }.joinToString { it.readText() }
        listOf("secret-connection-token", "短信原文", "account-secret", "private.example", "test-request-secret").forEach {
            assertFalse(bytes.contains(it))
        }
    }

    private fun observingExecutor(store: RuntimeLogStore, execute: (PhoneExecutionContext) -> PhoneControlResult) =
        DiagnosticPhoneControlExecutor(object : PhoneControlExecutor {
            override fun requireCurrentAccess(access: ControlAccessBinding) = Unit
            override fun cancel(scope: ControlRequestScope) = Unit
            override fun capabilities(access: ControlAccessBinding) = ControlValue.Object(emptyMap())
            override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation) = execute(context)
        }, RuntimeDiagnostics(store))

    private fun executionContext(send: () -> Unit): PhoneExecutionContext {
        val principal = RemoteControlPrincipal(ControlOrigin.fromCanonical("https://private.example"), "account-secret",
            "controller", "host", "sha256:${"a".repeat(64)}", "sha256:${"b".repeat(64)}")
        return PhoneExecutionContext(
            ControlRequestScope(ControlTaskScope(principal, "task", 0, "process"), "test-request-secret"),
            ControlAccessBinding(principal, 0, "connection", 0), "c".repeat(64), {}, {}, consumeSmsSendEffect = send,
        )
    }

    private fun sendOperation() = ControlOperation.PluginInvoke(
        "org.openandroidintelligence.sms", "org.openandroidintelligence.sms.send@1", "send",
        ControlValue.Object(mapOf("message" to ControlValue.Text("短信原文"))),
    )

    private class TestChannel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://private.example", "account-secret", "host", "client", "connection", 1)
        override val capabilities = emptySet<String>()
        override val events = emptyFlow<com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent>()
        override val activeTransport = MutableStateFlow<RemoteTransportType?>(RemoteTransportType.LAN)
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long) = JsonValue.JNull
        override suspend fun close() = Unit
    }
}
