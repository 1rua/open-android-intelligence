package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.data.remote.DRAFT_PERMISSION_UNAVAILABLE_CODE
import com.openandroidintelligence.conversation.data.remote.hasFailedDraftPermission
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACP_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 保留升级前的加密文档格式，从工作台发送并检查实际传给电脑的权限和正文。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteAcpDraftUpgradeTest : RemoteRuntimeRedesignTestSupport() {
    private val sent = CompletableDeferred<Unit>()
    private val message = "恢复待发送的内容"
    private val preset = "danger-full-access"
    private val created = "created-session"
    private val modes = obj("currentModeId" to "ask", "availableModes" to
        listOf("ask", "workspace-write", preset, "acp-mode:$preset").map { obj("id" to it, "name" to it) })
    private val config = listOf(obj("id" to "mode", "type" to "select", "category" to "mode", "currentValue" to "ask",
        "options" to listOf("ask", "workspace-write", preset, "acp-mode:$preset").map { obj("value" to it, "name" to it) }))

    @Test fun 旧宿主预设与原生模式同名时必须手选后重试才能发送(): Unit = runBlocking {
        openAcp()
        legacyDraft(local(ACP_SESSION), preset)
        restartRuntime()
        val controller = openAcp()
        assertBlocked(controller, preset)
        runtime.selectPermissionPreset(preset).finish()
        assertFalse(sent.isCompleted)
        controller.retryPendingSubmissions()
        awaitDelivery(controller)
        assertMode(preset)
    }

    @Test fun 旧宿主预设在原号创建重试并重新绑定真实会话后仍待确认() = runBlocking {
        openAcp()
        legacyDraft("creation:attempt", "workspace-write")
        assertBlocked(bindAndRestart(), "workspace-write")
    }

    @Test fun 新版手选同名原生模式在创建重试和会话重开后按原值写入() = verifyNewMode(preset)

    @Test fun 新版合法原生模式自带旧前缀不被再次解码() = verifyNewMode("acp-mode:$preset")

    private fun verifyNewMode(mode: String) = runBlocking {
        val controller = openAcp()
        controller.createThread()
        awaitQuick { it.snapshot.permission?.currentPreset == "ask" }
        runtime.selectPermissionPreset(mode).finish()
        assertEquals(mode, runtime.quickControlState.value.snapshot.permission?.currentPreset)
        val repository = requireNotNull(runtime.repository)
        requireNotNull(repository.captureDraftCreationSettings("attempt")).invoke()
        val restored = bindAndRestart()
        restored.editDraft(message)
        restored.sendDraft()
        awaitDelivery(restored)
        assertMode(mode)
    }

    private suspend fun bindAndRestart(): WorkbenchController {
        restartRuntime()
        val owner = openAcp().localConversationScope
        val repository = requireNotNull(runtime.repository)
        assertEquals(local(created), repository.createIsolatedConversation(owner, "attempt").id.value)
        restartRuntime()
        return openAcp(created)
    }

    @Test fun 无法按旧版规则识别的前缀不能作为另一个原生模式写入() = runBlocking {
        openAcp()
        // 旧版对普通 ask 不加前缀，对原生 acp-mode:ask 则会加第二层前缀。
        legacyDraft(local(ACP_SESSION), "acp-mode:ask")
        restartRuntime()
        assertBlocked(openAcp(), "acp-mode:ask")
    }

    @Test fun 旧版同名原生模式仅还原一层选择键() = runBlocking {
        openAcp()
        legacyDraft(local(ACP_SESSION), "acp-mode:$preset")
        restartRuntime()
        val controller = openAcp()
        controller.editDraft(message)
        controller.sendDraft()
        awaitDelivery(controller)
        assertMode(preset)
    }

    @Test fun 旧版工作台宿主权限仍写入其原有命令() = runBlocking {
        openPrimary()
        legacyDraft(local(MAIN_SESSION), preset)
        restartRuntime()
        connection.chatReply = { method, _ ->
            if (method == "session/prompt") obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) } else null
        }
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        controller.editDraft(message)
        controller.sendDraft()
        awaitDelivery(controller)
        val command = connection.channel(PRIMARY).calls.single { it.endpoint == "commands/execute" }
        assertEquals("/permission $preset", command.args.text("line"))
    }

    private suspend fun awaitDelivery(controller: WorkbenchController) {
        withTimeout(TEST_TIMEOUT) {
            sent.await()
            controller.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value.orEmpty()
                    .any { it.text == message && it.messageStatus == AgentMessageStatus.DELIVERED }
            }
        }
        controller.flushPendingPersistence()
    }

    private suspend fun assertBlocked(controller: WorkbenchController, value: String) {
        controller.editDraft(message)
        controller.sendDraft()
        val state = withTimeout(TEST_TIMEOUT) {
            controller.state.first { state ->
                state.pendingDeliveries.any { it.errorCode == "REMOTE_SUBMISSION_NOT_SENT" } ||
                    (state.timeline as? Loadable.Ready)?.value.orEmpty().any {
                        it.submissionFailureCode == "REMOTE_SUBMISSION_NOT_SENT" || it.messageStatus == AgentMessageStatus.DELIVERED
                    }
            }
        }
        val calls = connection.channel(PRIMARY).calls
        assertEquals(emptyList<String>(), calls.map { it.endpoint }.filter { it == "session/set_mode" || it == "session/prompt" })
        val rows = (state.timeline as? Loadable.Ready)?.value.orEmpty()
        val failure = state.pendingDeliveries.singleOrNull { it.errorCode == "REMOTE_SUBMISSION_NOT_SENT" }?.failure
            ?: rows.singleOrNull { it.submissionFailureCode == "REMOTE_SUBMISSION_NOT_SENT" }?.failure
        assertEquals(DRAFT_PERMISSION_UNAVAILABLE_CODE, failure?.code)
        assertEquals(value, failure?.details)
        controller.flushPendingPersistence()
        assertTrue(requireNotNull(runtime.repository).hasFailedDraftPermission(requireNotNull(state.activeThreadId), value))
    }

    private fun assertMode(expected: String) {
        val calls = connection.channel(PRIMARY).calls
        assertEquals(expected, calls.single { it.endpoint == "session/set_mode" }.args.text("modeId"))
        assertEquals(1, calls.count { it.endpoint == "session/prompt" })
    }

    private fun legacyDraft(id: String, permission: String) {
        val owner = requireNotNull(runtime.controller.value).localConversationScope
        val identity = requireNotNull(runtime.assistantIdentity)
        val peer = connection.authenticatedPeer(connection.channel(PRIMARY).scope.connectionId)
        // 旧版没有标记权限来源，协议预设和原生模式共用一个选择键。
        val scope = "remote-first-prompt-v1:" + Json.canonical(Json.of(listOf(owner.profileId, owner.gatewayId,
            owner.accountId, owner.installId, identity.account.epoch, peer.localFingerprint, peer.peerFingerprint, peer.role.name)))
        val entry = obj("id" to id, "permission" to permission)
        EncryptedDocuments(context, scope, key).write("pending", Json.canonical(obj("entries" to listOf(entry))).toByteArray())
    }

    private suspend fun openAcp(session: String = ACP_SESSION): WorkbenchController {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.acpHistoryHook = { modes }
        connection.chatReply = { method, _ ->
            when (method) {
                "dsh/sessionModes" -> modes
                "dsh/sessionHistory" -> obj("events" to emptyList<Any>(), "configOptions" to config)
                "session/new" -> obj("sessionId" to created, "configOptions" to config)
                "session/prompt" -> obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) }
                "dsh/sessionList" -> obj("items" to listOf(obj("conversationId" to session, "title" to "已有会话")))
                else -> null
            }
        }
        openPrimary("pi", session)
        awaitQuick { it.snapshot.permission?.currentPreset == "ask" }
        val controller = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.historyHydrated && (it.timeline == Loadable.Empty || it.timeline is Loadable.Ready) } }
        return controller
    }
}
