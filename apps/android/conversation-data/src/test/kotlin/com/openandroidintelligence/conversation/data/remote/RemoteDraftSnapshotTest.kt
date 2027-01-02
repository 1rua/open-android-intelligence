package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteDraftSnapshotTest : RemoteRepositoryFixture() {
    private val workspace = RemoteWorkspace(AgentEndpoint(key("work"), "work"), "/work")
    private val journal = Journal()
    private val base = RepositoryTestCarrier(workspace)
    private val confirmed = mutableListOf<String>()
    private var creations = 0
    private val announcements = MutableSharedFlow<RemoteCommandAnnouncement>()
    private var beforeReceipt: suspend (String) -> Unit = {}
    private var reject = false
    private val host = object : RemoteSessionCarrier by base {
        override val requiresSessionForDraftOptions = true
        override fun commandAnnouncements(workspace: RemoteWorkspace) = announcements
        override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
            if (reject) throw RemoteRpcException("CREATE_REJECTED", RemoteDeliveryOutcome.REJECTED)
            val id = "new-${++creations}"
            val catalog = RemoteCommandCatalog.decode(obj("commands" to listOf(obj("name" to "early"))))
            announcements.emit(RemoteCommandAnnouncement(id, catalog))
            beforeReceipt(id)
            return RemoteSessionRow(id, "", 0, 0)
        }
        override suspend fun selectPermissionPreset(sessionId: String, preset: String) =
            testPermissionCatalog().copy(currentPreset = preset).also { confirmed += preset }
    }

    private fun TestScope.repository(settings: RemoteDraftSettings = RemoteDraftSettings(journal)) =
        RemoteConversationRepository(host, workspace, backgroundScope, { null }, draftSettings = settings)

    @Test fun `宿主已建会话而回执仍在路上时重启不得替同一草稿再建会话`() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = repository()
        beforeReceipt = { started.complete(Unit); release.await() }
        try {
            first.prepareNewDraft()
            started.await()
            val save = requireNotNull(first.captureDraftCreationSettings("first"))
            val writing = async { save() }
            runCurrent()
            assertEquals(true, journal.entries["creation:first"]?.preparedOutcomeUnknown)
            val restored = repository()
            try {
                val error = assertFailsWith<RemoteSessionException> { restored.createIsolatedConversation(scope, "first") }
                assertEquals(RemoteDeliveryOutcome.UNKNOWN, error.deliveryOutcome)
                assertEquals(1, creations)
            } finally {
                restored.close()
            }
            release.complete(Unit)
            writing.await()
            assertEquals("new-1", journal.entries["creation:first"]?.preparedSession?.id)
            assertEquals(false, journal.entries["creation:first"]?.preparedOutcomeUnknown)
        } finally {
            release.complete(Unit)
            first.close()
        }
    }

    @Test fun `提前创建后保存首发检查点并重开仓储仍复用同一会话`() = runTest {
        val first = repository()
        try {
            first.prepareNewDraft()
            first.prewarmDraftModels()
            assertEquals(1, creations)
            requireNotNull(first.captureDraftCreationSettings("first")).invoke()
            // 仓储已交付会话，但工作台还没持久保存首条发送记录时，进程也可能退出。
            assertEquals(RemoteLocalIds.encode("new-1"), first.createConversation(scope, "first").id.value)
        } finally {
            first.close()
        }
        val restored = repository()
        try {
            val id = restored.createIsolatedConversation(scope, "first").id.value
            assertEquals(RemoteLocalIds.encode("new-1"), id)
            restored.submitMessage(id, OutgoingMessage(ClientMessageId("initial"), "首次消息"))
            runCurrent()
            assertEquals(1, creations)
            assertEquals("new-1", base.prompts.single().first)
            assertNull(journal.entries["creation:first"])
        } finally {
            restored.close()
        }
    }

    @Test fun `首发先于异步检查点接管也会保存已经确认的会话`() = runTest {
        val first = repository()
        try {
            first.prepareNewDraft()
            first.prewarmDraftModels()
            first.captureDraftCreationSettings("first")
            val attempt = first.reserveDraftCreation()
            assertFailsWith<IOException> {
                attempt.createConversation(scope, "first") {
                    assertEquals("new-1", journal.entries["creation:first"]?.preparedSession?.id)
                    throw IOException("模拟检查点中断")
                }
            }
        } finally {
            first.close()
        }
        val restored = repository()
        try {
            assertEquals(RemoteLocalIds.encode("new-1"), restored.createIsolatedConversation(scope, "first").id.value)
            assertEquals(1, creations)
        } finally {
            restored.close()
        }
    }

    @Test fun `提前创建结果未知且应用重开时不得替原首发另建会话`() = runTest {
        val first = repository()
        try {
            beforeReceipt = { throw RemoteRpcException("RESPONSE_LOST", RemoteDeliveryOutcome.UNKNOWN) }
            first.prepareNewDraft()
            assertEquals("RESPONSE_LOST", (first.draftCreationFailure() as RemoteRpcException).code)
            requireNotNull(first.captureDraftCreationSettings("first")).invoke()
        } finally {
            first.close()
        }
        beforeReceipt = {}
        val restored = repository()
        try {
            val failure = assertFailsWith<RemoteSessionException> { restored.createIsolatedConversation(scope, "first") }
            assertEquals(RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
            assertEquals(1, creations)
            assertTrue(base.prompts.isEmpty())
        } finally {
            restored.close()
        }
    }

    @Test fun `电脑报告创建超时即使封装为远端拒绝也不得再次创建`() = runTest {
        val first = repository()
        try {
            first.metadata.rememberPermission(testPermissionCatalog())
            first.captureDraftCreationSettings("timeout")
            beforeReceipt = {
                throw RemoteRpcException("CODEX_REQUEST_TIMEOUT", RemoteDeliveryOutcome.REJECTED, RemoteRpcFailureOrigin.REMOTE)
            }
            assertFailsWith<RemoteRpcException> { first.createConversation(scope, "timeout") }
        } finally {
            first.close()
        }
        beforeReceipt = {}
        val restored = repository()
        try {
            val failure = assertFailsWith<RemoteSessionException> { restored.createIsolatedConversation(scope, "timeout") }
            assertEquals(RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
            assertEquals(1, creations)
        } finally {
            restored.close()
        }
    }

    @Test fun `只读草稿首发创建回执丢失时不能以相同创建号再次建会话`() = runTest {
        val first = repository()
        try {
            first.metadata.rememberPermission(testPermissionCatalog())
            first.metadata.selectDraftPermission("workspace-write")
            first.captureDraftCreationSettings("first")
            beforeReceipt = { throw RemoteRpcException("RESPONSE_LOST", RemoteDeliveryOutcome.UNKNOWN) }
            assertFailsWith<RemoteRpcException> { first.createConversation(scope, "first") }
        } finally {
            first.close()
        }
        beforeReceipt = {}
        val restored = repository()
        try {
            val failure = assertFailsWith<RemoteSessionException> { restored.createIsolatedConversation(scope, "first") }
            assertEquals(RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
            assertEquals(1, creations)
            assertTrue(base.prompts.isEmpty())
        } finally {
            restored.close()
        }
    }

    @Test fun `改选写盘失败后再次降低权限不得发送此前未保存的高权限`() = runTest {
        val repo = repository()
        try {
            repo.metadata.rememberPermission(testPermissionCatalog())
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
            repo.metadata.rememberPermission(testPermissionCatalog())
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
            repo.metadata.rememberPermission(testPermissionCatalog())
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
            repo.metadata.rememberPermission(testPermissionCatalog())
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
            repo.metadata.rememberPermission(testPermissionCatalog())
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

    @Test fun `同页创建已确认后保存失败离页重试仍向原会话首发`() = runTest {
        verifyConfirmedRetry(isolated = false)
    }

    @Test fun `离页创建清理旧记录失败后同号重试不重复建会话`() = runTest {
        verifyConfirmedRetry(isolated = true)
    }

    @Test fun `空白页取回原稿并再次点击发送不能借用该页的高权限`() = runTest {
        verifyConfirmedRetry(isolated = false, recapture = true)
    }

    private suspend fun TestScope.verifyConfirmedRetry(isolated: Boolean, recapture: Boolean = false) {
        val repo = repository()
        try {
            repo.metadata.rememberPermission(testPermissionCatalog())
            repo.metadata.selectDraftPermission("workspace-write")
            repo.captureDraftCreationSettings("first")
            val original = RemoteLocalIds.encode("new-1")
            journal.reject = { keys -> original in keys && (!isolated || "creation:first" !in keys) }
            val failure = assertFailsWith<RemoteSessionException> {
                if (isolated) repo.createIsolatedConversation(scope, "first") else repo.createConversation(scope, "first")
            }
            assertEquals("LOCAL_SAVE_FAILED", failure.code)
            assertEquals(0, base.prompts.size)
            assertEquals(setOf("creation:first"), journal.entries.keys)
            val blocked = assertFailsWith<RemoteSessionException> { repo.selectPermissionPreset(original, "danger-full-access") }
            assertEquals("LOCAL_SAVE_FAILED", blocked.code)
            assertEquals(emptyList<String>(), confirmed)
            repo.metadata.enterDraft(discardPrevious = true)
            repo.metadata.selectDraftPermission("danger-full-access")
            if (recapture) repo.captureDraftCreationSettings("first")
            journal.reject = { false }
            val id = if (isolated) repo.createIsolatedConversation(scope, "first").id.value
                else repo.createConversation(scope, "first").id.value
            assertEquals(1, creations)
            assertEquals(original, id)
            assertEquals(setOf(original), journal.entries.keys)
            assertEquals("/early", repo.commandCatalog.get("work", "zh-CN", id).commands.single().command)
            repo.submitMessage(id, OutgoingMessage(ClientMessageId("retry"), "retry"))
            runCurrent()
            assertEquals(listOf("workspace-write"), confirmed)
            assertEquals("new-1", base.prompts.single().first)
            assertEquals("danger-full-access", repo.metadata.draftPermission?.currentPreset)
        } finally {
            repo.close()
        }
    }

    @Test fun `绑定失败后在原页降低权限再点发送仍然生效`() = runTest {
        val repo = repository()
        try {
            repo.metadata.rememberPermission(testPermissionCatalog())
            repo.metadata.selectDraftPermission("danger-full-access")
            repo.captureDraftCreationSettings("first")
            journal.reject = { RemoteLocalIds.encode("new-1") in it }
            assertFailsWith<RemoteSessionException> { repo.createConversation(scope, "first") }
            assertEquals("danger-full-access", repo.metadata.draftPermission?.currentPreset)
            repo.metadata.selectDraftPermission("workspace-write")
            repo.captureDraftCreationSettings("first")
            journal.reject = { false }
            val id = repo.createConversation(scope, "first").id.value
            repo.submitMessage(id, OutgoingMessage(ClientMessageId("retry"), "retry"))
            runCurrent()
            assertEquals(1, creations)
            assertEquals(listOf("workspace-write"), confirmed)
        } finally {
            repo.close()
        }
    }

    @Test fun `等待另一份记录落盘时收到创建回执也不能越过未绑定的预选`() = runTest {
        val repo = repository()
        val receipt = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val id = RemoteLocalIds.encode("new-1")
        try {
            repo.metadata.rememberPermission(testPermissionCatalog())
            repo.metadata.selectDraftPermission("workspace-write")
            repo.captureDraftCreationSettings("first")
            beforeReceipt = { if (it == "new-1") receipt.await() }
            journal.reject = { id in it }
            val first = async { assertFailsWith<RemoteSessionException> { repo.createIsolatedConversation(scope, "first") } }
            runCurrent()
            val writing = CompletableDeferred<Unit>()
            journal.beforeSave = {
                writing.complete(Unit)
                release.await()
            }
            repo.metadata.selectDraftPermission("danger-full-access")
            repo.captureDraftCreationSettings("second")
            val second = async { repo.createIsolatedConversation(scope, "second") }
            runCurrent()
            assertTrue(writing.isCompleted)
            // 此时真实会话可被目录发现。改选先排队，随后创建回执才到达。
            val change = async { assertFailsWith<RemoteSessionException> { repo.selectPermissionPreset(id, "danger-full-access") } }
            runCurrent()
            assertFalse(change.isCompleted)
            receipt.complete(Unit)
            runCurrent()
            release.complete(Unit)
            assertEquals("LOCAL_SAVE_FAILED", change.await().code)
            assertEquals("LOCAL_SAVE_FAILED", first.await().code)
            assertEquals(RemoteLocalIds.encode("new-2"), second.await().id.value)
            assertEquals(emptyList<String>(), confirmed)
        } finally {
            receipt.complete(Unit)
            release.complete(Unit)
            repo.close()
        }
    }

    @Test fun `写盘期间同号重复请求不得重建且换连接后仍能交付原会话`() = runTest {
        val settings = RemoteDraftSettings(journal)
        val first = repository(settings)
        val release = CompletableDeferred<Unit>()
        try {
            first.metadata.rememberPermission(testPermissionCatalog())
            first.metadata.selectDraftPermission("workspace-write")
            first.captureDraftCreationSettings("attempt")
            journal.beforeSave = { if (creations > 0) release.await() }
            val request = async {
                assertFailsWith<IllegalStateException> { first.createConversation(scope, "attempt") }
            }
            runCurrent()
            assertEquals(1, creations)
            val duplicate = assertFailsWith<IllegalStateException> { first.createIsolatedConversation(scope, "attempt") }
            assertEquals("REMOTE_CREATION_IN_PROGRESS", duplicate.message)
            first.close()
            release.complete(Unit)
            assertEquals("REMOTE_CONNECTION_REPLACED", request.await().message)
        } finally {
            release.complete(Unit)
            first.close()
        }
        val second = repository(settings)
        try {
            val id = second.createIsolatedConversation(scope, "attempt").id.value
            assertEquals(1, creations)
            second.submitMessage(id, OutgoingMessage(ClientMessageId("retry"), "retry"))
            runCurrent()
            assertEquals("new-1", base.prompts.single().first)
            assertEquals(listOf("workspace-write"), confirmed)
        } finally {
            second.close()
        }
    }

    private class Journal : RemoteDraftSettings.Storage {
        var beforeSave: suspend () -> Unit = {}
        var reject: (Set<String>) -> Boolean = { false }
        var entries = emptyMap<String, RemoteDraftSettings.Selection>()
        var failNext = false
        override suspend fun load() = entries
        override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) {
            beforeSave()
            if (failNext || reject(records.keys)) {
                failNext = false
                throw IOException()
            }
            entries = records
        }
    }
}

// 角色由测试宿主主动声明，便于核对草稿冻结、保存和重试顺序。
internal fun testPermissionCatalog() = com.openandroidintelligence.conversation.remote.SessionPermissionState(
    options = listOf("workspace-write", "danger-full-access").map {
        com.openandroidintelligence.conversation.remote.PermissionPresetOption(it, it)
    },
    supported = true,
)
