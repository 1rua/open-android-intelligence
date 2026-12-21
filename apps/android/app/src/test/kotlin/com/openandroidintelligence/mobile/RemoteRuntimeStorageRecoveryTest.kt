package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Context
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACCOUNT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.agent
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteRuntimeStorageRecoveryTest : RemoteRuntimeRedesignTestSupport() {
    private val preferences get() = context.getSharedPreferences("remote-workspace-selection-v1", Context.MODE_PRIVATE)
    private val primaryAgent = agent(PRIMARY, "harness")

    @Test
    fun truncatedCatalogRecordsFallBackToValidLegacyEndpoint(): Unit = runBlocking {
        val profile = "test-catalog"
        val account = connection.peekRestorableAccount()
        val cache = cache(profile)
        val endpoint = EndpointKey(primaryAgent.origin, ACCOUNT, PRIMARY, primaryAgent.backendId, "cached")
        val workspace = RemoteWorkspace(AgentEndpoint(endpoint, "Cached"), "cached")
        cache.saveAgentWorkspaces(primaryAgent, listOf(workspace))
        corruptCatalog(profile)

        assertNull(cache.loadSavedSelection(account))
        assertTrue(cache.loadDiscoveredAgents(account).isEmpty())
        assertNull(cache.endpointById(account, "malformed"))
        assertEquals(listOf(workspace), cache.loadCachedAgentWorkspaces(primaryAgent))
    }

    @Test
    fun coldStartRestoresAccountAndFetchesCatalogAfterCorruptCache(): Unit = runBlocking {
        openPrimary()
        runtime.hydrateWorkspaces(force = true).finish()
        val profile = requireNotNull(runtime.controller.value).localConversationScope.profileId
        corruptCatalog(profile)

        restartRuntime()
        val restored = awaitAgent { state ->
            state.account?.accountId == ACCOUNT && state.hosts.any { it.deviceId == PRIMARY } && !state.busy
        }
        assertTrue(restored.agents.isEmpty())
        assertNull(runtime.controller.value)

        val workspaceRequest = CompletableDeferred<Unit>()
        connection.workspaceHook = { if (it == PRIMARY) workspaceRequest.complete(Unit) }
        runtime.selectAgent(primaryAgent, initialThreadId = local(MAIN_SESSION)).finish()
        assertTrue(workspaceRequest.isCompleted)
        assertActive(PRIMARY, "harness")
        assertEquals(setOf("one", "two"), runtime.workspaceContext.value.workspaces.map { it.endpoint.key.workspaceId }.toSet())
        val account = connection.peekRestorableAccount()
        assertEquals("one", cache(profile).loadSavedSelection(account)?.endpoint?.key?.workspaceId)
        assertTrue(cache(profile).loadDiscoveredAgents(account).any { it.key == primaryAgent })
        val catalog = Json.parse(requireNotNull(preferences.getString(workspacesKey(profile), null))) as JsonValue.JArray
        assertEquals(2, catalog.items.size)
    }

    @Test
    fun coldStartKeepsSavedWorkspaceWhenAgentCatalogsAreCorrupt(): Unit = runBlocking {
        openPrimary()
        runtime.hydrateWorkspaces(force = true).finish()
        val workspace = requireNotNull(runtime.workspaceContext.value.activeWorkspace)
        val profile = requireNotNull(runtime.controller.value).localConversationScope.profileId
        corruptCatalog(profile, corruptSelection = false)

        restartRuntime()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED && it.activeAgent == primaryAgent }
        runtime.hydrateWorkspaces(force = true).finish()
        val restored = runtime.workspaceContext.value
        assertEquals(workspace, restored.activeWorkspace)
        assertEquals(WorkspaceCatalogPhase.READY, restored.catalogPhase)
        assertEquals(setOf("one", "two"), restored.workspaces.map { it.endpoint.key.workspaceId }.toSet())
    }

    @Test
    fun catalogLoadUsesDefaultOrderForCorruptOrganization(): Unit = runBlocking {
        openPrimary()
        val sibling = runtime.workspaceContext.value.workspaces.single { it.endpoint.key.workspaceId == "two" }.endpoint.key
        val scope = requireNotNull(runtime.controller.value).localConversationScope.copy(gatewayId = runtime.endpointId(sibling))
        val documentScope = "native-conversation-organization-v1:" + Json.canonical(
            Json.of(listOf(scope.profileId, scope.gatewayId, scope.accountId, scope.installId)),
        )
        EncryptedDocuments(context, documentScope, key).write(scope.gatewayId, "{\"sortMode\":\"\\u12".encodeToByteArray())
        assertThrows(JsonError::class.java) { runtime.readLocalOrganization(scope) }

        runtime.hydrateWorkspaces(force = true).finish()
        val state = runtime.workspaceContext.value
        assertEquals(WorkspaceCatalogPhase.READY, state.catalogPhase)
        assertEquals(ConversationOrganization(), state.organizationsByWorkspace[sibling])
        val warning = ShadowLog.getLogsForTag("RemoteRuntime").last { it.msg.startsWith("WORKSPACE_ORGANIZATION_READ_FAILED") }
        assertNull(warning.throwable)
        assertEquals("WORKSPACE_ORGANIZATION_READ_FAILED:JsonError", warning.msg)
        assertThrows(JsonError::class.java) { runtime.readLocalOrganization(scope) }
    }

    @Test
    fun cancellationDuringOrganizationReadCancelsCatalogLoad(): Unit = runBlocking {
        openPrimary()
        runtime.hydrateWorkspaces(force = true).finish()
        val cancelled = CancellationException("ORGANIZATION_READ_CANCELLED")
        keyCreationHook = { throw cancelled }
        try {
            val hydration = runtime.hydrateWorkspaces(force = true)
            val outcome = CompletableDeferred<Throwable?>()
            hydration.invokeOnCompletion { outcome.complete(it) }
            val failure = withTimeout(TEST_TIMEOUT) { outcome.await() }
            assertTrue(failure is CancellationException)
            assertEquals(cancelled.message, failure?.message)
            assertTrue(hydration.isCancelled)
            assertNull(runtime.workspaceContext.value.catalogErrorCode)
        } finally {
            keyCreationHook = {}
        }
        runtime.hydrateWorkspaces(force = true).finish()
        assertEquals(WorkspaceCatalogPhase.READY, runtime.workspaceContext.value.catalogPhase)
    }

    private fun cache(profile: String) = RemoteWorkspaceCatalogCache(preferences, { profile }, runtime::endpointId)

    private fun workspacesKey(profile: String) = "agent-workspaces:$profile:$ACCOUNT:$PRIMARY:harness"

    private fun corruptCatalog(profile: String, corruptSelection: Boolean = true) {
        val editor = preferences.edit()
        if (corruptSelection) editor.putString("selection:$profile:$ACCOUNT", "[\"\\u")
        assertTrue(editor
            .putString(workspacesKey(profile), "[[\"\\u1")
            .putString("agents:$profile:$ACCOUNT", "[[\"\\u12")
            .putString("endpoint:$profile:$ACCOUNT:malformed", "[\"\\u123")
            .commit())
    }
}
