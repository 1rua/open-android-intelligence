package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class UnavailableDraftPermissionTest : RemoteRepositoryFixture() {
    private val workspace = RemoteWorkspace(AgentEndpoint(key("work"), "work"), "/work")
    private val base = RepositoryTestCarrier(workspace)
    private val host = object : RemoteSessionCarrier by base {
        override suspend fun selectPermissionPreset(sessionId: String, preset: String) =
            throw RemoteSessionException("REMOTE_INVALID_PERMISSION_PRESET", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
    }
    private val original = RemoteDraftSettings.Selection(null, "workspace-write")
    private var saved = mapOf(local to original)
    private var failSave = false
    private val storage = object : RemoteDraftSettings.Storage {
        override suspend fun load() = saved
        override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) {
            if (failSave) throw java.io.IOException()
            saved = records
        }
    }
    private val failures = mutableListOf<PendingDelivery>()

    @Test fun `重开后旧权限导致明确未送达且回执标记这项预选`() = runTest {
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local },
            draftSettings = RemoteDraftSettings(storage), onEvent = { _, event ->
                if (event is VerifiedConversationEvent.PendingDeliveryUpdated && event.delivery.state == PendingDeliveryState.FAILED) {
                    failures += event.delivery
                }
            })
        try {
            repo.submitMessage(local, OutgoingMessage(ClientMessageId("first"), "原始正文"))
            runCurrent()
            assertEquals("REMOTE_SUBMISSION_NOT_SENT", failures.single().errorCode)
            assertEquals("REMOTE_DRAFT_PERMISSION_UNAVAILABLE", failures.single().failure?.code)
            assertEquals("workspace-write", failures.single().failure?.details)
            assertEquals(original, saved[local])
            assertTrue(base.prompts.isEmpty())
        } finally {
            repo.close()
        }
    }

    @Test fun `用户同意之前重试继续阻止且重开后撤销原权限仅手动重试才发送正文`() = runTest {
        val message = OutgoingMessage(ClientMessageId("first"), "原始正文")
        val otherId = RemoteLocalIds.encode("other")
        val other = RemoteDraftSettings.Selection(RemoteModelSelection(ModelKey("other")), original.permission)
        saved += otherId to other
        withRepo(backgroundScope) { repo ->
            repo.submitMessage(local, message)
            runCurrent()
        }
        withRepo(backgroundScope) { repo ->
            repo.submitMessage(local, message)
            runCurrent()
            assertTrue(base.prompts.isEmpty())
            assertTrue(repo.hasFailedDraftPermission(local, "workspace-write"))
            assertFalse(repo.discardFailedDraftPermission(local, "changed") { true })
            assertFalse(repo.discardFailedDraftPermission(otherId, "workspace-write") { false })
            failSave = true
            assertEquals("LOCAL_SAVE_FAILED", assertFailsWith<RemoteSessionException> {
                repo.discardFailedDraftPermission(local, "workspace-write") { true }
            }.code)
            failSave = false
            assertEquals(original, saved[local])
            assertTrue(repo.discardFailedDraftPermission(local, "workspace-write") { true })
            assertEquals(mapOf(otherId to other), saved)
            assertFalse(repo.hasFailedDraftPermission(local, "workspace-write"))
            assertTrue(base.prompts.isEmpty())
            repo.submitMessage(local, message)
            runCurrent()
            assertEquals("原始正文", base.prompts.single().second.single().text("text"))
        }
    }

    @Test fun `撤销不会清除同一会话中尚待确认的模型`() = runTest {
        val savedModel = RemoteModelSelection(ModelKey("selected-model"))
        saved = mapOf(local to original.copy(model = savedModel))
        withRepo(backgroundScope) { repo ->
            assertTrue(repo.discardFailedDraftPermission(local, "workspace-write") { true })
            assertEquals(RemoteDraftSettings.Selection(savedModel, null), saved[local])
        }
    }
    private suspend fun withRepo(scope: CoroutineScope, block: suspend (RemoteConversationRepository) -> Unit) {
        val repo = RemoteConversationRepository(host, workspace, scope, { local }, draftSettings = RemoteDraftSettings(storage))
        try {
            block(repo)
        } finally {
            repo.close()
        }
    }
}
