package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.*
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** 每个参数均穿过协议载体、加密存储、工作台和实际聊天列表采用的展示模型。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrossAgentTimelineContractTest(private val backend: String) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun agents() = listOf("harness", "codex", "claude", "cursor", "opencode", "antigravity", "hermes", "pi")
            .map { arrayOf(it) }
    }

    private val scope = ConversationScope("timeline-$backend", "host", "account", "install")
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 73 }, "AES")
        override fun delete() = error("重开期间不能清空密钥")
    }
    private val local = RemoteLocalIds.encode("history")
    private val catalog = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) =
            AgentCommandCatalog(CatalogVersion("1"), emptyList())
    }

    @Test fun `发送回显和两次重开均保留唯一输入有序过程与外置终答`() = runBlocking {
        verifyRound(plain = false)
    }

    @Test fun `只有空思考的普通问答在归档和重开后仍为一问一答`() = runBlocking {
        verifyRound(plain = true)
    }

    private suspend fun verifyRound(plain: Boolean) {
        val rpc = TimelineContractRpc(backend, archived = false, older = true, plain = plain)
        val live = open(rpc) { controller, repository ->
            controller.editDraft("question")
            controller.sendDraft()
            withTimeout(5000) { rpc.sent.await() }
            assertEquals(listOf("old", "question"), controller.rows().filter { it.isUser }.map { it.text })
            rpc.emitTurn()
            withTimeout(5000) {
                controller.state.first { it.generation == GenerationState.COMPLETED }
                (repository as EventCommitBarrier).awaitPendingEventCommits()
            }
            controller.display()
        }
        val expected = if (plain) listOf("user:question", "final:answer") else listOf("user:question", "card:2", "thought:inspect", "text:progress",
            "call:one", "call:two", "final:answer")
        val all = listOf("user:old", "final:before") + expected
        assertEquals("实时", all, live)
        assertEquals("离线", live, open(null) { controller, _ -> controller.display() })
        val history = TimelineContractRpc(backend, archived = true, older = true, plain = plain).also { it.requestId = rpc.requestId }
        for (channel in listOf(history, null)) {
            open(channel) { controller, _ ->
                assertEquals("归档", expected, controller.display())
                if (!plain) {
                    val calls = controller.rows().flatMap { it.executionSteps }.associateBy { it.stepId }
                    assertEquals("归档补全工具结果", listOf("ok", "ok"), listOf("one", "two").map { calls[it]?.output })
                }
                controller.loadOlderHistory()
                withTimeout(5000) { controller.state.first { it.historyWindow.prependVersion > 0 } }
                val expanded = controller.display()
                assertEquals("补页", live, expanded)
                expanded
            }
        }
    }

    private suspend fun open(
        rpc: TimelineContractRpc?,
        verify: suspend (WorkbenchController, ConversationRepository) -> List<String>,
    ): List<String> {
        val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val mirror = EncryptedConversationMirror(ApplicationProvider.getApplicationContext(), scope, key, Dispatchers.Unconfined)
        val remote = rpc?.let { it.repository(lifetime, mirror) }
        val repository = remote?.let { MirroredConversationRepository(it, mirror) } ?: OfflineMirrorRepository(mirror)
        val controller = WorkbenchController(lifetime, repository, catalog, { scope },
            authoritativeMessageIds = true, sendAtomPersistence = mirror, persistenceDispatcher = Dispatchers.Unconfined,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        try {
            if (rpc?.backend == "antigravity" && !rpc.archived) rpc.carrier.create(requireNotNull(remote).workspace)
            controller.openThread(local)
            withTimeout(5000) { controller.state.first { it.timeline is Loadable.Ready || it.timeline is Loadable.Empty } }
            return verify(controller, repository)
        } finally {
            controller.closeAndAwait()
            remote?.close()
            lifetime.cancel()
            mirror.closeStore()
        }
    }

    private fun TimelineContractRpc.repository(lifetime: CoroutineScope, mirror: EncryptedConversationMirror): RemoteConversationRepository {
        val endpoint = AgentEndpoint(
            EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), "account", "host", BackendId(backend), "space"),
            "工作区",
        )
        return RemoteConversationRepository(
            carrier, RemoteWorkspace(endpoint, "/fixture", setOf(session)), lifetime, { local },
            allocateProjectionRevision = mirror.openRemoteProjectionSource(),
            onEvent = { _, event -> mirror.commitNativeEvents(listOf(event)) },
        ).apply { bindCodexArchiveEvidence(mirror::readCodexArchiveEvidence) }
    }

    private fun WorkbenchController.rows(): List<TimelineEntry> =
        (state.value.displayedTimeline as? Loadable.Ready)?.value.orEmpty()

    private fun WorkbenchController.display(): List<String> {
        val items = TimelineDisplayModel().build(rows(), state.value.generation, state.value.generationId)
        return items.flatMap { item ->
            when (item) {
                is TimelineDisplayItem.Single -> listOf(if (item.entry.isUser) "user:${item.entry.text}" else "final:${item.entry.text}")
                is TimelineDisplayItem.Execution -> execution(item.run)
                is TimelineDisplayItem.Question -> error("样本没有问答")
            }
        }
    }

    private fun execution(run: AssistantExecutionRun) = buildList {
        add("card:${run.toolCallCount}")
        run.steps.forEach {
            add(when (it) {
                is ExecutionStep.Thought -> "thought:${it.block.thought.trim()}"
                is ExecutionStep.ToolCall -> "call:${it.nativeStepId}"
                is ExecutionStep.Narrative -> "text:${(it.block as TimelineBlock.Paragraph).text}"
                is ExecutionStep.Attachments -> error("样本没有附件")
            })
        }
        if (run.hasFinalAnswer) add("final:${(run.finalBlocks.single() as TimelineBlock.Paragraph).text}")
    }
}
