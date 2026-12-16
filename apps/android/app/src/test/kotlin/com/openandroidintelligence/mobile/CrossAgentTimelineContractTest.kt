package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.*
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.openandroidintelligence.ui.resources.R as UiR

/** 每个后端都经由协议载体、加密存储和工作台状态进入 Compose 时间线。 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w420dp-h1000dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CrossAgentTimelineContractTest(private val backend: String) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun agents() = listOf("harness", "codex", "claude", "cursor", "opencode", "antigravity", "hermes", "pi")
            .map { arrayOf(it) }
    }

    @get:Rule
    val compose = createComposeRule()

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

    @Test fun `发送回显和两次重开均保留唯一输入有序过程与外置终答`() {
        verifyTimeline(plain = false)
    }

    @Test fun `只有空思考的普通问答在归档和重开后仍为一问一答`() {
        verifyTimeline(plain = true)
    }

    private fun verifyTimeline(plain: Boolean) {
        val snapshots = runBlocking { verifyRound(plain) }
        val current = mutableStateOf(snapshots.first())
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                val snapshot = current.value
                key(snapshot.stage) {
                    MessageTimeline(
                        entries = snapshot.state.rows(),
                        generation = snapshot.state.generation,
                        generationId = snapshot.state.generationId,
                        turnFileChangesByGeneration = snapshot.state.turnFileChangesByGeneration,
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                }
            }
        }
        snapshots.forEach { snapshot ->
            compose.runOnIdle { current.value = snapshot }
            try {
                assertBubbles(snapshot.stage.includesOlderTurn)
                if (plain) {
                    compose.onNode(tagPrefix("turn-process-summary:")).assertDoesNotExist()
                } else {
                    assertProcessCard(snapshot.stage.hasArchivedResults)
                }
            } catch (failure: AssertionError) {
                throw AssertionError("${snapshot.stage.label}的界面与时间线契约不符", failure)
            }
        }
    }

    private fun assertBubbles(includesOlderTurn: Boolean) {
        val expected = if (includesOlderTurn) listOf("old", "before", "question", "answer") else listOf("question", "answer")
        val bubble = tagPrefix("message-bubble:")
        compose.onAllNodes(bubble, useUnmergedTree = true).assertCountEquals(expected.size)
        val nodes = expected.map { text ->
            compose.onNode(bubble and hasAnyDescendant(hasText(text)), useUnmergedTree = true)
        }
        assertTopToBottom(*nodes.toTypedArray())
    }

    private fun assertProcessCard(hasArchivedResults: Boolean) {
        val process = tagPrefix("turn-process-summary:")
        compose.onAllNodes(process).assertCountEquals(1)
        val resources = ApplicationProvider.getApplicationContext<Application>().resources
        val caption = resources.getQuantityString(UiR.plurals.conv_turn_process_tool_calls, 2, 2)
        val summary = compose.onNode(clickLabel(UiR.string.conv_turn_process_expand_label) and hasText(caption))
        val question = compose.onNodeWithText("question")
        val answer = compose.onNode(hasText("answer") and !hasAnyAncestor(process))
        val progress = compose.onNode(hasText("progress") and hasAnyAncestor(process))
        assertTopToBottom(question, summary, answer)
        compose.onNodeWithText("progress").assertDoesNotExist()
        summary.performClick()

        val thought = compose.onNode(clickLabel(UiR.string.conv_thought_action_expand_label) and hasAnyAncestor(process))
        val tools = clickLabel(UiR.string.conv_tool_action_expand_label) and hasAnyAncestor(process)
        val collapsedTools = compose.onAllNodes(tools).assertCountEquals(2)
        assertTopToBottom(thought, progress, collapsedTools[0], collapsedTools[1], answer)
        thought.performClick()
        // ACP 思考先收到空白分片，展开后按去掉首尾空白的可读正文核对。
        val reasoning = SemanticsMatcher("思考正文为 inspect") { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.trim() == "inspect" }
        }
        compose.onNode(reasoning and hasAnyAncestor(process)).assertIsDisplayed()
        compose.onNode(clickLabel(UiR.string.conv_thought_action_collapse_label)).performClick()
        assertToolDetails(tools, hasArchivedResults)

        compose.onNode(clickLabel(UiR.string.conv_turn_process_collapse_label)).performClick()
        compose.onNodeWithText("progress").assertDoesNotExist()
        answer.assertIsDisplayed()
    }

    private fun assertToolDetails(collapsedTool: SemanticsMatcher, hasArchivedResults: Boolean) {
        val expandedTool = compose.onNode(clickLabel(UiR.string.conv_tool_action_collapse_label))
        val collapsedTools = compose.onAllNodes(collapsedTool)
        val results = listOf("one-result", "two-result").map { compose.onNodeWithText(it) }
        for ((index, result) in results.withIndex()) {
            collapsedTools[index].performClick()
            expandedTool.assertIsDisplayed()
            collapsedTools.assertCountEquals(1)
            if (hasArchivedResults) result.assertIsDisplayed()
            results[1 - index].assertDoesNotExist()
            expandedTool.performClick()
            collapsedTools.assertCountEquals(2)
            result.assertDoesNotExist()
        }
    }

    private fun assertTopToBottom(vararg nodes: SemanticsNodeInteraction) {
        val positions = nodes.map { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top }
        assertTrue("气泡与步骤应从上到下排列，实际位置为 $positions", positions.zipWithNext().all { (a, b) -> a < b })
    }

    private fun tagPrefix(prefix: String) = SemanticsMatcher("标签以 $prefix 开头") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }

    private fun clickLabel(resource: Int): SemanticsMatcher {
        val label = ApplicationProvider.getApplicationContext<Application>().getString(resource)
        return SemanticsMatcher("点击操作为 $label") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }
    }

    private suspend fun verifyRound(plain: Boolean): List<TimelineSnapshot> {
        val rpc = TimelineContractRpc(backend, archived = false, older = true, plain = plain)
        val latest = if (plain) listOf("user:question", "final:answer") else listOf(
            "user:question", "card:2", "thought:inspect", "text:progress", "call:one", "call:two", "final:answer",
        )
        val complete = listOf("user:old", "final:before") + latest
        val live = open(rpc) { controller, repository ->
            controller.editDraft("question")
            controller.sendDraft()
            withTimeout(5000) { rpc.sent.await() }
            assertEquals(listOf("old", "question"), controller.state.value.rows().filter { it.isUser }.map { it.text })
            rpc.emitTurn()
            withTimeout(5000) {
                controller.state.first { it.generation == GenerationState.COMPLETED }
                (repository as EventCommitBarrier).awaitPendingEventCommits()
            }
            controller.capture(Stage.LIVE, complete)
        }
        val offline = open(null) { controller, _ -> controller.capture(Stage.OFFLINE_FIRST, complete) }
        val archive = TimelineContractRpc(backend, archived = true, older = true, plain = plain).apply {
            requestId = rpc.requestId
        }
        return listOf(live, offline) + verifyHistory(archive, latest, complete, plain) + verifyHistory(null, latest, complete, plain)
    }

    private suspend fun verifyHistory(
        rpc: TimelineContractRpc?,
        latest: List<String>,
        complete: List<String>,
        plain: Boolean,
    ): List<TimelineSnapshot> = open(rpc) { controller, _ ->
        val first = if (rpc != null) Stage.ARCHIVE else Stage.OFFLINE_SECOND
        val paged = if (rpc != null) Stage.ARCHIVE_PAGED else Stage.OFFLINE_PAGED
        val opened = controller.capture(first, latest)
        if (!plain) {
            val calls = opened.state.rows().flatMap { it.executionSteps }.associateBy { it.stepId }
            assertEquals("${first.label}的工具结果", listOf("one-result", "two-result"), listOf("one", "two").map { calls[it]?.output })
        }
        controller.loadOlderHistory()
        withTimeout(5000) { controller.state.first { it.historyWindow.prependVersion > 0 } }
        listOf(opened, controller.capture(paged, complete))
    }

    private fun WorkbenchController.capture(stage: Stage, expected: List<String>): TimelineSnapshot {
        val snapshot = state.value
        assertEquals(stage.label, expected, snapshot.display())
        return TimelineSnapshot(stage, snapshot)
    }

    private enum class Stage(val label: String, val includesOlderTurn: Boolean, val hasArchivedResults: Boolean) {
        LIVE("实时", true, false),
        OFFLINE_FIRST("首次离线重开", true, false),
        ARCHIVE("联网对账", false, true),
        ARCHIVE_PAGED("联网补页", true, true),
        OFFLINE_SECOND("再次离线重开", false, true),
        OFFLINE_PAGED("离线补页", true, true),
    }

    private data class TimelineSnapshot(val stage: Stage, val state: WorkbenchUiState)

    private suspend fun <T> open(
        rpc: TimelineContractRpc?,
        verify: suspend (WorkbenchController, ConversationRepository) -> T,
    ): T {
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

    private fun WorkbenchUiState.rows(): List<TimelineEntry> = (displayedTimeline as? Loadable.Ready)?.value.orEmpty()

    private fun WorkbenchUiState.display(): List<String> {
        val items = TimelineDisplayModel().build(rows(), generation, generationId, turnFileChangesByGeneration)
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
