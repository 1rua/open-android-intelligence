package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandResult
import com.openandroidintelligence.conversation.ports.AgentCommandResultKind
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CodexCommandExecutionTest : RemoteRepositoryFixture() {
    private val thread = RemoteLocalIds.encode("original")
    private val work = RemoteWorkspace(AgentEndpoint(key("work", "codex"), "work"), "/work")

    @Test fun `状态来自当前原生线程且不作为文字派发`() = runTest {
        val host = Host { method, args ->
            assertEquals("thread/read", method)
            assertEquals(obj("threadId" to "original", "includeTurns" to false), args)
            obj("thread" to obj("id" to "original", "status" to obj("type" to "idle"),
                "model" to "test-model", "reasoningEffort" to "high"))
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            assertEquals(AgentCommandResult(AgentCommandResultKind.STATUS, status = "idle", model = "test-model high"),
                repo.commandCatalog.execute(thread, "/status "))
        } finally { repo.close() }
    }

    @Test fun `列举技能只发送原生线程标识并保留截断标记`() = runTest {
        val host = Host { method, args ->
            assertEquals("dsh/skills", method)
            assertEquals(obj("threadId" to "original"), args)
            obj("names" to listOf("review", "tdd") + List(198) { "s$it" }, "truncated" to true)
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            val result = repo.commandCatalog.execute(thread, "/skills")
            assertEquals(AgentCommandResultKind.SKILLS, result.kind)
            assertEquals(listOf("\$review", "\$tdd"), result.detail.lines().take(2))
            assertEquals(200, result.detail.lines().size)
            assertTrue(result.truncated)
        } finally { repo.close() }
    }

    @Test fun `差异从只读工作区读取并保留截断提示`() = runTest {
        val host = Host { method, args ->
            assertEquals("workspace.git.diff", method)
            assertEquals(obj("sessionId" to "codex:original"), args)
            obj("scope" to "all", "diff" to "+change", "isGitRepo" to true, "truncated" to true, "isBinary" to false,
                "bytes" to 7, "lines" to 1, "additions" to 1, "deletions" to 0, "truncatedReason" to "max-lines")
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            assertEquals(AgentCommandResult(AgentCommandResultKind.DIFF, "+change", truncated = true),
                repo.commandCatalog.execute(thread, "/diff"))
        } finally { repo.close() }
    }

    @Test fun `空差异区分干净工作区和二进制及无仓库`() = runTest {
        var isRepo = false
        var binary = false
        val host = Host { _, _ ->
            obj("scope" to "all", "diff" to "", "isGitRepo" to isRepo, "truncated" to false, "isBinary" to binary,
                "bytes" to 0, "lines" to 0, "additions" to 0, "deletions" to 0)
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            suspend fun kind() = repo.commandCatalog.execute(thread, "/diff").kind
            assertEquals(AgentCommandResultKind.NOT_GIT, kind())
            isRepo = true
            assertEquals(AgentCommandResultKind.NO_DIFF, kind())
            binary = true
            assertEquals(AgentCommandResultKind.BINARY_DIFF, kind())
        } finally { repo.close() }
    }

    @Test fun `目标命令只对当前线程读写并显示电脑确认的状态`() = runTest {
        val requests = mutableListOf<Pair<String, JsonValue>>()
        val host = Host { method, args ->
            requests += method to args
            when (method) {
                "thread/goal/get" -> obj("goal" to null)
                "thread/goal/clear" -> obj("cleared" to true)
                else -> obj("goal" to obj("threadId" to "original", "objective" to "test goal",
                    "status" to (args.text("status") ?: "active"), "tokenBudget" to null,
                    "tokensUsed" to 0, "timeUsedSeconds" to 0, "createdAt" to 1, "updatedAt" to 2))
            }
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            suspend fun execute(text: String) = repo.commandCatalog.execute(thread, text)
            assertEquals(AgentCommandResultKind.NO_GOAL, execute("/goal").kind)
            assertEquals(AgentCommandResultKind.NO_GOAL, execute("/goal get").kind)
            val active = AgentCommandResult(AgentCommandResultKind.GOAL, "test goal", status = "active")
            assertEquals(active, execute("/goal   test goal  "))
            assertEquals(active.copy(status = "paused"), execute("/goal pause"))
            assertEquals(active, execute("/goal resume"))
            assertEquals(AgentCommandResultKind.GOAL_CLEARED, execute("/goal clear").kind)
            assertEquals(listOf(
                "thread/goal/get" to obj("threadId" to "original"),
                "thread/goal/get" to obj("threadId" to "original"),
                "thread/goal/set" to obj("threadId" to "original", "objective" to "test goal", "origin" to "user"),
                "thread/goal/set" to obj("threadId" to "original", "status" to "paused", "origin" to "user"),
                "thread/goal/set" to obj("threadId" to "original", "status" to "active", "origin" to "user"),
                "thread/goal/clear" to obj("threadId" to "original", "origin" to "user"),
            ), requests)
        } finally { repo.close() }
    }

    @Test fun `从当前线程分支并只交付新线程标识`() = runTest {
        val host = Host { method, args ->
            assertEquals("thread/fork", method)
            assertEquals(obj("threadId" to "original"), args)
            obj("thread" to obj("id" to "forked", "cwd" to "/work", "createdAt" to 1, "updatedAt" to 1))
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            assertEquals(AgentCommandResult(AgentCommandResultKind.FORK, "forked"),
                repo.commandCatalog.execute(thread, "/fork"))
        } finally { repo.close() }
    }

    @Test fun `分支回执缺失或超时为未知，明确拒绝保留原始错误`() = runTest {
        var calls = 0
        val host = Host { _, _ ->
            when (++calls) {
                1 -> obj("thread" to obj("id" to "original"))
                2 -> throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
                3 -> throw RemoteRpcException("CODEX_THREAD_NOT_ALLOWED", RemoteDeliveryOutcome.REJECTED)
                else -> error("不应自动重发分支请求")
            }
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            suspend fun failure() = assertFailsWith<RemoteSessionException> { repo.commandCatalog.execute(thread, "/fork") }
            repeat(2) {
                val error = failure()
                assertEquals(RemoteDeliveryOutcome.UNKNOWN, error.deliveryOutcome)
                assertEquals("COMMAND_OUTCOME_UNKNOWN", error.code)
            }
            val rejected = failure()
            assertEquals(RemoteDeliveryOutcome.REJECTED, rejected.deliveryOutcome)
            assertEquals("CODEX_THREAD_NOT_ALLOWED", rejected.code)
            assertEquals(3, calls)
        } finally { repo.close() }
    }

    @Test fun `读取权限只查当前线程快照并明确未报告`() = runTest {
        var permission: String? = "workspace-write"
        val host = Host { method, args ->
            assertEquals("dsh/sessionHistory", method)
            assertEquals(obj("threadId" to "original", "maxMessages" to 1), args)
            obj("records" to emptyList<JsonValue>(), "cursor" to 0, "permissionPreset" to permission)
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            assertEquals(AgentCommandResult(AgentCommandResultKind.PERMISSION, "workspace-write"),
                repo.commandCatalog.execute(thread, "/permission"))
            permission = null
            assertEquals(AgentCommandResult(AgentCommandResultKind.PERMISSION), repo.commandCatalog.execute(thread, "/permission"))
        } finally { repo.close() }
    }

    @Test fun `权限仅在本次原生设置确认后生效且不接受伪造配置`() = runTest {
        var calls = 0
        val host = Host { method, args ->
            calls++
            assertEquals("thread/resume", method)
            assertEquals(obj("threadId" to "original", "permissionPreset" to "danger-full-access"), args)
            obj("thread" to obj("id" to "original"), "sandbox" to obj("type" to "dangerFullAccess"),
                "approvalPolicy" to "never")
        }
        val carrier = CodexSessionCarrier(host)
        val repo = RemoteConversationRepository(carrier, work, backgroundScope, { thread })
        try {
            val result = repo.commandCatalog.execute(thread, "/permission danger-full-access")
            assertEquals(AgentCommandResult(AgentCommandResultKind.PERMISSION, "danger-full-access"), result)
            assertEquals("danger-full-access", carrier.readQuickControlSnapshot("original").permission?.currentPreset)
            val unsupported = assertFailsWith<RemoteSessionException> { repo.commandCatalog.execute(thread, "/permission admin") }
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, unsupported.deliveryOutcome)
            assertEquals("COMMAND_INVALID_ARGUMENT", unsupported.code)
            assertEquals(1, calls)
        } finally { repo.close() }
    }

    @Test fun `不把另一线程的权限或旧设置当作本次确认`() = runTest {
        var reply = obj("thread" to obj("id" to "other"), "permissionPreset" to "danger-full-access")
        val host = Host { _, _ -> reply }
        val carrier = CodexSessionCarrier(host)
        val repo = RemoteConversationRepository(carrier, work, backgroundScope, { thread })
        try {
            suspend fun change() = assertFailsWith<RemoteSessionException> {
                repo.commandCatalog.execute(thread, "/permission danger-full-access")
            }
            assertEquals("COMMAND_OUTCOME_UNKNOWN", change().code)
            assertNull(carrier.readQuickControlSnapshot("original").permission?.currentPreset)
            reply = obj("thread" to obj("id" to "original"), "permissionPreset" to "workspace-write")
            assertEquals("REMOTE_PERMISSION_NOT_CONFIRMED", change().code)
            assertEquals("workspace-write", carrier.readQuickControlSnapshot("original").permission?.currentPreset)
            reply = obj("thread" to obj("id" to "original"))
            assertEquals("COMMAND_OUTCOME_UNKNOWN", change().code)
        } finally { repo.close() }
    }

    @Test fun `压缩与审查先建立跟随再恢复当前线程且只报告启动`() = runTest {
        for ((name, action, kind) in listOf(
            Triple("/review", "review/start", AgentCommandResultKind.REVIEW_STARTED),
            Triple("/compact", "thread/compact/start", AgentCommandResultKind.COMPACT_STARTED),
        )) {
            val calls = mutableListOf<String>()
            val host = Host { method, args ->
                calls += method
                if (method == "codex.app.stream.open") {
                    assertEquals("original", args.text("threadId"))
                    obj()
                } else {
                    assertEquals(obj("threadId" to "original"), args)
                    when (method) {
                        "thread/resume" -> obj("thread" to obj("id" to "original"))
                        action -> obj("started" to true)
                        else -> error("只允许派发对应原生操作")
                    }
                }
            }
            val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
            try {
                assertEquals(AgentCommandResult(kind), repo.commandCatalog.execute(thread, name))
                assertEquals(listOf("codex.app.stream.open", "thread/resume", action), calls)
            } finally { repo.close() }
        }
    }

    @Test fun `草稿首发审查只在自己刚建的线程跟随和启动`() = runTest {
        val calls = mutableListOf<String>()
        val host = Host { method, args ->
            calls += method
            when (method) {
                "thread/start" -> obj("thread" to obj("id" to "new", "cwd" to "/work"))
                "codex.app.stream.open" -> obj().also { assertEquals("new", args.text("threadId")) }
                "review/start" -> obj("started" to true).also { assertEquals(obj("threadId" to "new"), args) }
                else -> error("新线程不得恢复或接管已有会话")
            }
        }
        var selected: String? = null
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { selected })
        try {
            val created = repo.createConversation(scope, "create").id.value
            selected = created
            assertEquals(AgentCommandResultKind.REVIEW_STARTED, repo.commandCatalog.execute(created, "/review").kind)
            assertEquals(listOf("thread/start", "codex.app.stream.open", "review/start"), calls)
        } finally { repo.close() }
    }

    @Test fun `恢复期间切换会话不能继续发起审查`() = runTest {
        var selected = thread
        val host = Host { method, _ ->
            when (method) {
                "codex.app.stream.open" -> obj()
                "thread/resume" -> obj("thread" to obj("id" to "original")).also { selected = RemoteLocalIds.encode("other") }
                else -> error("切换后不得发送审查")
            }
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { selected })
        // 另一界面仍停在原会话，也不能代替发起界面授权派发。
        val assistant = repo.openSurface { thread }
        try {
            val stale = assertFailsWith<RemoteSessionException> { repo.commandCatalog.execute(thread, "/review") }
            assertEquals("STALE_GENERATION", stale.code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, stale.deliveryOutcome)
        } finally { assistant.close(); repo.close() }
    }

    @Test fun `无参数命令不丢弃用户附带的文字`() = runTest {
        val host = Host { _, _ -> error("非法参数不得派发") }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            for (name in listOf("/diff", "/compact", "/review", "/skills", "/status", "/fork")) {
                val error = assertFailsWith<RemoteSessionException> { repo.commandCatalog.execute(thread, "$name other") }
                assertEquals("COMMAND_INVALID_ARGUMENT", error.code)
                assertEquals(RemoteDeliveryOutcome.NOT_SENT, error.deliveryOutcome)
            }
        } finally { repo.close() }
    }

    @Test fun `已发出的审查没有明确启动回执时不得假报完成`() = runTest {
        var starts = 0
        val host = Host { method, _ ->
            when (method) {
                "codex.app.stream.open" -> obj()
                "thread/resume" -> obj("thread" to obj("id" to "original"))
                "review/start" -> {
                    starts++
                    throw RemoteRpcException("CODEX_REQUEST_TIMEOUT")
                }
                "thread/compact/start" -> obj().also { starts++ }
                else -> error("未预期的请求")
            }
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            for (name in listOf("/review", "/compact")) {
                val error = assertFailsWith<RemoteSessionException> { repo.commandCatalog.execute(thread, name) }
                assertEquals("COMMAND_OUTCOME_UNKNOWN", error.code)
                assertEquals(RemoteDeliveryOutcome.UNKNOWN, error.deliveryOutcome)
            }
            assertEquals(2, starts)
        } finally { repo.close() }
    }

    @Test fun `权限参数支持电脑端的中文预设名`() = runTest {
        val requested = mutableListOf<String>()
        val host = Host { _, args ->
            val preset = args.requiredText("permissionPreset")
            requested += preset
            obj("thread" to obj("id" to "original"), "permissionPreset" to preset)
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            // 仅转换官方预设的显示名称。
            for (name in listOf("工作区内修改", "完全权限")) {
                repo.commandCatalog.execute(thread, "/permission $name")
            }
            assertEquals(listOf("workspace-write", "danger-full-access"), requested)
        } finally { repo.close() }
    }

    @Test fun `连接换代后不把旧线程的查询结果交给新连接`() = runTest {
        lateinit var host: Host
        host = Host { _, _ ->
            host.scope = host.scope.copy(generation = 2)
            obj("thread" to obj("id" to "original", "status" to obj("type" to "idle")))
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            val stale = assertFailsWith<RemoteSessionException> { repo.commandCatalog.execute(thread, "/status") }
            assertEquals("STALE_GENERATION", stale.code)
        } finally { repo.close() }
    }

    @Test fun `跟随被拒绝时不发审查且保留拒绝原因`() = runTest {
        val host = Host { method, _ ->
            assertEquals("codex.app.stream.open", method)
            throw RemoteRpcException("METHOD_NOT_ALLOWED", RemoteDeliveryOutcome.REJECTED)
        }
        val repo = RemoteConversationRepository(CodexSessionCarrier(host), work, backgroundScope, { thread })
        try {
            val error = assertFailsWith<RemoteSessionException> { repo.commandCatalog.execute(thread, "/review") }
            assertEquals("METHOD_NOT_ALLOWED", error.code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, error.deliveryOutcome)
            assertNull(repo.commandCatalog.commandError("/review"))
        } finally { repo.close() }
    }

    private class Host(private val reply: suspend (String, JsonValue) -> JsonValue) : RemoteRpcChannel {
        override var scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1", "codex.commands.v1", "workspace.git.read.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (method == "codex.app.stream.close") return obj()
            if (method == "workspace.git.diff" || method == "codex.app.stream.open") return reply(method, params)
            assertEquals("codex.app.call", method)
            return reply(params.requiredText("method"), requireNotNull(params.at("params")))
        }

        override suspend fun close() = Unit
    }
}
