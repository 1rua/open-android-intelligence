package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexModelSelectionTest {
    @Test fun `草稿展示宿主明确新会话默认值但首发不把默认作为预选写回`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        try {
            val scope = ConversationScope("profile", "endpoint", "account", "install")
            repo.listConversations(scope, PageRequest())
            repo.prepareNewDraft()
            repo.prewarmDraftModels()
            assertEquals(RemoteModelSelection(key(MODEL_B), "high"), repo.metadata.draftModels?.selected)
            assertEquals(emptyList<JsonValue>(), channel.paramsFor("thread/start"))
            val id = repo.createConversation(scope, "new-draft").id.value
            assertEquals(1, channel.paramsFor("thread/start").size)
            val params = send(repo, channel, id)
            assertNull(params.at("model"))
            assertNull(params.at("effort"))
        } finally {
            repo.close()
        }
    }

    @Test fun `切换后目录沿用会话选择且回合发送原生模型名与显式强度`() = runTest {
        for ((resume, effort) in listOf(
            obj("thread" to obj("id" to THREAD)) to null,
            obj("thread" to obj("id" to THREAD), "model" to MODEL_A) to "high",
        )) {
            val channel = Channel(resumeResult = resume)
            val repo = repository(channel)
            try {
                assertEquals(key(MODEL_A), repo.modelCatalog(LOCAL_THREAD).selected?.key)
                val selection = RemoteModelSelection(key(MODEL_B), effort)
                assertEquals(selection, repo.selectModel(LOCAL_THREAD, selection))
                assertEquals(selection, repo.modelCatalog(LOCAL_THREAD).selected)
                assertEquals(emptyList<JsonValue>(), channel.paramsFor("thread/resume"))

                val params = send(repo, channel)
                assertEquals(THREAD, params.text("threadId"))
                assertEquals(MODEL_B, params.text("model"))
                if (effort == null) assertNull(params.at("effort"))
                else assertEquals(effort, params.text("effort"))
                assertEquals(listOf(obj("threadId" to THREAD)), channel.paramsFor("thread/resume"))
            } finally {
                repo.close()
            }
        }
    }

    @Test fun `当前模型可仅切换强度且目录项缺少模型名时使用原生目录标识`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        try {
            assertEquals(listOf("medium", "high"), repo.modelCatalog(LOCAL_THREAD).efforts[key(MODEL_A)]?.map { it.displayName })
            val selection = RemoteModelSelection(key(MODEL_A), "high")
            assertEquals(selection, repo.selectModel(LOCAL_THREAD, selection))
            assertEquals(selection, repo.modelCatalog(LOCAL_THREAD).selected)
            val params = send(repo, channel)
            assertEquals(MODEL_A, params.text("model"))
            assertEquals("high", params.text("effort"))
        } finally {
            repo.close()
        }
    }

    @Test fun `刷新确认模型下架后下一回合使用主机设置`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        try {
            repo.selectModel(LOCAL_THREAD, RemoteModelSelection(key(MODEL_B), "high"))
            channel.offersB = false
            assertEquals(key(MODEL_A), repo.modelCatalog(LOCAL_THREAD).selected?.key)
            val params = send(repo, channel)
            assertNull(params.at("model"))
            assertNull(params.at("effort"))
        } finally {
            repo.close()
        }
    }

    @Test fun `刷新确认强度下架后保留模型并在下一回合省略强度`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        try {
            repo.selectModel(LOCAL_THREAD, RemoteModelSelection(key(MODEL_B), "high"))
            channel.effortsForB = listOf("medium")

            val catalog = repo.modelCatalog(LOCAL_THREAD)
            assertEquals(listOf("medium"), catalog.efforts[key(MODEL_B)]?.map { it.id })
            assertEquals(RemoteModelSelection(key(MODEL_B)), catalog.selected)
            val params = send(repo, channel)
            assertEquals(MODEL_B, params.text("model"))
            assertNull(params.at("effort"))
        } finally {
            repo.close()
        }
    }

    @Test fun `同一连接的其他会话和新连接不继承选择`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        val otherThread = RemoteLocalIds.encode("thread:另一个会话")
        try {
            repo.selectModel(LOCAL_THREAD, RemoteModelSelection(key(MODEL_B), "high"))
            assertEquals(key(MODEL_A), repo.modelCatalog(otherThread).selected?.key)
            val params = send(repo, channel, otherThread)
            assertNull(params.at("model"))
            assertNull(params.at("effort"))
        } finally {
            repo.close()
        }
        val newChannel = Channel(generation = 2)
        val newRepo = repository(newChannel)
        try {
            assertEquals(key(MODEL_A), newRepo.modelCatalog(LOCAL_THREAD).selected?.key)
            val params = send(newRepo, newChannel)
            assertNull(params.at("model"))
            assertNull(params.at("effort"))
        } finally {
            newRepo.close()
        }
    }

    @Test fun `不可用的模型强度和未授权线程均不写入待发送选择`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        try {
            for (selection in listOf(
                RemoteModelSelection(key("unknown")),
                RemoteModelSelection(key(MODEL_B), "unknown"),
            )) {
                val error = runCatching { repo.selectModel(LOCAL_THREAD, selection) }.exceptionOrNull() as? RemoteSessionException
                assertEquals("REMOTE_MODEL_UNAVAILABLE", error?.code)
            }
            channel.beforeRead = { throw RemoteRpcException("WORKSPACE_ACCESS_DENIED") }
            val error = runCatching { repo.selectModel(LOCAL_THREAD, RemoteModelSelection(key(MODEL_B))) }
                .exceptionOrNull() as? RemoteRpcException
            assertEquals("WORKSPACE_ACCESS_DENIED", error?.code)
            channel.beforeRead = {}
            val params = send(repo, channel)
            assertNull(params.at("model"))
            assertNull(params.at("effort"))
        } finally {
            repo.close()
        }
    }

    @Test fun `旧目录缺少随后确认的模型时不会清除新选择`() = runTest {
        val channel = Channel().apply { offersB = false }
        val repo = repository(channel)
        val release = CompletableDeferred<Unit>()
        try {
            val initial = RemoteModelSelection(key(MODEL_A), "medium")
            repo.selectModel(LOCAL_THREAD, initial)
            channel.beforeRead = { release.await() }
            val refresh = async { repo.modelCatalog(LOCAL_THREAD) }
            runCurrent()
            channel.beforeRead = {}
            channel.offersB = true
            val replacement = RemoteModelSelection(key(MODEL_B), "high")
            repo.selectModel(LOCAL_THREAD, replacement)
            release.complete(Unit)
            refresh.await()

            assertEquals(replacement, repo.modelCatalog(LOCAL_THREAD).selected)
            val params = send(repo, channel)
            assertEquals(MODEL_B, params.text("model"))
            assertEquals("high", params.text("effort"))
        } finally {
            release.complete(Unit)
            repo.close()
        }
    }

    @Test fun `较早的下架快照先返回也不能清除较新刷新看到的模型`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        val releaseOlder = CompletableDeferred<Unit>()
        val releaseNewer = CompletableDeferred<Unit>()
        try {
            val selection = RemoteModelSelection(key(MODEL_B), "high")
            repo.selectModel(LOCAL_THREAD, selection)
            channel.offersB = false
            channel.beforeRead = { releaseOlder.await() }
            val olderRefresh = async { repo.modelCatalog(LOCAL_THREAD) }
            runCurrent()
            channel.offersB = true
            channel.beforeRead = { releaseNewer.await() }
            val newerRefresh = async { repo.modelCatalog(LOCAL_THREAD) }
            runCurrent()
            releaseOlder.complete(Unit)
            olderRefresh.await()
            releaseNewer.complete(Unit)
            assertEquals(selection, newerRefresh.await().selected)

            val params = send(repo, channel)
            assertEquals(MODEL_B, params.text("model"))
            assertEquals("high", params.text("effort"))
        } finally {
            releaseOlder.complete(Unit)
            releaseNewer.complete(Unit)
            repo.close()
        }
    }

    @Test fun `旧强度目录不能撤下后来点选且已确认的强度`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        val release = CompletableDeferred<Unit>()
        try {
            repo.selectModel(LOCAL_THREAD, RemoteModelSelection(key(MODEL_B), "medium"))
            channel.effortsForB = listOf("medium")
            channel.beforeRead = { release.await() }
            val refresh = async { repo.modelCatalog(LOCAL_THREAD) }
            runCurrent()

            channel.effortsForB = listOf("medium", "high")
            channel.beforeRead = {}
            val replacement = RemoteModelSelection(key(MODEL_B), "high")
            assertEquals(replacement, repo.selectModel(LOCAL_THREAD, replacement))
            release.complete(Unit)
            assertEquals(replacement, refresh.await().selected)

            val params = send(repo, channel)
            assertEquals(MODEL_B, params.text("model"))
            assertEquals("high", params.text("effort"))
        } finally {
            release.complete(Unit)
            repo.close()
        }
    }

    @Test fun `旧强度目录先返回时由较新刷新决定是否保留强度`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        val releaseOlder = CompletableDeferred<Unit>()
        val releaseNewer = CompletableDeferred<Unit>()
        try {
            val selection = RemoteModelSelection(key(MODEL_B), "high")
            repo.selectModel(LOCAL_THREAD, selection)
            channel.effortsForB = listOf("medium")
            channel.beforeRead = { releaseOlder.await() }
            val olderRefresh = async { repo.modelCatalog(LOCAL_THREAD) }
            runCurrent()

            channel.effortsForB = listOf("medium", "high")
            channel.beforeRead = { releaseNewer.await() }
            val newerRefresh = async { repo.modelCatalog(LOCAL_THREAD) }
            runCurrent()
            releaseOlder.complete(Unit)
            assertEquals(selection, olderRefresh.await().selected)
            releaseNewer.complete(Unit)
            assertEquals(selection, newerRefresh.await().selected)

            val params = send(repo, channel)
            assertEquals(MODEL_B, params.text("model"))
            assertEquals("high", params.text("effort"))
        } finally {
            releaseOlder.complete(Unit)
            releaseNewer.complete(Unit)
            repo.close()
        }
    }

    @Test fun `较新目录确认模型下架后旧点选不能写入待发送选择`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        val release = CompletableDeferred<Unit>()
        try {
            val initial = RemoteModelSelection(key(MODEL_A), "medium")
            repo.selectModel(LOCAL_THREAD, initial)
            channel.beforeRead = { release.await() }
            val pendingSelection = async {
                runCatching { repo.selectModel(LOCAL_THREAD, RemoteModelSelection(key(MODEL_B), "high")) }
                    .exceptionOrNull() as? RemoteSessionException
            }
            runCurrent()

            channel.offersB = false
            channel.beforeRead = {}
            val catalog = repo.modelCatalog(LOCAL_THREAD)
            assertEquals(listOf(key(MODEL_A)), catalog.models.map { it.key })
            assertEquals(initial, catalog.selected)
            release.complete(Unit)
            val rejected = pendingSelection.await()

            val params = send(repo, channel)
            assertEquals(MODEL_A, params.text("model"))
            assertEquals("medium", params.text("effort"))
            assertEquals("REMOTE_MODEL_UNAVAILABLE", rejected?.code)
        } finally {
            release.complete(Unit)
            repo.close()
        }
    }

    @Test fun `旧点选先返回时较新目录仍会撤销下架模型`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        val releaseSelection = CompletableDeferred<Unit>()
        val releaseCatalog = CompletableDeferred<Unit>()
        try {
            val selection = RemoteModelSelection(key(MODEL_B), "high")
            channel.beforeRead = { releaseSelection.await() }
            val olderSelection = async { repo.selectModel(LOCAL_THREAD, selection) }
            runCurrent()
            channel.offersB = false
            channel.beforeRead = { releaseCatalog.await() }
            val newerCatalog = async { repo.modelCatalog(LOCAL_THREAD) }
            runCurrent()
            releaseSelection.complete(Unit)
            assertEquals(selection, olderSelection.await())
            releaseCatalog.complete(Unit)
            assertEquals(key(MODEL_A), newerCatalog.await().selected?.key)

            val params = send(repo, channel)
            assertNull(params.at("model"))
            assertNull(params.at("effort"))
        } finally {
            releaseSelection.complete(Unit)
            releaseCatalog.complete(Unit)
            repo.close()
        }
    }

    @Test fun `较新目录仅撤回强度时两个回执顺序都保留已选模型`() = runTest {
        for (catalogFirst in listOf(false, true)) {
            val channel = Channel()
            val repo = repository(channel)
            val releaseSelection = CompletableDeferred<Unit>()
            val releaseCatalog = CompletableDeferred<Unit>()
            try {
                val selection = RemoteModelSelection(key(MODEL_B), "high")
                channel.beforeRead = { releaseSelection.await() }
                val pendingSelection = async { repo.selectModel(LOCAL_THREAD, selection) }
                runCurrent()
                channel.effortsForB = listOf("medium")
                channel.beforeRead = { releaseCatalog.await() }
                val pendingCatalog = async { repo.modelCatalog(LOCAL_THREAD) }
                runCurrent()
                if (catalogFirst) {
                    releaseCatalog.complete(Unit)
                    pendingCatalog.await()
                    releaseSelection.complete(Unit)
                    assertEquals(selection.copy(effortId = null), pendingSelection.await())
                } else {
                    releaseSelection.complete(Unit)
                    pendingSelection.await()
                    releaseCatalog.complete(Unit)
                    assertEquals(selection.copy(effortId = null), pendingCatalog.await().selected)
                }
                val params = send(repo, channel)
                assertEquals(MODEL_B, params.text("model"))
                assertNull(params.at("effort"))
            } finally {
                releaseSelection.complete(Unit)
                releaseCatalog.complete(Unit)
                repo.close()
            }
        }
    }

    @Test fun `旧点选等待线程校验时不会覆盖后来确认的选择`() = runTest {
        val channel = Channel()
        val repo = repository(channel)
        val release = CompletableDeferred<Unit>()
        try {
            channel.beforeRead = { release.await() }
            val previous = async { repo.selectModel(LOCAL_THREAD, RemoteModelSelection(key(MODEL_A), "high")) }
            runCurrent()
            channel.beforeRead = {}
            val replacement = RemoteModelSelection(key(MODEL_B), "medium")
            repo.selectModel(LOCAL_THREAD, replacement)
            release.complete(Unit)
            previous.await()

            assertEquals(replacement, repo.modelCatalog(LOCAL_THREAD).selected)
            val params = send(repo, channel)
            assertEquals(MODEL_B, params.text("model"))
            assertEquals("medium", params.text("effort"))
        } finally {
            release.complete(Unit)
            repo.close()
        }
    }

    private fun TestScope.repository(channel: Channel): RemoteConversationRepository {
        val endpoint = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin),
            channel.scope.accountId, channel.scope.hostDeviceId, BackendId("codex"), "workspace")
        return RemoteConversationRepository(CodexSessionCarrier(channel), RemoteWorkspace(AgentEndpoint(endpoint, "工作区"), "/work"),
            backgroundScope, { LOCAL_THREAD })
    }

    private suspend fun TestScope.send(repo: RemoteConversationRepository, channel: Channel,
        conversationId: String = LOCAL_THREAD): JsonValue {
        repo.submitMessage(conversationId, OutgoingMessage(ClientMessageId("test-request"), "开始新回合"))
        runCurrent()
        return channel.paramsFor("turn/start").single()
    }

    private class Channel(
        generation: Long = 1,
        private val resumeResult: JsonValue = obj("thread" to obj("id" to THREAD)),
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", generation)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private val calls = mutableListOf<Pair<String, JsonValue>>()
        var offersB = true
        var effortsForB = listOf("medium", "high")
        var beforeRead: suspend () -> Unit = {}

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (method == "codex.app.stream.open" || method == "codex.app.stream.close") return obj()
            check(method == "codex.app.call")
            val nativeMethod = params.requiredText("method")
            val nativeParams = requireNotNull(params.at("params"))
            calls += nativeMethod to nativeParams
            val result = when (nativeMethod) {
                "model/list" -> obj("data" to buildList {
                    add(model(MODEL_A))
                    if (offersB) add(model("目录选项-b", MODEL_B, effortsForB, default = true))
                })
                "thread/read" -> {
                    beforeRead()
                    obj("thread" to obj("id" to nativeParams.requiredText("threadId"), "model" to MODEL_A,
                        "reasoningEffort" to "medium"))
                }
                "thread/resume" -> resumeResult
                "turn/start" -> obj("turn" to obj("id" to "turn-1", "status" to "inProgress", "items" to emptyList<JsonValue>()))
                else -> creationReply(nativeMethod)
            }
            return obj("jsonrpc" to "2.0", "id" to requestId, "result" to result)
        }

        private fun creationReply(nativeMethod: String): JsonValue {
            val thread = obj("id" to THREAD, "cwd" to "/fixture", "createdAt" to 1, "updatedAt" to 1)
            return when (nativeMethod) {
                "thread/list" -> obj("data" to listOf(thread))
                "thread/start" -> obj("thread" to thread)
                else -> error("未预期的 Codex 请求 $nativeMethod")
            }
        }

        fun paramsFor(method: String): List<JsonValue> = calls.filter { it.first == method }.map { it.second }
        override suspend fun close() = Unit

        private fun model(
            id: String, nativeModel: String? = null, efforts: List<String> = listOf("medium", "high"), default: Boolean = false,
        ) = obj(*buildList {
            add("id" to id)
            if (nativeModel != null) add("model" to nativeModel)
            add("displayName" to "展示名称")
            if (default) {
                add("isDefault" to true)
                add("defaultReasoningEffort" to "high")
            }
            add("supportedReasoningEfforts" to efforts.map { obj("reasoningEffort" to it, "description" to "Use $it reasoning.") })
        }.toTypedArray())
    }

    private companion object {
        const val THREAD = "thread:原会话"
        val LOCAL_THREAD = RemoteLocalIds.encode(THREAD)
        const val MODEL_A = "gpt-5.1-codex"
        const val MODEL_B = "gpt-5.2-codex"
        fun key(model: String) = ModelKey(model, "codex")
    }
}
