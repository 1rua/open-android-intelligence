package com.openandroidintelligence.mobile.assistant

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantHandoffDto
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogCode
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class AssistantBridgeHandoffDiagnosticsTest {
    private val app get() = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
    private val store get() = requireNotNull(app.runtimeLogStore)
    private val diagnostics get() = requireNotNull(RuntimeDiagnostics.from(app))

    @Test fun `未连接时实际返回拒绝且重发同一回执只记一次`() {
        val service = Robolectric.buildService(AssistantBridgeService::class.java).create()
        try {
            val commands = Messenger(service.get().onBind(Intent(app, AssistantBridgeService::class.java)))
            val replies = BridgeReplies()
            replies.send(commands, command = "connect")
            val token = requireNotNull(replies.token)

            replies.send(commands, command = "handoff", token = "invalid-token", handoffId = REQUEST)
            replies.send(commands, command = "handoff", token = token)
            assertTrue(replies.handoffs.isEmpty())
            assertTrue(handoffCodes().isEmpty())

            repeatsRejectedHandoff(commands, replies, token)
            assertEquals(listOf(RuntimeLogCode.DENIED), handoffCodes())
            val log = app.noBackupFilesDir.resolve("diagnostics/runtime-log-v1.jsonl").readText()
            assertFalse(log.contains(token))
            assertFalse(log.contains(REQUEST))
            assertFalse(log.contains(replies.handoffs.last().reason))
        } finally {
            service.destroy()
        }
    }

    @Test fun `回复未送出或不含当前拒绝时保留记录机会`() {
        val client = client()
        client.rejectBeforePreparation(REQUEST, "test-private-handoff-reason")
        sendFrame(client, receipt = null) { }
        sendFrame(client, receipt = rejected(id = "other-request")) { }
        sendFrame(client, receipt = rejected()) { throw RemoteException("test-reply-send-failure") }
        assertTrue(handoffCodes().isEmpty())

        sendFrame(client, receipt = rejected()) { }
        sendFrame(client, receipt = rejected()) { }
        assertEquals(listOf(RuntimeLogCode.DENIED), handoffCodes())
    }

    @Test fun `准备阶段拒绝和接管成功沿用运行时记录`() {
        val client = client()
        client.rejectBeforePreparation(REQUEST, "test-old-early-rejection")
        val target = AssistantHandoffTarget("profile", "account", "agent", null)
        val staged = AssistantHandoffResult.Prepared(target)
        publishRuntimeResult(client, staged)
        assertTrue(handoffCodes().isEmpty())

        val denied = AssistantHandoffResult.Rejected("test-preparation-rejection", AssistantHandoffRejectKind.TIMEOUT)
        publishRuntimeResult(client, denied)
        val accepted = AssistantHandoffResult.Accepted(target)
        publishRuntimeResult(client, accepted)
        assertEquals(listOf(RuntimeLogCode.TIMEOUT, RuntimeLogCode.SUCCESS), handoffCodes())
    }

    private fun repeatsRejectedHandoff(commands: Messenger, replies: BridgeReplies, token: String) {
        repeat(2) {
            val previousCount = replies.handoffs.size
            replies.send(commands, command = "handoff", token = token, handoffId = REQUEST)
            val receipt = replies.handoffs.drop(previousCount).last()
            assertEquals(REQUEST, receipt.handoffId)
            assertEquals(AssistantHandoffState.REJECTED.wireValue, receipt.state)
            assertTrue(receipt.reason.isNotBlank())
        }
    }

    private fun publishRuntimeResult(client: AssistantBridgeClientState, result: AssistantHandoffResult) {
        diagnostics.handoff(result)
        client.handoff = result
        sendFrame(client, result.toDto(null, null, REQUEST)) { }
    }

    private fun client() = AssistantBridgeClientState(
        reply = Messenger(Handler(Looper.getMainLooper())), token = "bridge-token", scope = AssistantClientScope(null), account = null,
    )

    private fun rejected(id: String = REQUEST) = AssistantHandoffDto(handoffId = id, state = AssistantHandoffState.REJECTED.wireValue)

    private fun sendFrame(client: AssistantBridgeClientState, receipt: AssistantHandoffDto?, send: (Message) -> Unit) {
        val state = AssistantStateDto(version = ASSISTANT_BRIDGE_VERSION, connected = false, handoff = receipt)
        sendAssistantStateFrame(client.token, state, emptyList(), null, send = { frame ->
            client.sendStateFrame(frame, send, diagnostics::handoff)
        }, onClientDied = { error("测试客户端不应被移除") })
    }

    private fun handoffCodes(): List<RuntimeLogCode?> {
        // 同步标记用于读取本次回执前已排队的普通日志。
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.RTC_DIAGNOSTIC, RuntimeLogCode.RTC_TEXT_DECODE_FAILED)
        return store.snapshot().records.filter { it.event == RuntimeLogEvent.ASSISTANT_HANDOFF_RESULT }.map { it.code }
    }

    private class BridgeReplies {
        val handoffs = mutableListOf<AssistantHandoffDto>()
        var token: String? = null
            private set
        private val reply = Messenger(Handler(Looper.getMainLooper()) { frame ->
            token = frame.data.getString("token")
            frame.data.getString("state")?.let(::decodeState)?.handoff?.let(handoffs::add)
            true
        })

        fun send(target: Messenger, command: String, token: String? = null, handoffId: String? = null) {
            target.send(Message.obtain().apply {
                replyTo = reply
                data = Bundle().apply {
                    putInt("version", ASSISTANT_BRIDGE_VERSION)
                    putString("command", command)
                    token?.let { putString("token", it) }
                    handoffId?.let { putString("handoffId", it) }
                }
            })
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private companion object {
        const val REQUEST = "test-private-bridge-request"
    }
}
