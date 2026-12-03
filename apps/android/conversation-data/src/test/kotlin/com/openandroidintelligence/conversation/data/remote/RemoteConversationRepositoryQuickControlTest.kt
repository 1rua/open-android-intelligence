package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteConversationRepositoryQuickControlTest {
    private val local = RemoteLocalIds.encode("hermes:相同/session")

    private fun key(workspace: String, backend: String = "hermes") = EndpointKey(
        RemoteServiceOrigin.fromCanonicalOrigin("https://remote.example"), "account", "host", BackendId(backend), workspace,
    )

    @Test fun `ACP 预加载接收会话计划和 Cursor 待办并保持轮次隔离`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first"), "一"), "/first")
        val preload = CompletableDeferred<Unit>()
        val carrier = RepositoryTestCarrier(workspace).apply { promptPreparation = { preload.await() } }
        val events = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> events += event })
        val snapshot = repo.projectedQuickControl(local)
        val otherSnapshot = repo.projectedQuickControl(RemoteLocalIds.encode("hermes:另一会话"))
        try {
            repo.submitMessage(local, OutgoingMessage(ClientMessageId("request"), "继续"))
            runCurrent()
            assertTrue(carrier.prompts.isEmpty())
            carrier.frames.emit(obj("method" to "session/update", "params" to obj("sessionId" to "hermes:相同/session", "update" to obj(
                "sessionUpdate" to "plan", "entries" to listOf(obj("content" to "计划", "status" to "pending")),
            ))))
            runCurrent()
            assertEquals("计划", snapshot.value.tasks.single().content)
            assertTrue(otherSnapshot.value.tasks.isEmpty())
            assertEquals(GenerationState.QUEUED, repo.generationState.value)

            carrier.frames.emit(obj("method" to "cursor/update_todos", "params" to obj("sessionId" to "hermes:相同/session",
                "todos" to listOf(obj("content" to "待办已完成", "status" to "completed")),
            )))
            carrier.frames.emit(obj("method" to "session/update", "params" to obj("sessionId" to "hermes:相同/session", "update" to obj(
                "sessionUpdate" to "agent_message_chunk", "content" to obj("type" to "text", "text" to "旧轮正文"),
            ))))
            runCurrent()
            assertEquals(SessionTaskStatus.COMPLETED, snapshot.value.tasks.single().status)
            assertTrue(events.none { it is VerifiedConversationEvent.TimelineUpsert })
            assertEquals(RemoteQuickControlUpdate.SnapshotUpdated(snapshot.value), repo.observeProjectedQuickControl(local).first())
            preload.complete(Unit)
            runCurrent()
            assertEquals(1, carrier.prompts.size)
        } finally {
            repo.close()
        }
    }

    @Test fun `Codex 仓储按会话暴露权威轮次补丁和快捷状态`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first", "codex"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace)
        val events = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> events += event })
        try {
            repo.timeline(local, PageRequest())
            runCurrent()
            val diff = "--- a/a.txt\n+++ b/a.txt\n@@ -1 +1 @@\n-before\n+after"
            carrier.frames.emit(obj("method" to "turn/diff/updated", "params" to obj(
                "threadId" to "hermes:相同/session", "turnId" to "turn", "diff" to diff,
            )))
            carrier.frames.emit(obj("method" to "thread/settings/updated", "params" to obj(
                "threadId" to "hermes:相同/session", "threadSettings" to obj(
                    "approvalPolicy" to "never", "sandboxPolicy" to obj("type" to "dangerFullAccess"),
                ),
            )))
            runCurrent()
            val update = events.filterIsInstance<VerifiedConversationEvent.TurnFileChangesUpdated>().single()
            assertEquals(mapOf("turn" to update.summary), repo.authoritativeTurnFileChanges(local))
            assertTrue(repo.authoritativeTurnFileChanges(RemoteLocalIds.encode("other")).isEmpty())
            assertEquals("danger-full-access", repo.projectedQuickControl(local).value.permission?.currentPreset)
        } finally {
            repo.close()
        }
    }
}
