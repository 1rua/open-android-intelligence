package com.openandroidintelligence.mobile.push

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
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
import kotlinx.coroutines.flow.MutableStateFlow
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
        assertEquals(listOf("agents:studio", "workspaces:harness"), directory.reads)
        compose.onNodeWithText("Morning").assertDoesNotExist()
        click("Work")
        assertEquals(listOf("agents:studio", "workspaces:harness", "sessions:work"), directory.reads)

        click("Morning")
        click("Evening")
        compose.onNodeWithText("Evening").assertIsSelected()
        val evening = target("studio", "harness", "evening", "Evening")
        assertEquals(setOf(offline.endpoint(), evening.endpoint()), chosen.value)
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

    private fun target(host: String, backend: String, session: String, title: String) = RemotePushTarget(
        account.origin, account.accountId, account.epoch, "phone-client", "sha256:" + "1".repeat(64),
        host, "sha256:" + "2".repeat(64), "phone-host", "sha256:" + "3".repeat(64), backend, "work", session,
        RemotePushTargetNames("Studio", "DSH", "Work", title),
    )

    private inner class FakeDirectory : PushTargetDirectory {
        private val studio = PushTargetHost(account, "studio", "Studio", true)
        override val hosts = MutableStateFlow(PushTargetHosts(account, listOf(studio)))
        val reads = mutableListOf<String>()

        override suspend fun agents(host: PushTargetHost): List<PushTargetAgent> {
            reads += "agents:${host.deviceId}"
            return listOf(PushTargetAgent(host, "harness", "DSH", "sha256:" + "2".repeat(64)))
        }

        override suspend fun workspaces(agent: PushTargetAgent): List<PushTargetWorkspace> {
            reads += "workspaces:${agent.backend}"
            val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(account.origin), account.accountId,
                agent.host.deviceId, BackendId(agent.backend), "work")
            return listOf(PushTargetWorkspace(agent, RemoteWorkspace(AgentEndpoint(key, "Work"), "/work"), "Work"))
        }

        override suspend fun sessions(workspace: PushTargetWorkspace): List<RemotePushTarget> {
            reads += "sessions:${workspace.id}"
            return listOf(target("studio", "harness", "morning", "Morning"), target("studio", "harness", "evening", "Evening"))
        }
    }
}
