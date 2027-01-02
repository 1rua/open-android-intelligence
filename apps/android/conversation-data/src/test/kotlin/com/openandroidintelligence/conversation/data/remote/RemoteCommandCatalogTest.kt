package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteCommandCatalogTest {
    @Test fun `查询和历史均合并并列的命令与技能且保留触发符和首项`() {
        val skills = listOf(obj("name" to "run"), obj("name" to "\$RUN"), obj("name" to "check"))
        for (field in listOf("commands", "items", "availableCommands")) {
            val catalog = obj(field to listOf(obj("name" to "run"), obj("name" to "\$Run")), "skills" to skills)
            val history = AcpCommandCatalog()
            history.recordHistory(history.beginRead(), catalog)
            val expected = listOf("/run", "\$Run", "\$check")
            assertEquals(expected, RemoteCommandCatalog.decode(catalog).commands.map { it.command })
            assertEquals(expected, history.snapshots.value.commands.map { it.command })
        }
        val history = AcpCommandCatalog()
        history.recordHistory(history.beginRead(), obj("skills" to skills))
        assertEquals(listOf("\$run", "\$check"), history.snapshots.value.commands.map { it.command })
    }
    @Test fun `斜杠命令和同名技能保持独立，大小写重复项仅保留首次出现`() {
        val catalog = RemoteCommandCatalog.decode(obj("availableCommands" to listOf(
            obj("name" to "review", "description" to "命令"), obj("name" to "\$review", "description" to "技能"),
            obj("name" to "\$REVIEW"), obj("name" to "//check"), obj("name" to "\$\$lint"),
        )))
        assertEquals(listOf(AgentCommand("/review", "命令"), AgentCommand("\$review", "技能"),
            AgentCommand("/check", ""), AgentCommand("\$lint", "")), catalog.commands)
        assertEquals(listOf(CommandTrigger.SLASH, CommandTrigger.SKILL, CommandTrigger.SLASH, CommandTrigger.SKILL),
            catalog.commands.map { it.trigger })
        assertEquals(listOf('/', '$', '/', '$'), catalog.commands.map { it.trigger.prefix })
    }
    @Test fun `解析带版本的目录和真实参数提示并拒绝缺失数组的响应`() {
        val decoded = RemoteCommandCatalog.decode(obj("catalogVersion" to "rev-3", "commands" to listOf(
            obj("invocation" to "/find_entry", "description" to "查找", "argumentHint" to "<名称>"),
            obj("command" to "/scan", "description" to "扫描"),
            obj("name" to "scan"),
            obj("name" to "/不合法 名称"),
        )))
        assertEquals("rev-3", decoded.version.value)
        assertEquals(listOf(AgentCommand("/find_entry", "查找", "<名称>"), AgentCommand("/scan", "扫描")), decoded.commands)
        assertEquals(emptyList<AgentCommand>(), RemoteCommandCatalog.decode(obj("items" to emptyList<Any>())).commands)
        val failure = assertThrows(RemoteSessionException::class.java) { RemoteCommandCatalog.decode(obj()) }
        assertEquals("REMOTE_INVALID_COMMAND_CATALOG", failure.code)
    }
    @Test fun `ACP 目录公告按原生会话隔离且空公告不撤下已有命令`() = runTest {
        val channel = Channel()
        val firstId = RemoteLocalIds.encode("session-1")
        val secondId = RemoteLocalIds.encode("session-2")
        val first = RemoteConversationRepository(AcpSessionCarrier(channel, "hermes"), workspace("first"), backgroundScope, { firstId })
        val second = RemoteConversationRepository(AcpSessionCarrier(channel, "hermes"), workspace("second"), backgroundScope, { secondId })
        channel.sessionsByPath["/first"] = listOf("session-1")
        channel.sessionsByPath["/second"] = listOf("session-2")
        first.listConversations(conversationScope, PageRequest())
        second.listConversations(conversationScope, PageRequest())
        first.timeline(firstId, PageRequest())
        second.timeline(secondId, PageRequest())
        assertEquals(emptyList<AgentCommand>(), second.commandCatalog.get("second", "zh-CN", secondId).commands)

        val firstStream = channel.sessionStreams.getValue("session-1")
        channel.announceOnStream(firstStream, "session-1", "single")
        channel.announceOnStream(firstStream, "unknown", "outside-stream-session")
        channel.announce("session-1", "session-2", "wrong-session")
        channel.announce("unknown", "unknown", "outside-workspace")
        runCurrent()
        assertEquals(emptyList<AgentCommand>(), first.commandCatalog.get("first", "zh-CN", RemoteLocalIds.encode("unknown")).commands)
        assertEquals(emptyList<AgentCommand>(), second.commandCatalog.get("second", "zh-CN", firstId).commands)
        assertEquals(listOf(AgentCommand("/single", "说明", "<值>")), first.commandCatalog.get("first", "zh-CN", firstId).commands)
        assertEquals(emptyList<AgentCommand>(), second.commandCatalog.get("second", "zh-CN", secondId).commands)

        channel.announce("session-2", "session-2", "second")
        channel.announce("session-1", "session-1")
        runCurrent()
        assertEquals("/single", first.commandCatalog.get("first", "zh-CN", firstId).commands.single().command)
        assertEquals("/second", second.commandCatalog.get("second", "zh-CN", secondId).commands.single().command)
        val flat = obj("sessionId" to "session-2", "sessionUpdate" to "available_commands_update",
            "availableCommands" to listOf(obj("name" to "flat")))
        val frame = obj("method" to "session/update", "params" to flat)
        channel.events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to "session:session-2", "frame" to frame)))
        runCurrent()
        assertEquals("/flat", second.commandCatalog.get("second", "zh-CN", secondId).commands.single().command)
        first.close()
        second.close()
    }
    @Test fun `ACP创建响应前的唯一公告在两轮各自可见并由后到公告覆盖`() = runTest {
        val channel = Channel()
        val repo = RemoteConversationRepository(AcpSessionCarrier(channel, "hermes"), workspace("work"), backgroundScope, { null })
        repeat(2) { round ->
            val nativeId = "agent:session-$round"
            channel.onNew = { request ->
                assertEquals("/work", request.text("cwd"))
                assertEquals("hermes", request.text("backend"))
                channel.announce(nativeId, nativeId, "early-$round")
                obj("sessionId" to nativeId)
            }
            val beforeCreate = channel.calls.size
            repo.prepareNewDraft()
            assertNull(repo.draftCreationFailure())
            val created = repo.createConversation(conversationScope, "new-$round").id.value
            assertEquals(RemoteLocalIds.encode(nativeId), created)
            val initial = repo.commandCatalog.get("work", "zh-CN", created)
            assertEquals("/early-$round", initial.commands.singleOrNull()?.command)
            assertEquals(initial, repo.commandCatalog.observe("work", created).first())
            assertEquals(listOf("session/new", "dsh/sessionCommands"), channel.calls.drop(beforeCreate))
            assertEquals(round + 1, channel.events.subscriptionCount.value)

            repo.timeline(created, PageRequest())
            assertEquals("/early-$round", repo.commandCatalog.get("work", "zh-CN", created).commands.singleOrNull()?.command)
            if (round == 0) channel.announce(nativeId, nativeId, "live-$round")
            else channel.announce(nativeId, nativeId)
            runCurrent()
            val expected = if (round == 0) listOf("/live-0") else listOf("/early-1")
            assertEquals(expected, repo.commandCatalog.get("work", "zh-CN", created).commands.map { it.command })
        }
        assertEquals("/live-0", repo.commandCatalog.get("work", "zh-CN", RemoteLocalIds.encode("agent:session-0")).commands.single().command)
        repo.close()
    }

    @Test fun `创建返回后且订阅前的公告可作为唯一目录或替换早期目录`() = runTest {
        val channel = Channel()
        val repo = RemoteConversationRepository(AcpSessionCarrier(channel, "hermes"), workspace("work"), backgroundScope, { null })
        repeat(2) { round ->
            val sessionId = "gap-$round"
            channel.onNew = {
                if (round == 1) channel.announce(sessionId, sessionId, "early")
                obj("sessionId" to sessionId)
            }
            repo.prepareNewDraft()
            assertNull(repo.draftCreationFailure())
            val created = repo.createConversation(conversationScope, "new-$round").id.value
            assertEquals(if (round == 0) emptyList() else listOf("/early"),
                repo.commandCatalog.get("work", "zh-CN", created).commands.map { it.command })

            channel.announce(sessionId, sessionId, "between-$round")
            runCurrent()
            assertEquals("/between-$round", repo.commandCatalog.get("work", "zh-CN", created).commands.singleOrNull()?.command)
            assertEquals(List(round + 1) { listOf("session/new", "dsh/sessionCommands", "dsh/sessionCommands") }.flatten(), channel.calls)
        }
        repo.close()
    }

    @Test fun `并行创建只接纳当前连接上与各工作区创建结果一致的公告`() = runTest {
        val channel = Channel()
        val otherConnection = Channel(scope = channel.scope.copy(connectionId = "other-connection", generation = 2))
        val carrier = AcpSessionCarrier(channel, "hermes")
        val first = RemoteConversationRepository(carrier, workspace("first"), backgroundScope, { null })
        val second = RemoteConversationRepository(carrier, workspace("second"), backgroundScope, { null })
        val firstResponse = CompletableDeferred<JsonValue>()
        val secondResponse = CompletableDeferred<JsonValue>()
        channel.onNew = { request ->
            when (request.text("cwd")) {
                "/first" -> firstResponse.await()
                "/second" -> secondResponse.await()
                else -> error("未知的测试工作区")
            }
        }
        val firstCreate = async { first.createConversation(conversationScope, "first-local") }
        val secondCreate = async { second.createConversation(conversationScope, "second-local") }
        runCurrent()
        val firstId = RemoteLocalIds.encode("first-id")
        val secondId = RemoteLocalIds.encode("second-id")
        channel.announce("first-id", "first-id", "first-catalog")
        channel.announce("second-id", "first-id", "wrong-stream")
        channel.announce("second-id", "second-id", "second-catalog")
        otherConnection.announce("second-id", "second-id", "wrong-peer")
        assertEquals(emptyList<AgentCommand>(), first.commandCatalog.get("first", "zh-CN", firstId).commands)
        firstResponse.complete(obj("sessionId" to "first-id"))
        secondResponse.complete(obj("sessionId" to "second-id"))
        assertEquals(firstId, firstCreate.await().id.value)
        assertEquals(secondId, secondCreate.await().id.value)
        assertEquals("/first-catalog", first.commandCatalog.get("first", "zh-CN", firstId).commands.singleOrNull()?.command)
        assertEquals("/second-catalog", second.commandCatalog.get("second", "zh-CN", secondId).commands.singleOrNull()?.command)
        assertEquals(emptyList<AgentCommand>(), first.commandCatalog.get("first", "zh-CN", secondId).commands)
        assertEquals(emptyList<AgentCommand>(), second.commandCatalog.get("second", "zh-CN", firstId).commands)
        assertEquals(listOf("session/new", "session/new"), channel.calls.filterNot { it == "dsh/sessionCommands" })
        assertEquals(2, channel.events.subscriptionCount.value)
        first.close()
        second.close()
        assertEquals(0, channel.events.subscriptionCount.value)
    }

    @Test fun `实时订阅先发布目录时迟到的创建结果保留实时目录`() = runTest {
        val channel = Channel()
        val repo = RemoteConversationRepository(AcpSessionCarrier(channel, "hermes"), workspace("work"), backgroundScope, { null })
        val sessionId = "session-race"
        val localId = RemoteLocalIds.encode(sessionId)
        val response = CompletableDeferred<JsonValue>()
        channel.onNew = {
            channel.announce(sessionId, sessionId, "early")
            response.await()
        }
        val creation = async { repo.createConversation(conversationScope, "new") }
        runCurrent()
        channel.sessionsByPath["/work"] = listOf(sessionId)
        repo.listConversations(conversationScope, PageRequest())
        channel.announce(sessionId, sessionId, "live")
        runCurrent()
        assertEquals("/live", repo.commandCatalog.get("work", "zh-CN", localId).commands.singleOrNull()?.command)
        response.complete(obj("sessionId" to sessionId))
        assertEquals(localId, creation.await().id.value)
        assertEquals("/live", repo.commandCatalog.get("work", "zh-CN", localId).commands.singleOrNull()?.command)
        repo.close()
    }

    @Test fun `创建失败后下次创建不继承未确认的目录`() = runTest {
        val channel = Channel()
        val repo = RemoteConversationRepository(AcpSessionCarrier(channel, "hermes"), workspace("work"), backgroundScope, { null })
        val sessionId = "session-retry"
        channel.onNew = {
            channel.announce(sessionId, sessionId, "unconfirmed")
            throw RemoteRpcException("CREATE_REJECTED")
        }
        val failure = runCatching { repo.createConversation(conversationScope, "failed") }.exceptionOrNull()
        assertEquals("CREATE_REJECTED", (failure as? RemoteRpcException)?.code)
        assertEquals(1, channel.events.subscriptionCount.value)
        channel.announce(sessionId, sessionId, "outside-create")

        channel.onNew = { obj("sessionId" to sessionId) }
        val created = repo.createConversation(conversationScope, "new").id.value
        assertEquals(RemoteLocalIds.encode(sessionId), created)
        assertEquals(emptyList<AgentCommand>(), repo.commandCatalog.get("work", "zh-CN", created).commands)
        assertEquals(listOf("session/new", "session/new", "dsh/sessionCommands"), channel.calls)
        repo.close()
    }

    @Test fun `空工作区仍展示支持的操作，技能等待首发且不创建线程`() = runTest {
        val host = Channel()
        val work = workspace("empty", "codex")
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { null })
        try {
            host.codexResult = obj("data" to emptyList<JsonValue>())
            repo.listConversations(conversationScope, PageRequest())
            val catalog = repo.commandCatalog.get("empty", "zh-CN", null)
            assertEquals(SkillAvailability.NEEDS_SESSION, catalog.skillAvailability)
            assertTrue(catalog.commands.any { it.command == "/review" })
            assertEquals(listOf("thread/list"), host.calls)
            host.codexResult = obj("data" to listOf(obj("id" to "model", "supportedReasoningEfforts" to emptyList<JsonValue>())))
            repo.prewarmDraftModels()
            assertEquals("model", repo.metadata.draftModels?.models?.single()?.key?.modelId)
            repo.prewarmDraftPermission()
            assertNull(repo.metadata.draftPermission)
            assertEquals(listOf("thread/list", "model/list"), host.calls)
        } finally {
            repo.close()
        }
    }

    @Test fun `旧 Codex 宿主保留基础命令且不探测未声明的技能方法`() = runTest {
        val channel = Channel(features = emptySet())
        val workspace = workspace("codex-workspace", "codex")
        val local = RemoteLocalIds.encode("thread-id")
        val repo = RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { local })
        val catalog = repo.commandCatalog.get("codex", "zh-CN", local)
        assertEquals(SkillAvailability.UNSUPPORTED, catalog.skillAvailability)
        assertEquals(listOf("/permission", "/status", "/fork", "/goal"), catalog.commands.map { it.command })
        assertTrue(channel.calls.isEmpty())
        repo.close()
    }

    @Test fun `ACP 汇聚主动查询、晚到的历史与实时目录，空结果不清空任何来源`() = runTest {
        val host = Channel()
        val id = RemoteLocalIds.encode("session")
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), workspace("work"), backgroundScope, { id })
        host.sessionsByPath["/work"] = listOf("session")
        try {
            repo.listConversations(conversationScope, PageRequest())
            host.onCommands = { params ->
                assertEquals(obj("sessionId" to "session", "backend" to "hermes"), params)
                obj("commands" to listOf(obj("name" to "inspect"), obj("name" to "\$run")))
            }
            val initial = repo.commandCatalog.get("work", "zh-CN", id)
            assertEquals(listOf("/inspect", "\$run"), initial.commands.map { it.command })
            host.history = obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "history")))
            repo.timeline(id, PageRequest())
            host.announce("session", "session", "live", "\$run")
            host.announce("session", "session")
            runCurrent()
            val observed = repo.commandCatalog.observe("work", id).first()
            assertEquals(setOf("/inspect", "\$run", "/history", "/live"), observed.commands.map { it.command }.toSet())
            assertEquals(4, observed.commands.size)
            val reads = host.calls.size
            assertEquals(observed, repo.commandCatalog.get("work", "zh-CN", null))
            assertEquals(observed, repo.commandCatalog.observe("work", null).first())
            assertEquals(reads, host.calls.size)
            host.onCommands = { obj("commands" to emptyList<JsonValue>()) }
            assertEquals(observed, repo.commandCatalog.get("work", "zh-CN", id))
            host.onCommands = { throw RemoteRpcException("METHOD_NOT_FOUND") }
            assertEquals(observed, repo.commandCatalog.get("work", "zh-CN", id))
        } finally {
            repo.close()
        }
    }

    @Test fun `草稿命令异步读取不阻塞打开且从当前工作区已有会话补齐`() = runTest {
        val host = Channel()
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), workspace("work"), backgroundScope, { null })
        val gate = CompletableDeferred<Unit>()
        try {
            host.sessionsByPath["/work"] = listOf("own")
            repo.listConversations(conversationScope, PageRequest())
            host.onDraftHistory = {
                assertEquals(obj("sessionId" to "own", "backend" to "hermes"), it)
                gate.await()
                obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "inspect"), obj("name" to "\$build")))
            }
            val observed = async { repo.commandCatalog.observe("work", null).first() }
            val fetched = async { repo.commandCatalog.get("work", "zh-CN", null) }
            runCurrent()
            assertEquals(listOf("dsh/sessionList", "dsh/sessionHistory"), host.calls)
            assertEquals(false, fetched.isCompleted)
            assertEquals(0L, testScheduler.currentTime)
            gate.complete(Unit)
            assertEquals(observed.await(), fetched.await())
            assertEquals(listOf("/inspect", "\$build"), observed.await().commands.map { it.command })
            assertEquals(observed.await(), repo.commandCatalog.get("work", "zh-CN", null))
            assertEquals(2, host.calls.size)
        } finally {
            gate.complete(Unit)
            repo.close()
        }
    }

    @Test fun `草稿命令超时和拒绝向调用方报告并允许重试`() = runTest {
        val host = Channel()
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), workspace("work"), backgroundScope, { null })
        try {
            host.sessionsByPath["/work"] = listOf("own")
            repo.listConversations(conversationScope, PageRequest())
            for (code in listOf("RPC_TIMEOUT", "METHOD_NOT_ALLOWED")) {
                host.onDraftHistory = { throw RemoteRpcException(code) }
                val error = runCatching { repo.commandCatalog.get("work", "zh-CN", null) }.exceptionOrNull()
                assertEquals(code, (error as? RemoteRpcException)?.code)
            }
            host.onDraftHistory = { obj("events" to emptyList<JsonValue>(), "commands" to listOf(obj("name" to "inspect"))) }
            assertEquals("/inspect", repo.commandCatalog.get("work", "zh-CN", null).commands.single().command)
        } finally {
            repo.close()
        }
    }

    private val conversationScope = ConversationScope("profile", "gateway", "account", "install")

    @Test fun `共享 ACP 载体不允许跨工作区查询或观察另一会话已缓存的非空目录`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        val id = RemoteLocalIds.encode("first-id")
        val first = RemoteConversationRepository(carrier, workspace("first"), backgroundScope, { id })
        val other = RemoteConversationRepository(carrier, workspace("other"), backgroundScope, { null })
        try {
            channel.sessionsByPath["/first"] = listOf("first-id")
            channel.sessionsByPath["/other"] = listOf("other-id")
            first.listConversations(conversationScope, PageRequest())
            other.listConversations(conversationScope, PageRequest())
            channel.onCommands = { obj("commands" to listOf(obj("name" to "private"))) }
            assertEquals("/private", first.commandCatalog.get("first", "zh-CN", id).commands.single().command)
            assertEquals(RemoteCommandCatalog.empty, other.commandCatalog.get("other", "zh-CN", id))
            assertEquals(null, other.commandCatalog.observe("other", id).firstOrNull())
            assertEquals(1, channel.calls.count { it == "dsh/sessionCommands" })
        } finally {
            first.close()
            other.close()
        }
    }

    @Test fun `镜像先恢复选中会话时工作台和助理都能接收列表返回前的唯一公告`() = runTest {
        val host = Channel()
        val workbench = RemoteLocalIds.encode("workbench")
        val assistant = RemoteLocalIds.encode("assistant")
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), workspace("work"), backgroundScope, { workbench })
        val surface = repo.openSurface { assistant }
        try {
            // 此时尚未读取任何会话列表，旧宿主也不支持主动查询。
            host.announce("workbench", "workbench", "help")
            host.announce("assistant", "assistant", "\$review")
            host.announce("outside", "outside", "hidden")
            runCurrent()
            assertEquals(listOf("/help"), repo.commandCatalog.get("work", "zh-CN").commands.map { it.command })
            assertEquals(listOf("\$review"), surface.commandCatalog.get("work", "zh-CN").commands.map { it.command })
            host.sessionsByPath["/work"] = listOf("workbench", "assistant", "outside")
            repo.listConversations(conversationScope, PageRequest())
            assertEquals("/help", repo.commandCatalog.observe("work", workbench).first().commands.single().command)
            assertEquals("\$review", surface.commandCatalog.observe("work", assistant).first().commands.single().command)
            assertEquals(RemoteCommandCatalog.empty, repo.commandCatalog.get("work", "zh-CN", RemoteLocalIds.encode("outside")))
        } finally {
            surface.close()
            repo.close()
        }
    }

    @Test fun `同一工作区恢复工作台与助理时保留两个当前会话的目录入口`() = runTest {
        val host = Channel()
        val workbench = RemoteLocalIds.encode("workbench")
        val assistant = RemoteLocalIds.encode("assistant")
        val repo = RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), workspace("work"), backgroundScope, { workbench })
        val surface = repo.openSurface { assistant }
        try {
            host.onCommands = { obj("commands" to listOf(obj("name" to it.requiredText("sessionId")))) }
            assertEquals("/workbench", repo.commandCatalog.get("work", "zh-CN").commands.single().command)
            assertEquals("/assistant", surface.commandCatalog.get("work", "zh-CN").commands.single().command)
            assertEquals("/assistant", surface.commandCatalog.observe("work", assistant).first().commands.single().command)
            assertEquals("/workbench", repo.commandCatalog.observe("work", workbench).first().commands.single().command)
        } finally {
            surface.close()
            repo.close()
        }
    }

    @Test fun `技能格式须有效，Codex 已声明接口的拒绝须可见`() = runTest {
        val channel = Channel()
        val carrier = CodexSessionCarrier(channel)
        for (group in listOf(obj(), obj("skills" to "invalid"))) {
            val failure = assertThrows(RemoteSessionException::class.java) {
                RemoteCommandCatalog.decodeSkills(obj("data" to listOf(group)))
            }
            assertEquals("REMOTE_INVALID_COMMAND_CATALOG", failure.code)
        }
        channel.codexResult = obj("jsonrpc" to "2.0", "id" to 1, "error" to obj("code" to -32601))
        assertEquals(SkillAvailability.UNSUPPORTED, CodexSessionCarrier(channel).commands("session").skillAvailability)
        channel.codexResult = obj("ok" to false, "error" to obj("code" to "METHOD_NOT_ALLOWED"))
        assertEquals(SkillAvailability.UNSUPPORTED, CodexSessionCarrier(channel).commands("session").skillAvailability)
        channel.codexResult = obj("error" to obj("code" to "AUTH_REQUIRED"))
        assertEquals("AUTH_REQUIRED", carrier.commands("session").skillFailure)
    }

    private fun workspace(name: String, backend: String = "hermes") = RemoteWorkspace(AgentEndpoint(EndpointKey(
        RemoteServiceOrigin.fromCanonicalOrigin("https://remote.example"), "account", "host", BackendId(backend), name,
    ), name, EndpointAvailability.AVAILABLE), "/$name")

    private class Channel(
        features: Set<String> = setOf("codex.commands.v1"),
        override val scope: RemoteRpcConnectionScope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1),
    ) : RemoteRpcChannel {
        override val capabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1", "codex.appserver.v1") + features
        override val events = MutableSharedFlow<RemoteRpcEvent>(extraBufferCapacity = 16)
        val calls = mutableListOf<String>()
        val sessionsByPath = mutableMapOf<String, List<String>>()
        val sessionStreams = mutableMapOf<String, String>()
        var onCommands: suspend (JsonValue) -> JsonValue = { throw RemoteRpcException("METHOD_NOT_ALLOWED") }
        var history = obj("events" to emptyList<JsonValue>())
        var onDraftHistory: suspend (JsonValue) -> JsonValue = { history }
        var codexResult: JsonValue? = null
        var lastCodexParams: JsonValue? = null
        var onNew: suspend (JsonValue) -> JsonValue = { error("未配置会话创建响应") }
        suspend fun announce(streamSession: String, frameSession: String, vararg commands: String) =
            announceOnStream("session:$streamSession", frameSession, *commands)

        suspend fun announceOnStream(streamId: String, frameSession: String, vararg commands: String) {
            val update = obj("sessionUpdate" to "available_commands_update", "availableCommands" to commands.map {
                obj("name" to it, "description" to "说明", "input" to obj("hint" to "<值>"))
            })
            events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to streamId, "frame" to obj(
                "method" to "session/update", "params" to obj("sessionId" to frameSession, "update" to update),
            ))))
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += params.text("method") ?: method
            return when (method) {
                "agent.acp.call" -> acpCall(params)
                "codex.app.call" -> {
                    lastCodexParams = params.at("params")
                    codexResult ?: throw RemoteRpcException("method-not-found")
                }
                "agent.acp.stream.open" -> {
                    sessionStreams[params.requiredText("sessionId")] = params.requiredText("streamId")
                    obj()
                }
                "agent.acp.transfer.commit" -> obj("kind" to "inline", "response" to history)
                else -> obj()
            }
        }

        private suspend fun acpCall(params: JsonValue): JsonValue {
            val args = params.at("params") ?: error("缺少 ACP 请求参数")
            return when (params.text("method")) {
                "initialize" -> obj("capabilities" to obj())
                "session/new" -> onNew(args)
                "dsh/sessionCommands" -> onCommands(args)
                "dsh/sessionHistory" -> onDraftHistory(args)
                "dsh/sessionList" -> obj("items" to sessionsByPath[args.text("path")].orEmpty().map {
                    obj("conversationId" to it)
                })
                else -> error("非预期的 ACP 方法")
            }
        }
        override suspend fun close() = Unit
    }
}
