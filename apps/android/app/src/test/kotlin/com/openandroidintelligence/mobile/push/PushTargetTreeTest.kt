package com.openandroidintelligence.mobile.push

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PushTargetTreeTest {
    @get:Rule val compose = createComposeRule()
    private val account = RemoteActiveAccount("https://remote.example", "owner", 3)
    private val offline = target("retired", "codex", "offline", "Saved chat").copy(
        names = RemotePushTargetNames("Saved host", "Saved agent", "Saved workspace", "Saved chat"),
    )
    private val chosen = mutableStateOf(setOf(offline.endpoint()))

    @Test fun 会话按所属助理单选且保留再次点击取消的操作() {
        show(FakeDirectory())
        val host = compose.onNodeWithText("Studio")
        host.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        host.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        openStudioWorkspace()
        val option = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        val morning = compose.onNodeWithText("Morning").performScrollTo().assert(option)
        val evening = compose.onNodeWithText("Evening").performScrollTo().assert(option)
        morning.performClick().assertIsSelected()
        evening.performClick().assertIsSelected()
        morning.assertIsNotSelected()
        evening.performClick().assertIsNotSelected()
        assertEquals(setOf(offline.endpoint()), chosen.value)
    }

    @Test fun 点击各层才读取子目录且每个Agent只保留一个已选会话() {
        val directory = FakeDirectory()
        show(directory)

        compose.onNodeWithText("Studio").assertExists()
        compose.onNodeWithText("Saved host").assertExists()
        compose.onNodeWithText("DSH").assertDoesNotExist()
        assertTrue(directory.reads.isEmpty())

        click("Studio")
        assertEquals(listOf("agents:studio"), directory.reads)
        compose.onNodeWithText("Work").assertDoesNotExist()
        click("DSH")
        val studio = listOf("agents:studio", "workspaces:studio/harness")
        assertEquals(studio, directory.reads)
        compose.onNodeWithText("Morning").assertDoesNotExist()
        click("Work")
        assertEquals(studio + "sessions:studio/harness/work", directory.reads)

        click("Morning")
        click("Evening")
        compose.onNodeWithText("Evening").assertIsSelected()
        val evening = target("studio", "harness", "evening", "Evening")
        assertEquals(setOf(offline.endpoint(), evening.endpoint()), chosen.value)
    }

    @Test fun 多个Host和Agent各自按需读取且只替换同一Agent的选择() {
        val directory = FakeDirectory()
        show(directory)

        click("Studio")
        click("DSH")
        click("Work")
        click("Morning")
        click("Studio Codex")
        click("Studio Codex Work")
        click("Studio Codex Chat")
        click("Office")
        click("Office Codex")
        click("Office Codex Work")
        click("Office Codex Chat")
        click("Evening")

        assertEquals(listOf(
            "agents:studio", "workspaces:studio/harness", "sessions:studio/harness/work",
            "workspaces:studio/codex", "sessions:studio/codex/work", "agents:office",
            "workspaces:office/codex", "sessions:office/codex/work",
        ), directory.reads)
        assertEquals(setOf(offline.endpoint(), target("studio", "harness", "evening", "Evening").endpoint(),
            target("studio", "codex", "chat", "Studio Codex Chat").endpoint(),
            target("office", "codex", "chat", "Office Codex Chat").endpoint()), chosen.value)
    }

    @Test fun 断网后保留展开和保存名称并拦截尚未重绘的新增点击() {
        val directory = FakeDirectory()
        val saved = target("studio", "harness", "morning", "Saved morning")
        chosen.value += saved.endpoint()
        show(directory)
        openStudioWorkspace()
        compose.onNodeWithText("Morning").assertIsSelected()

        compose.runOnIdle { directory.setReachable(false, notifyObservers = false) }
        compose.onNodeWithText("Evening").assertIsEnabled()
        click("Evening")
        assertEquals(setOf(offline.endpoint(), saved.endpoint()), chosen.value)
        compose.runOnIdle { directory.publish() }

        compose.onNodeWithText("Evening").assertIsNotEnabled()
        compose.onNodeWithText("Saved morning").assertIsSelected().assertIsEnabled()
        click("Saved morning")
        assertEquals(setOf(offline.endpoint()), chosen.value)
        assertEquals(3, directory.reads.size)
    }

    @Test fun 恢复后在原处重新读取且忽略断网前迟到的目录() {
        val directory = FakeDirectory()
        val release = CompletableDeferred<Unit>()
        val returned = AtomicBoolean(false)
        directory.sessionOverride = { workspace ->
            if (workspace.agent.host.networkGeneration == 0L) {
                withContext(NonCancellable) { release.await() }
                returned.set(true)
                listOf(target("studio", "harness", "late", "Late chat"))
            } else directory.sessionRows(workspace)
        }
        show(directory)
        openStudioWorkspace()
        assertEquals(3, directory.reads.size)
        try {
            compose.runOnIdle { directory.setReachable(false) }
            compose.onNodeWithText("Morning").assertDoesNotExist()
            compose.runOnIdle { directory.setReachable(true) }
            compose.onNodeWithText("Evening").assertIsEnabled()
            assertEquals(6, directory.reads.size)
        } finally {
            release.complete(Unit)
        }
        compose.waitUntil(5_000) { returned.get() }
        compose.onNodeWithText("Late chat").assertDoesNotExist()
        compose.onNodeWithText("Evening").assertIsEnabled()
    }

    @Test fun 切换账号会丢弃旧树且旧界面点击不改变已保存目标() {
        val directory = FakeDirectory()
        show(directory)
        openStudioWorkspace()
        compose.runOnIdle { directory.switchAccount() }
        click("Morning")
        assertEquals(setOf(offline.endpoint()), chosen.value)

        compose.runOnIdle { directory.publish() }
        compose.onNodeWithText("Studio").assertDoesNotExist()
        compose.onNodeWithText("Morning").assertDoesNotExist()
        compose.onNodeWithText("Saved host").assertDoesNotExist()
        assertEquals(3, directory.reads.size)
    }

    @Test fun 离线分支保留可读名称和选中状态且隔离其他账号() {
        val directory = FakeDirectory()
        val foreign = offline.copy(accountId = "foreign", names = offline.names.copy(host = "Foreign host"))
        chosen.value += foreign.endpoint()
        show(directory)

        compose.onNodeWithText("Foreign host").assertDoesNotExist()
        click("Saved host")
        click("Saved agent")
        click("Saved workspace")
        compose.onNodeWithText("Saved chat").assertIsSelected()
        compose.onNodeWithText("offline").assertDoesNotExist()
        assertTrue(directory.reads.isEmpty())
        click("Saved chat")
        assertEquals(setOf(foreign.endpoint()), chosen.value)
    }

    @Test fun 可读名称不采用UUID或原始能力标识() {
        val id = "31fd9928-1c4d-4a36-92f9-fe957665ecbf"
        val name = pushTargetName("workspace $id", id)
        assertEquals(null, name)
        assertEquals(null, pushTargetName("org.openandroidintelligence.sms.query"))
        assertFalse(pushTargetName("工作区")!!.isBlank())
    }

    private fun show(directory: PushTargetDirectory) = compose.setContent {
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PushTargetTree(directory, chosen.value, enabled = true) { chosen.value = it }
            }
        }
    }

    private fun click(name: String) {
        compose.onNodeWithText(name).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun openStudioWorkspace() {
        click("Studio")
        click("DSH")
        click("Work")
    }

    private fun target(host: String, backend: String, session: String, title: String) = RemotePushTarget(
        account.origin, account.accountId, account.epoch, "phone-client", "sha256:" + "1".repeat(64),
        host, "sha256:" + "2".repeat(64), "phone-host", "sha256:" + "3".repeat(64), backend, "work", session,
        RemotePushTargetNames("Studio", "DSH", "Work", title),
    )

    private inner class FakeDirectory : PushTargetDirectory {
        private var live = PushTargetHosts(account, listOf(
            PushTargetHost(account, "studio", "Studio", true), PushTargetHost(account, "office", "Office", true),
        ))
        override val hosts = MutableStateFlow(live)
        override fun currentHosts() = live
        val reads = mutableListOf<String>()
        var sessionOverride: (suspend (PushTargetWorkspace) -> List<RemotePushTarget>)? = null

        fun setReachable(online: Boolean, notifyObservers: Boolean = true) {
            live = live.copy(hosts = live.hosts.map {
                it.copy(online = online, networkGeneration = if (online) it.networkGeneration else it.networkGeneration + 1)
            })
            if (notifyObservers) publish()
        }

        fun switchAccount() { live = PushTargetHosts(account.copy(accountId = "other", epoch = 4)) }

        fun publish() { hosts.value = live }

        override suspend fun agents(host: PushTargetHost): List<PushTargetAgent> {
            reads += "agents:${host.deviceId}"
            return listOf(
                PushTargetAgent(host, "harness", if (host.deviceId == "studio") "DSH" else "Office DSH", "sha256:" + "2".repeat(64)),
                PushTargetAgent(host, "codex", "${host.name} Codex", "sha256:" + "2".repeat(64)),
            )
        }

        override suspend fun workspaces(agent: PushTargetAgent): List<PushTargetWorkspace> {
            reads += "workspaces:${agent.host.deviceId}/${agent.backend}"
            val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(account.origin), account.accountId,
                agent.host.deviceId, BackendId(agent.backend), "work")
            val name = if (agent.name == "DSH") "Work" else "${agent.name} Work"
            return listOf(PushTargetWorkspace(agent, RemoteWorkspace(AgentEndpoint(key, name), "/work"), name))
        }

        override suspend fun sessions(workspace: PushTargetWorkspace): List<RemotePushTarget> {
            val agent = workspace.agent
            reads += "sessions:${agent.host.deviceId}/${agent.backend}/${workspace.id}"
            return sessionOverride?.invoke(workspace) ?: sessionRows(workspace)
        }

        fun sessionRows(workspace: PushTargetWorkspace): List<RemotePushTarget> {
            val agent = workspace.agent
            val hostId = agent.host.deviceId
            if (agent.name == "DSH") return listOf(
                target(hostId, agent.backend, "morning", "Morning"), target(hostId, agent.backend, "evening", "Evening"),
            )
            return listOf(target(hostId, agent.backend, "chat", "${agent.name} Chat"))
        }
    }
}
