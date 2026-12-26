package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteDraftSnapshotTest : RemoteRepositoryFixture() {
    private val workspace = RemoteWorkspace(AgentEndpoint(key("work"), "work"), "/work")
    private val journal = Journal()
    private val base = RepositoryTestCarrier(workspace)
    private val confirmed = mutableListOf<String>()
    private var reject = false
    private val host = object : RemoteSessionCarrier by base {
        override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
            if (reject) throw RemoteRpcException("CREATE_REJECTED", RemoteDeliveryOutcome.REJECTED)
            return base.create(workspace)
        }
        override suspend fun selectPermissionPreset(sessionId: String, preset: String) =
            standardPermissionState().copy(currentPreset = preset).also { confirmed += preset }
    }

    private fun TestScope.repository() = RemoteConversationRepository(host, workspace, backgroundScope, { null },
        draftSettings = RemoteDraftSettings(journal))

    @Test fun `改选写盘失败后再次降低权限不得发送此前未保存的高权限`() = runTest {
        val repo = repository()
        try {
            repo.metadata.rememberPermission(standardPermissionState())
            repo.metadata.selectDraftPermission("workspace-write")
            repo.captureDraftCreationSettings("attempt")
            reject = true
            assertFailsWith<RemoteRpcException> { repo.createConversation(scope, "attempt") }
            reject = false
            repo.metadata.selectDraftPermission("danger-full-access")
            journal.failNext = true
            val failure = assertFailsWith<RemoteSessionException> { repo.createConversation(scope, "attempt") }
            assertEquals("LOCAL_SAVE_FAILED", failure.code)
            assertEquals("danger-full-access", repo.metadata.draftPermission?.currentPreset)
            repo.metadata.selectDraftPermission("workspace-write")
            val id = repo.createConversation(scope, "attempt").id.value
            repo.submitMessage(id, OutgoingMessage(ClientMessageId("retry"), "retry"))
            runCurrent()
            assertEquals(listOf("workspace-write"), confirmed)
        } finally {
            repo.close()
        }
    }

    @Test fun `同页失败后只改模型保留原权限并在下次创建前写入新模型`() = runTest {
        val repo = repository()
        try {
            val initial = RemoteModelSelection(ModelKey("first", "hermes"))
            val latest = RemoteModelSelection(ModelKey("second", "hermes"))
            repo.metadata.rememberPermission(standardPermissionState())
            repo.metadata.selectDraftPermission("workspace-write")
            repo.metadata.selectDraftModel(initial)
            repo.captureDraftCreationSettings("attempt")
            reject = true
            assertFailsWith<RemoteRpcException> { repo.createConversation(scope, "attempt") }
            assertEquals("workspace-write", repo.metadata.draftPermission?.currentPreset)
            repo.metadata.selectDraftModel(latest)
            val retry = repo.reserveDraftCreation(stillOwnsDraft = { true })
            assertFailsWith<RemoteRpcException> {
                retry.createConversation(scope, "attempt") {
                    assertEquals(RemoteDraftSettings.Selection(latest, "workspace-write"), journal.entries["creation:attempt"])
                }
            }
        } finally {
            repo.close()
        }
    }

    @Test fun `同一创建号再次捕获覆盖已落盘权限且空捕获不会抹掉新选择`() = runTest {
        val repo = repository()
        try {
            repo.metadata.rememberPermission(standardPermissionState())
            repo.metadata.selectDraftPermission("danger-full-access")
            repo.captureDraftCreationSettings("first")
            reject = true
            assertFailsWith<RemoteRpcException> { repo.createConversation(scope, "first") }
            repo.metadata.selectDraftPermission("workspace-write")
            repo.captureDraftCreationSettings("first")
            assertNull(repo.metadata.draftPermission?.currentPreset)
            repo.captureDraftCreationSettings("first")
            reject = false
            val id = repo.createIsolatedConversation(scope, "first").id.value
            repo.submitMessage(id, OutgoingMessage(ClientMessageId("retry"), "retry"))
            runCurrent()
            assertEquals(listOf("workspace-write"), confirmed)
        } finally {
            repo.close()
        }
    }

    @Test fun `发送前写盘遇到一次故障也不能用另页高权限覆盖原稿限制`() = runTest {
        val repo = repository()
        try {
            repo.metadata.rememberPermission(standardPermissionState())
            repo.metadata.selectDraftPermission("workspace-write")
            repo.captureDraftCreationSettings("first")
            repo.metadata.selectDraftPermission("danger-full-access")
            journal.failNext = true
            val attempt = repo.reserveDraftCreation(stillOwnsDraft = { false })
            val failure = assertFailsWith<RemoteSessionException> {
                attempt.createConversation(scope, "first") { error("保存失败不得派发") }
            }
            assertEquals("LOCAL_SAVE_FAILED", failure.code)
            val id = repo.createIsolatedConversation(scope, "first").id.value
            repo.submitMessage(id, OutgoingMessage(ClientMessageId("retry"), "retry"))
            runCurrent()
            assertEquals(listOf("workspace-write"), confirmed)
            assertEquals("danger-full-access", repo.metadata.draftPermission?.currentPreset)
        } finally {
            repo.close()
        }
    }

    @Test fun `派发前落盘且明确拒绝后重建仓储仍按原创建号确认权限`() = runTest {
        val repo = repository()
        try {
            repo.metadata.rememberPermission(standardPermissionState())
            repo.metadata.selectDraftPermission("workspace-write")
            repo.captureDraftCreationSettings("first")
            val attempt = repo.reserveDraftCreation(stillOwnsDraft = { false })
            reject = true
            assertFailsWith<RemoteRpcException> {
                attempt.createConversation(scope, "first") {
                    assertEquals("workspace-write", journal.entries["creation:first"]?.permission)
                    repo.metadata.enterDraft(discardPrevious = true)
                }
            }
            assertNull(repo.metadata.draftPermission?.currentPreset)
        } finally {
            repo.close()
        }
        reject = false
        val restored = repository()
        try {
            val id = restored.createIsolatedConversation(scope, "first").id.value
            assertNull(journal.entries["creation:first"])
            assertEquals("workspace-write", journal.entries[id]?.permission)
            restored.submitMessage(id, OutgoingMessage(ClientMessageId("retry"), "retry"))
            runCurrent()
            assertEquals(listOf("workspace-write"), confirmed)
            assertEquals(1, base.prompts.size)
        } finally {
            restored.close()
        }
    }

    private class Journal : RemoteDraftSettings.Storage {
        var entries = emptyMap<String, RemoteDraftSettings.Selection>()
        var failNext = false
        override suspend fun load() = entries
        override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) {
            if (failNext) {
                failNext = false
                throw IOException()
            }
            entries = records
        }
    }
}
