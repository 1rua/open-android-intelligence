package com.openandroidintelligence.mobile.assistant

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestSupport
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogCode
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel.INFO
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel.WARN
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class AssistantBridgeHandoffDiagnosticsTest : RemoteRuntimeRedesignTestSupport() {
    private val app get() = context as OpenAndroidIntelligenceApplication
    private val store get() = requireNotNull(app.runtimeLogStore)

    @Test fun `未连接时早拒甲乙甲各记一次且仍返回当前请求回执`() = withBridge { bridge ->
        val token = requireNotNull(bridge.token)
        bridge.send("handoff", token = "invalid-token", handoffId = FIRST)
        bridge.send("handoff")
        assertNull(bridge.state.handoff)
        assertTrue(handoffLogs().isEmpty())

        listOf(FIRST, SECOND, FIRST).forEach { id ->
            bridge.send("handoff", handoffId = id)
            bridge.assertHandoff(id, AssistantHandoffState.REJECTED)
        }
        assertEquals(listOf(WARN to RuntimeLogCode.DENIED, WARN to RuntimeLogCode.DENIED), handoffLogs())
        val log = app.noBackupFilesDir.resolve("diagnostics/runtime-log-v1.jsonl").readText()
        listOf(token, FIRST, SECOND, requireNotNull(bridge.state.handoff).reason).forEach { assertFalse(log.contains(it)) }
    }

    @Test fun `已绑定助手暂失工作区身份时隐藏回执但记录早拒`(): Unit = runBlocking {
        openPrimary()
        withBridge { bridge ->
            assertTrue(bridge.state.connected)
            assertTrue(bridge.state.sessionReady)
            val originalToken = requireNotNull(bridge.token)
            val session = requireNotNull(bridge.state.sessionId)
            connection.account.value = null
            assertNull(runtime.assistantAccess().identity)

            bridge.send("handoff", handoffId = FIRST)

            assertEquals(originalToken, bridge.token)
            assertFalse(bridge.state.connected)
            assertNull(bridge.state.sessionId)
            assertNull(bridge.state.handoff)
            assertEquals(listOf(WARN to RuntimeLogCode.DENIED), handoffLogs())

            connection.account.value = connection.restorableAccount
            bridge.send("handoff", handoffId = FIRST)
            assertEquals(session, bridge.state.sessionId)
            bridge.assertHandoff(FIRST, AssistantHandoffState.REJECTED)
            assertEquals(listOf(WARN to RuntimeLogCode.DENIED), handoffLogs())
        }
    }

    @Test fun `准备阶段超时和主工作台实际接管各只记录一次`(): Unit = runBlocking {
        openPrimary()
        withBridge { bridge ->
            assertTrue(bridge.state.sessionReady)
            val session = requireNotNull(bridge.state.sessionId)

            bridge.send("handoff", handoffId = FIRST, deadline = SystemClock.elapsedRealtime() - 1L)
            bridge.assertHandoff(FIRST, AssistantHandoffState.REJECTED)
            assertEquals(listOf(WARN to RuntimeLogCode.TIMEOUT), handoffLogs())

            bridge.send("handoff", handoffId = SECOND)
            bridge.assertHandoff(SECOND, AssistantHandoffState.PREPARED)
            assertEquals(listOf(WARN to RuntimeLogCode.TIMEOUT), handoffLogs())

            val key = AssistantHandoffKey(session, SECOND)
            assertTrue(runtime.consumeAssistantHandoff(key) is AssistantHandoffResult.Accepted)
            bridge.send("handoff", handoffId = SECOND)
            bridge.assertHandoff(SECOND, AssistantHandoffState.ACCEPTED)
            assertEquals(listOf(WARN to RuntimeLogCode.TIMEOUT, INFO to RuntimeLogCode.SUCCESS), handoffLogs())
        }
    }

    private inline fun withBridge(test: (BridgeClient) -> Unit) {
        val intent = Intent(app, AssistantBridgeService::class.java)
        val instance = AssistantBridgeService().also { it.runtimeForTest = runtime }
        val service = ServiceController.of(instance, intent).create()
        try {
            val bridge = BridgeClient(Messenger(service.get().onBind(intent)))
            bridge.send("connect")
            test(bridge)
        } finally {
            service.destroy()
        }
    }

    private fun handoffLogs(): List<Pair<RuntimeLogLevel, RuntimeLogCode?>> {
        // 用同步事件提交此前排队的日志，避免依赖后台批量写入时机。
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.RTC_DIAGNOSTIC, RuntimeLogCode.RTC_TEXT_DECODE_FAILED)
        return store.snapshot().records.filter { it.event == RuntimeLogEvent.ASSISTANT_HANDOFF_RESULT }.map { it.level to it.code }
    }

    private class BridgeClient(private val commands: Messenger) {
        private var lastState: AssistantStateDto? = null
        val state get() = requireNotNull(lastState)
        var token: String? = null
            private set
        private val reply = Messenger(Handler(Looper.getMainLooper()) { frame ->
            token = frame.data.getString("token")
            lastState = frame.data.getString("state")?.let(::decodeState)
            true
        })

        fun send(command: String, token: String? = this.token, handoffId: String? = null, deadline: Long? = null) {
            commands.send(Message.obtain().apply {
                replyTo = reply
                data = Bundle().apply {
                    putInt("version", ASSISTANT_BRIDGE_VERSION)
                    putString("command", command)
                    token?.let { putString("token", it) }
                    handoffId?.let { putString("handoffId", it) }
                    deadline?.let { putLong("deadlineElapsedRealtimeMs", it) }
                }
            })
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun assertHandoff(id: String, status: AssistantHandoffState) {
            val receipt = requireNotNull(state.handoff)
            assertEquals(id, receipt.handoffId)
            assertEquals(status.wireValue, receipt.state)
        }
    }

    private companion object {
        const val FIRST = "test-private-bridge-request-a"
        const val SECOND = "test-private-bridge-request-b"
    }
}
