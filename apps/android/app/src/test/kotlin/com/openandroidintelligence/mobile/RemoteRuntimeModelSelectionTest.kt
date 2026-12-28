package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX_SESSION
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteRuntimeModelSelectionTest : RemoteRuntimeRedesignTestSupport() {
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
                obj("model" to it, "supportedReasoningEfforts" to listOf(obj("reasoningEffort" to "high")))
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
