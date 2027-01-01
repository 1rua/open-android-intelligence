package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionModelOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteDraftCreationTest : RemoteRepositoryFixture() {
    private val workspace = RemoteWorkspace(AgentEndpoint(key("work"), "work"), "/work")

    private val model = RemoteModelSelection(ModelKey("chosen", "hermes"))
    private val permission = SessionPermissionState("old", listOf(PermissionPresetOption("safe", "safe")), supported = true)

    @Test fun `点击发送冻结模型和只读权限且下一份草稿不能继承迟到附件的预选`() = runTest {
        val host = DraftHost()
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null })
        try {
            repo.metadata.rememberPermission(host.options)
            repo.metadata.rememberModels(RemoteModelCatalog(listOf(SessionModelOption(model.key, "chosen")), emptyMap()))
            repo.metadata.selectDraftPermission("read-only")
            repo.metadata.selectDraftModel(model)
            repo.captureDraftCreationSettings("cc_a")
            assertNull(repo.metadata.draftPermission?.currentPreset)
            assertNull(repo.metadata.draftModels?.selected)
            repo.metadata.enterDraft(discardPrevious = false)
            val second = repo.createConversation(scope, "cc_b").id.value
            repo.submitMessage(second, OutgoingMessage(ClientMessageId("b"), "b"))
            runCurrent()
            assertEquals(listOf("new-1:prompt"), host.calls)
            repo.metadata.selectDraftPermission("danger-full-access")
            val first = repo.createIsolatedConversation(scope, "cc_a").id.value
            repo.submitMessage(first, OutgoingMessage(ClientMessageId("a"), "a"))
            runCurrent()
            assertEquals(listOf("new-1:prompt", "new-2:chosen", "new-2:read-only", "new-2:prompt"), host.calls)
            assertEquals("danger-full-access", repo.metadata.draftPermission?.currentPreset)
        } finally {
            repo.close()
        }
    }

    @Test fun `当前草稿正在创建时独立创建仍能完成且不释放当前草稿锁`() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val host = object : RemoteSessionCarrier by RepositoryTestCarrier(workspace) {
            override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
                if (!started.complete(Unit)) return RemoteSessionRow("isolated", "", 0, 0)
                release.await()
                return RemoteSessionRow("active", "", 0, 0)
            }
        }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null })
        try {
            val active = async { repo.createConversation(scope, "active-request") }
            started.await()
            val isolated = repo.createIsolatedConversation(scope, "old-request")
            assertEquals(RemoteLocalIds.encode("isolated"), isolated.id.value)
            assertTrue(repo.metadata.creatingDraft)
            release.complete(Unit)
            assertEquals(RemoteLocalIds.encode("active"), active.await().id.value)
            assertFalse(repo.metadata.creatingDraft)
        } finally {
            release.complete(Unit)
            repo.close()
        }
    }

    @Test fun `独立创建及首发不读取或消费当前草稿的模型和权限`() = runTest {
        val host = DraftHost()
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null })
        try {
            repo.metadata.rememberPermission(host.options)
            repo.metadata.rememberModels(RemoteModelCatalog(listOf(SessionModelOption(model.key, "chosen")), emptyMap()))
            repo.metadata.selectDraftPermission("danger-full-access")
            repo.metadata.selectDraftModel(model)
            val old = repo.createIsolatedConversation(scope, "old").id.value
            repo.submitMessage(old, OutgoingMessage(ClientMessageId("old"), "old"))
            runCurrent()
            assertEquals(listOf("new-1:prompt"), host.calls)
            assertEquals("danger-full-access", repo.metadata.draftPermission?.currentPreset)
            assertEquals(model, repo.metadata.draftModels?.selected)
            val active = repo.createConversation(scope, "active").id.value
            repo.submitMessage(active, OutgoingMessage(ClientMessageId("active"), "active"))
            runCurrent()
            assertEquals(listOf("new-1:prompt", "new-2:chosen", "new-2:danger-full-access", "new-2:prompt"), host.calls)
        } finally {
            repo.close()
        }
    }

    @Test fun `原稿连续两次未派发后独立重试只恢复原限制并在成功后消费创建号`() = runTest {
        val host = DraftHost(timeouts = 2)
        val storage = DraftJournal()
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null },
            draftSettings = RemoteDraftSettings(storage))
        try {
            repo.metadata.rememberPermission(host.options)
            repo.metadata.selectDraftPermission("read-only")
            repo.captureDraftCreationSettings("old")
            assertFailsWith<RemoteRpcException> { repo.createConversation(scope, "old") }
            repo.metadata.enterDraft(discardPrevious = true)
            repo.metadata.selectDraftPermission("danger-full-access")
            assertFailsWith<RemoteRpcException> { repo.createIsolatedConversation(scope, "old") }
            assertEquals("read-only", storage.saved["creation:old"]?.permission)
            val old = repo.createIsolatedConversation(scope, "old").id.value
            assertNull(storage.saved["creation:old"])
            assertEquals("read-only", storage.saved[old]?.permission)
            repo.submitMessage(old, OutgoingMessage(ClientMessageId("old"), "old"))
            runCurrent()
            assertEquals(listOf("new-3:read-only", "new-3:prompt"), host.calls)
            assertTrue(storage.saved.isEmpty())
            assertEquals("danger-full-access", repo.metadata.draftPermission?.currentPreset)
        } finally {
            repo.close()
        }
    }

    @Test fun `创建派发后协程被取消仍持久化原稿限制并保留取消信号`() = runTest {
        val started = CompletableDeferred<Unit>()
        val host = object : RemoteSessionCarrier by RepositoryTestCarrier(workspace) {
            override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val storage = DraftJournal()
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null },
            draftSettings = RemoteDraftSettings(storage))
        try {
            repo.metadata.rememberPermission(permission)
            repo.metadata.selectDraftPermission("safe")
            val creating = async { repo.createConversation(scope, "old") }
            started.await()
            creating.cancelAndJoin()
            assertFailsWith<CancellationException> { creating.await() }
            assertEquals("safe", storage.saved["creation:old"]?.permission)
            assertFalse(repo.metadata.creatingDraft)
        } finally {
            repo.close()
        }
    }

    @Test fun `派发后取消遇到持久化故障仍保留取消信号和写入失败原因`() = runTest {
        val host = object : RemoteSessionCarrier by RepositoryTestCarrier(workspace) {
            override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow = throw CancellationException()
        }
        val storage = object : RemoteDraftSettings.Storage {
            override suspend fun load() = emptyMap<String, RemoteDraftSettings.Selection>()
            override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) = throw java.io.IOException()
        }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null },
            draftSettings = RemoteDraftSettings(storage))
        try {
            repo.metadata.rememberPermission(permission)
            repo.metadata.selectDraftPermission("safe")
            val cancelled = assertFailsWith<CancellationException> { repo.createConversation(scope, "old") }
            assertEquals("LOCAL_SAVE_FAILED", cancelled.suppressed.single().message)
            assertFalse(repo.metadata.creatingDraft)
        } finally {
            repo.close()
        }
    }

    private class DraftJournal : RemoteDraftSettings.Storage {
        var saved = emptyMap<String, RemoteDraftSettings.Selection>()
        override suspend fun load() = saved
        override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) {
            // 模拟实际加密写入切换线程前的取消检查。
            currentCoroutineContext().ensureActive()
            saved = records
        }
    }

    private inner class DraftHost(
        private val timeouts: Int = 0, base: RepositoryTestCarrier = RepositoryTestCarrier(workspace),
    ) : RemoteSessionCarrier by base {
        val options = permission.copy(options = listOf("read-only", "danger-full-access").map { PermissionPresetOption(it, it) })
        val calls = mutableListOf<String>()
        private var attempts = 0

        init {
            base.promptResult = {
                calls += "${base.prompts.last().first}:prompt"
                obj("accepted" to true)
            }
        }

        override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
            if (++attempts <= timeouts) throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.NOT_SENT)
            return RemoteSessionRow("new-$attempts", "", 0, 0)
        }

        override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection {
            calls += "$sessionId:${selection.key.modelId}"
            return selection
        }

        override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState {
            calls += "$sessionId:$preset"
            return options.copy(currentPreset = preset)
        }
    }

    @Test fun `宿主返回会话后保存失败或被取消都不能把已消耗权限恢复给下一次创建`() = runTest {
        for (cancel in listOf(false, true)) {
            val storage = object : RemoteDraftSettings.Storage {
                override suspend fun load() = emptyMap<String, RemoteDraftSettings.Selection>()
                override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) {
                    if (cancel) throw CancellationException()
                    throw java.io.IOException()
                }
            }
            val repo = RemoteConversationRepository(RepositoryTestCarrier(workspace), workspace, backgroundScope,
                { null }, draftSettings = RemoteDraftSettings(storage))
            try {
                repo.metadata.rememberPermission(permission)
                repo.metadata.selectDraftPermission("safe")
                if (cancel) {
                    assertFailsWith<CancellationException> { repo.createConversation(scope, "first") }
                } else {
                    val failure = assertFailsWith<RemoteSessionException> { repo.createConversation(scope, "first") }
                    assertEquals("LOCAL_SAVE_FAILED", failure.code)
                }
                assertNull(repo.metadata.draftPermission?.currentPreset)
                repo.createConversation(scope, "second")
            } finally {
                repo.close()
            }
        }
    }

    @Test fun `创建派发前取消或明确拒绝才恢复预选而结果未知不得复用`() = runTest {
        var outcome = RemoteDeliveryOutcome.REJECTED
        val host = object : RemoteSessionCarrier by RepositoryTestCarrier(workspace) {
            override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow =
                throw RemoteRpcException("CREATE_FAILED", outcome)
        }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null })
        try {
            repo.metadata.rememberPermission(permission)
            repo.metadata.selectDraftPermission("safe")
            assertFailsWith<CancellationException> {
                repo.reserveDraftCreation().createConversation(scope, "local") { throw CancellationException() }
            }
            assertEquals("safe", repo.metadata.draftPermission?.currentPreset)
            assertFailsWith<RemoteRpcException> { repo.createConversation(scope, "rejected") }
            assertEquals("safe", repo.metadata.draftPermission?.currentPreset)
            outcome = RemoteDeliveryOutcome.UNKNOWN
            assertFailsWith<RemoteRpcException> { repo.createConversation(scope, "unknown") }
            assertNull(repo.metadata.draftPermission?.currentPreset)
        } finally {
            repo.close()
        }
    }

    @Test fun `未知创建跨仓储恢复保留原限制且不影响另一份新草稿`() = runTest {
        var saved = emptyMap<String, RemoteDraftSettings.Selection>()
        val storage = object : RemoteDraftSettings.Storage {
            override suspend fun load() = saved
            override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) { saved = records }
        }
        val base = RepositoryTestCarrier(workspace)
        val writes = mutableListOf<String>()
        var attempts = 0
        val host = object : RemoteSessionCarrier by base {
            override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
                if (++attempts == 1) throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
                return RemoteSessionRow("created-$attempts", "", 0, 0)
            }
            override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState {
                writes += "$sessionId:$preset"
                return permission.copy(currentPreset = preset)
            }
        }
        fun open() = RemoteConversationRepository(host, workspace, backgroundScope, { null }, draftSettings = RemoteDraftSettings(storage))
        val original = open()
        try {
            original.metadata.rememberPermission(permission)
            original.metadata.selectDraftPermission("safe")
            assertFailsWith<RemoteRpcException> { original.createConversation(scope, "original") }
        } finally {
            original.close()
        }
        val afterRestart = open()
        try {
            val id = afterRestart.createConversation(scope, "another").id.value
            afterRestart.submitMessage(id, OutgoingMessage(ClientMessageId("another"), "send"))
            runCurrent()
            val failure = assertFailsWith<RemoteSessionException> { afterRestart.createConversation(scope, "original") }
            assertEquals(RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
            assertTrue(writes.isEmpty())
            assertEquals(listOf("created-2"), base.prompts.map { it.first })
            assertEquals("safe", saved["creation:original"]?.permission)
        } finally {
            afterRestart.close()
        }
    }

    @Test fun `权限未确认时阻止首发且只重试尚未确认的选项`() = runTest {
        val base = RepositoryTestCarrier(workspace)
        var selections = 0
        var changes = 0
        val host = object : RemoteSessionCarrier by base {
            override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection {
                selections++
                return selection
            }

            override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState {
                changes++
                if (changes == 1) throw RemoteRpcException("MODE_REJECTED")
                return permission.copy(currentPreset = preset)
            }
        }
        val failures = mutableListOf<VerifiedConversationEvent.PendingDeliveryUpdated>()
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null }, onEvent = { _, event ->
            if (event is VerifiedConversationEvent.PendingDeliveryUpdated && event.delivery.state == PendingDeliveryState.FAILED) {
                failures += event
            }
        })
        try {
            repo.metadata.rememberPermission(permission)
            repo.metadata.selectDraftPermission("safe")
            repo.metadata.selectDraftModel(model)
            val id = repo.createConversation(scope, "client").id.value
            val first = OutgoingMessage(ClientMessageId("first"), "first")
            repo.submitMessage(id, first)
            runCurrent()
            val failure = failures.single().delivery
            assertEquals("REMOTE_SUBMISSION_NOT_SENT", failure.errorCode)
            assertEquals("MODE_REJECTED", failure.failure?.code)
            assertTrue(base.prompts.isEmpty())
            repo.submitMessage(id, first)
            runCurrent()
            assertEquals(1, selections)
            assertEquals(2, changes)
            assertEquals(1, base.prompts.size)
        } finally {
            repo.close()
        }
    }

    @Test fun `缓存隔离工作区主体主机和连接代次且退出后迟到快照不能污染新目录`() = runTest {
        val cache = WorkspaceMetadataCache()
        val base = RepositoryTestCarrier(workspace)
        val host = object : RemoteSessionCarrier by base {
            override suspend fun models(sessionId: String) =
                RemoteModelCatalog(listOf(SessionModelOption(model.key, "model")), emptyMap(), model)
        }
        val key = workspace.endpoint.key
        val scope = host.channel.scope
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local }, metadataCache = cache)
        try {
            val models = repo.modelCatalog(local)
            repo.metadata.rememberPermission(permission.copy(busy = true, error = "old-error"))
            repo.metadata.rememberPermission(SessionPermissionState())
            repo.metadata.rememberPermission(SessionPermissionState(supported = true))
            assertEquals(permission.copy(currentPreset = null, followBackendDefault = true), repo.metadata.draftPermission)
            assertEquals(models.copy(selected = null), cache.bind(key, scope).draftModels)
            assertNull(cache.bind(key.copy(workspaceId = "other"), scope).draftModels)
            assertNull(cache.bind(key.copy(accountId = "other"), scope.copy(accountId = "other")).draftPermission)
            assertNull(cache.bind(key.copy(hostId = "other"), scope.copy(hostDeviceId = "other")).draftModels)
            assertNull(cache.bind(key.copy(backendId = key("work", "codex").backendId), scope).draftModels)
            val next = cache.bind(key, scope.copy(generation = 2))
            assertNull(next.draftPermission)
            cache.clear()
            next.rememberPermission(permission)
            assertNull(cache.bind(key, scope.copy(generation = 2)).draftPermission)
        } finally {
            repo.close()
        }
    }

    @Test fun `助理不消耗工作台预选且附件读取失败后同身份重连仍先应用预选`() = runTest {
        val base = RepositoryTestCarrier(workspace)
        val writes = mutableListOf<String>()
        var created = 0
        val host = object : RemoteSessionCarrier by base {
            override suspend fun create(workspace: RemoteWorkspace) = RemoteSessionRow("new-" + ++created, "", 0, 0)
            override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState {
                writes += sessionId
                return permission.copy(currentPreset = preset)
            }
        }
        val pending = RemoteDraftSettings()
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null }, draftSettings = pending)
        val message = OutgoingMessage(ClientMessageId("first"), "first", listOf("file"))
        val id = try {
            repo.metadata.rememberPermission(permission)
            repo.metadata.selectDraftPermission("safe")
            val assistant = repo.openSurface { null }
            assistant.createConversation(scope, "assistant")
            assistant.close()
            assertEquals("safe", repo.metadata.draftPermission?.currentPreset)
            val target = repo.createConversation(scope, "main").id.value
            kotlin.test.assertFailsWith<RemoteSessionException> { repo.submitMessage(target, message) }
            assertTrue(writes.isEmpty())
            assertNull(repo.metadata.draftPermission?.currentPreset)
            target
        } finally {
            repo.close()
        }
        val next = RemoteConversationRepository(host, workspace, backgroundScope, { null },
            attachmentContent = { _, _ -> listOf(obj("type" to "text", "text" to "file")) }, draftSettings = pending)
        try {
            next.submitMessage(id, message)
            runCurrent()
            assertEquals(listOf("new-2"), writes)
            assertEquals("new-2", base.prompts.single().first)
        } finally {
            next.close()
        }
    }

    @Test fun `无法读取待确认预选时手动改选返回可展示失败且不得写远端`() = runTest {
        val storage = object : RemoteDraftSettings.Storage {
            override suspend fun load(): Map<String, RemoteDraftSettings.Selection> = throw java.io.IOException()
            override suspend fun save(records: Map<String, RemoteDraftSettings.Selection>) = error("不应覆盖不可读的记录")
        }
        val base = RepositoryTestCarrier(workspace)
        val host = object : RemoteSessionCarrier by base {
            override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState =
                error("不应改写远端权限")
        }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local },
            draftSettings = RemoteDraftSettings(storage))
        try {
            val failure = kotlin.test.assertFailsWith<RemoteSessionException> { repo.selectPermissionPreset(local, "safe") }
            assertEquals("LOCAL_SAVE_FAILED", failure.code)
            assertTrue(failure.cause is java.io.IOException)
        } finally {
            repo.close()
        }
    }

    @Test fun `全新会话仅首次首屏免读空历史且保持订阅与手动重试`() = runTest {
        val host = RepositoryTestCarrier(workspace)
        var histories = 0
        host.historyRead = { histories++; RemoteHistoryPage(emptyList()) }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null })
        try {
            val id = repo.createConversation(scope, "client").id.value
            assertTrue(repo.readRecentHistory(id).messages.isEmpty())
            runCurrent()
            assertEquals(0, histories)
            assertEquals(1, host.frames.subscriptionCount.value)
            repo.timeline(id, PageRequest())
            assertEquals(1, histories)
        } finally {
            repo.close()
        }
    }

    @Test fun `新建后直接首发的会话再次进入必须读取远端历史`() = runTest {
        val host = RepositoryTestCarrier(workspace)
        var histories = 0
        host.historyRead = { histories++; RemoteHistoryPage(emptyList()) }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { null })
        try {
            val id = repo.createConversation(scope, "client").id.value
            repo.submitMessage(id, OutgoingMessage(ClientMessageId("first"), "first"))
            runCurrent()
            repo.timeline(id, PageRequest())
            assertEquals(1, histories)
        } finally {
            repo.close()
        }
    }
}
