package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACP_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 宿主可能列出有旧会话、但禁止新建的目录。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteDraftWorkspaceRecoveryTest : RemoteRuntimeRedesignTestSupport() {
    private val sent = CompletableDeferred<Unit>()
    private val registered = CompletableDeferred<Unit>()
    private val path = "/work/retry"
    private val message = "保留我的问题"

    private fun openAt(cwd: String?) = when (cwd) {
        path -> obj("sessionId" to "retry")
        else -> throw RemoteRpcException("CURSOR_PATH_NOT_ALLOWED")
    }

    private fun directories() = if (registered.isCompleted) Json.of(listOf(obj("path" to path))) else null

    private fun configureDirectoryHost(beforeRegistration: suspend () -> Unit = {}) {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.chatReply = { method, args ->
            when (method) {
                "dsh/workspaceList" -> directories()
                "dsh/workspaceCreate" -> obj("path" to path).also { beforeRegistration(); registered.complete(Unit) }
                "dsh/sessionList" -> if (args.text("path") == path) obj("items" to emptyList<Any>()) else null
                "session/new" -> openAt(args.text("cwd"))
                "session/prompt" -> obj("accepted" to true).also { sent.complete(Unit) }
                else -> null
            }
        }
    }

    @Test fun `目录被拒时告知换目录并保留草稿等待用户确认`() = runBlocking {
        configureDirectoryHost()
        openPrimary("pi", ACP_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        controller.createThread()
        controller.editDraft(message)
        controller.sendDraft()
        val state = withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("PATH_NOT_ALLOWED") == true } }
        assertTrue(state.isDraftSession)
        assertEquals(message, state.draft)
        assertFalse(registered.isCompleted || sent.isCompleted)
        val notice = context.noticeText(requireNotNull(state.notice))
        assertFalse(notice, notice.contains("CURSOR_PATH_NOT_ALLOWED"))
        val retry = requireNotNull(runtime.rejectedDraft(controller, state))
        runtime.reopenDraft(retry, path).finish()
        val restored = requireNotNull(runtime.controller.value)
        assertNotSame(controller, restored)
        assertEquals(path, runtime.workspaceContext.value.activeWorkspace?.workspaceId)
        assertEquals(message, restored.state.value.draft)
        assertTrue(restored.state.value.isDraftSession)
        assertFalse(sent.isCompleted)
        val calls = connection.channel(PRIMARY).calls
        val register = calls.single { it.endpoint == "dsh/workspaceCreate" }
        assertEquals("pi", register.args.text("backend"))
        assertEquals(path, register.args.text("path"))
        restored.sendDraft()
        withTimeout(TEST_TIMEOUT) { sent.await() }
        assertEquals(listOf("/pi", path), calls.filter { it.endpoint == "session/new" }.map { it.args.text("cwd") })
        assertEquals(1, calls.count { it.endpoint == "session/prompt" })
    }

    @Test fun `登记目录过程中改写原草稿后迟到的成功回执不得切走或代发`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        configureDirectoryHost { started.complete(Unit); release.await() }
        openPrimary("pi", ACP_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        controller.createThread()
        controller.editDraft(message)
        controller.sendDraft()
        val state = withTimeout(TEST_TIMEOUT) { controller.state.first { it.notice?.contains("PATH_NOT_ALLOWED") == true } }
        val job = runtime.reopenDraft(requireNotNull(runtime.rejectedDraft(controller, state)), path)
        withTimeout(TEST_TIMEOUT) { started.await() }
        controller.editDraft("新的内容")
        release.complete(Unit)
        job.finish()
        assertSame(controller, runtime.controller.value)
        assertEquals("新的内容", controller.state.value.draft)
        assertFalse(sent.isCompleted)
    }

    @Test fun `冷会话输入斜杠后加载当前会话再读命令且草稿不加载历史会话`() = runBlocking {
        val loaded = CompletableDeferred<Unit>()
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        connection.chatReply = { method, args ->
            when (method) {
                "initialize" -> obj("capabilities" to obj("methods" to listOf("session/load", "dsh/sessionCommands")))
                "session/load" -> obj("sessionId" to args.text("sessionId")).also { loaded.complete(Unit) }
                "dsh/sessionCommands" -> obj("commands" to if (loaded.isCompleted) listOf(obj("name" to "inspect")) else emptyList())
                else -> null
            }
        }
        openPrimary("pi", ACP_SESSION)
        val controller = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.historyHydrated && it.catalog is Loadable.Empty } }
        assertFalse(loaded.isCompleted)
        controller.editDraft("/")
        val ready = withTimeout(TEST_TIMEOUT) { controller.state.first { it.catalog is Loadable.Ready } }
        assertEquals(listOf("/inspect"), (ready.catalog as Loadable.Ready).value.commands.map { it.command })
        controller.createThread()
        controller.editDraft("/")
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.isDraftSession && it.catalog is Loadable.Ready } }
        val calls = connection.channel(PRIMARY).calls
        assertEquals(listOf(ACP_SESSION), calls.filter { it.endpoint == "session/load" }.map { it.args.text("sessionId") })
        assertFalse(calls.any { it.endpoint == "session/new" || it.endpoint == "session/prompt" })
    }
}
