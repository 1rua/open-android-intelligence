package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACP_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteRuntimeModelSelectionTest : RemoteRuntimeRedesignTestSupport() {
    @Test fun `ACP 切换会话读取失败时不展示或写入原会话的模型`() = runBlocking {
        val other = "other-session"
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val selection = RemoteModelSelection(ModelKey("old-only", "opencode"))
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.opencode.v1")
        connection.chatReply = { method, args ->
            when (method) {
                "dsh/sessionList" -> obj("items" to listOf(ACP_SESSION, other).map {
                    obj("conversationId" to it, "title" to it)
                })
                "dsh/sessionModels" -> if (args.text("sessionId") == other) {
                    reading.complete(Unit)
                    release.await()
                    throw RemoteRpcException("MODEL_READ_FAILED")
                } else obj("groups" to listOf(obj("id" to "opencode", "models" to listOf(obj("id" to "old-only")))))
                else -> null
            }
        }
        openPrimary("opencode", ACP_SESSION)
        runtime.refreshModels().finish()
        val controller = requireNotNull(runtime.controller.value)
        assertEquals(selection.key, runtime.workspaceContext.value.models?.models?.singleOrNull()?.key)
        try {
            controller.openThread(local(other))
            withTimeout(TEST_TIMEOUT) { reading.await() }
            assertNull(runtime.workspaceContext.value.models)
        } finally {
            release.complete(Unit)
        }
        // 只观察打开会话自动触发的首次请求，不手动刷新来掩盖新页未发布的竞态。
        val notice = withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice == "MODEL_CATALOG_FAILED:MODEL_READ_FAILED" } }
        withTimeout(TEST_TIMEOUT) { runtime.workspaceContext.first { !it.modelBusy } }
        assertNull(runtime.workspaceContext.value.models)
        assertEquals(local(other), notice.activeThreadId)
        assertNull(runtime.agentConnection.value.errorCode)
        runtime.selectModel(selection).finish()
        assertTrue(connection.channel(PRIMARY).calls.none { it.endpoint == "dsh/selectModel" })
    }

    @Test fun `Codex 同会话模型刷新失败保留原目录并单独提示`() = runBlocking {
        val model = "known"
        connection.chatReply = { method, _ ->
            if (method == "model/list") obj("data" to listOf(obj("model" to model, "supportedReasoningEfforts" to emptyList<Any>())))
            else null
        }
        openPrimary("codex", CODEX_SESSION)
        runtime.refreshModels().finish()
        val controller = requireNotNull(runtime.controller.value)
        val original = requireNotNull(runtime.workspaceContext.value.models)
        assertEquals(model, original.models.single().key.modelId)
        connection.chatReply = { method, _ -> if (method == "model/list") throw RemoteRpcException("MODEL_READ_FAILED") else null }
        runtime.refreshModels().finish()
        assertEquals(original, runtime.workspaceContext.value.models)
        assertEquals("MODEL_CATALOG_FAILED:MODEL_READ_FAILED", controller.state.value.notice)
        assertNull(runtime.agentConnection.value.errorCode)
    }

    @Test fun `首发模型先确认时等待新会话真实目录且保留默认思考强度`() = runBlocking {
        val host = ModelHost(null)
        val release = CompletableDeferred<Unit>()
        connection.chatReply = { method, args ->
            val result = host.reply(method, args)
            if (method == "thread/read" && args.text("threadId") == host.created &&
                currentCoroutineContext()[RemoteRpcSendGuard] == null) release.await()
            result
        }
        openPrimary("codex", CODEX_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        val selected = RemoteModelSelection(ModelKey("chosen", "codex"), "high")
        try {
            controller.createThread()
            withTimeout(TEST_TIMEOUT) { runtime.workspaceContext.first { it.models?.models?.isNotEmpty() == true } }
            runtime.selectModel(selected).finish()
            controller.editDraft("首发")
            controller.sendDraft()
            withTimeout(TEST_TIMEOUT) { host.catalogRead.await(); host.draftReadStarted.await() }
            host.allowDraftRead.complete(Unit)
            withTimeout(TEST_TIMEOUT) { host.sent.await() }
            val waiting = runtime.workspaceContext.value
            assertTrue("目录仍在读取时不能提前结束等待", waiting.modelBusy)
            assertNull(waiting.modelConversationId)
            assertNull(waiting.models)
            release.complete(Unit)
            val ready = withTimeout(TEST_TIMEOUT) { runtime.workspaceContext.first { !it.modelBusy } }
            assertEquals(local(host.created), ready.modelConversationId)
            assertEquals(selected, ready.models?.selected)
            assertEquals("high", ready.models?.defaultEfforts?.get(selected.key))
        } finally {
            release.complete(Unit)
            host.allowDraftRead.complete(Unit)
        }
    }

    @Test fun `Codex 草稿预选晚确认后仍公布会话手动改选结果`() = runBlocking {
        verifyModelSelectionDuringDraftConfirmation()
    }

    @Test fun `Codex 草稿预选晚确认后仍显示会话手动改选错误`() = runBlocking {
        verifyModelSelectionDuringDraftConfirmation("THREAD_NOT_FOUND")
    }

    private suspend fun verifyModelSelectionDuringDraftConfirmation(selectionError: String? = null) {
        val host = ModelHost(selectionError)
        connection.chatReply = host::reply
        openPrimary("codex", CODEX_SESSION)
        runtime.refreshModels().finish()
        val controller = requireNotNull(runtime.controller.value)
        val draftModel = RemoteModelSelection(ModelKey("chosen", "codex"), "high")
        val explicitModel = RemoteModelSelection(ModelKey("changed", "codex"), "high")
        try {
            controller.createThread()
            runtime.selectModel(draftModel).finish()
            assertEquals(draftModel, runtime.workspaceContext.value.models?.selected)
            controller.editDraft("first")
            controller.sendDraft()
            withTimeout(TEST_TIMEOUT) {
                host.draftReadStarted.await()
                host.catalogRead.await()
                // 条件与模型控件一致。用户在目录已可用时点选，不必等首轮的预选校验。
                runtime.workspaceContext.first { !it.modelBusy && it.models?.models?.isNotEmpty() == true }
            }
            assertEquals(local(host.created), controller.state.value.activeThreadId)

            host.selectingManually.complete(Unit)
            val selection = runtime.selectModel(explicitModel)
            assertFalse(selection.isCompleted)
            host.allowDraftRead.complete(Unit)
            withTimeout(TEST_TIMEOUT) { host.manualReadStarted.await() }
            val busyWhileSelecting = runtime.workspaceContext.value.modelBusy
            host.allowManualRead.complete(Unit)
            selection.finish()
            withTimeout(TEST_TIMEOUT) { host.sent.await() }

            assertEquals(selectionError, runtime.agentConnection.value.errorCode)
            assertEquals(if (selectionError == null) explicitModel else draftModel, runtime.workspaceContext.value.models?.selected)
            assertTrue("手动改选回执仍在等待时，模型控件应保持忙碌", busyWhileSelecting)
            assertFalse(runtime.workspaceContext.value.modelBusy)
        } finally {
            host.allowDraftRead.complete(Unit)
            host.allowManualRead.complete(Unit)
        }
    }

    private class ModelHost(private val selectionError: String?) {
        val created = "draft-created"
        val catalogRead = CompletableDeferred<Unit>()
        val draftReadStarted = CompletableDeferred<Unit>()
        val allowDraftRead = CompletableDeferred<Unit>()
        val selectingManually = CompletableDeferred<Unit>()
        val manualReadStarted = CompletableDeferred<Unit>()
        val allowManualRead = CompletableDeferred<Unit>()
        val sent = CompletableDeferred<Unit>()

        suspend fun reply(method: String, args: JsonValue.JObject): JsonValue? = when (method) {
            "thread/start" -> obj("thread" to obj("id" to created, "cwd" to "/codex", "createdAt" to 1, "updatedAt" to 1))
            "turn/start" -> obj("accepted" to true, "generationId" to "turn").also { sent.complete(Unit) }
            "thread/read" -> if (args.text("threadId") == created) readCreatedThread() else null
            "model/list" -> obj("data" to listOf("chosen", "changed").map {
                obj("model" to it, "defaultReasoningEffort" to "high",
                    "supportedReasoningEfforts" to listOf(obj("reasoningEffort" to "high")))
            })
            else -> null
        }

        private suspend fun readCreatedThread(): JsonValue {
            when {
                // 首轮预选校验是本轮发送的一部分，传输边界带有发送守卫。
                currentCoroutineContext()[RemoteRpcSendGuard] != null -> {
                    draftReadStarted.complete(Unit)
                    allowDraftRead.await()
                }
                selectingManually.isCompleted -> {
                    manualReadStarted.complete(Unit)
                    allowManualRead.await()
                    if (selectionError != null) throw RemoteRpcException(selectionError)
                }
                else -> catalogRead.complete(Unit)
            }
            return obj("thread" to obj("id" to created))
        }
    }
}
