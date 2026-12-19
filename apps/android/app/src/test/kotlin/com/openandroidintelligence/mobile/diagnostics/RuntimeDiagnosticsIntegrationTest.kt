package com.openandroidintelligence.mobile.diagnostics

import android.app.Application
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.assistant.AssistantHandoffRejectKind
import com.openandroidintelligence.mobile.assistant.AssistantHandoffResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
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

    private fun assertNoPrivateFields() {
        val bytes = directory.root.listFiles().orEmpty().filter { it.isFile }.joinToString { it.readText() }
        listOf("secret-connection-token", "短信原文", "account-secret", "private.example", "test-request-secret").forEach {
            assertFalse(bytes.contains(it))
        }
    }

    private class TestChannel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://private.example", "account-secret", "host", "client", "connection", 1)
        override val capabilities = emptySet<String>()
        override val events = emptyFlow<com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent>()
        override val activeTransport = MutableStateFlow<RemoteTransportType?>(RemoteTransportType.LAN)
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long) = JsonValue.JNull
        override suspend fun close() = Unit
    }
}
