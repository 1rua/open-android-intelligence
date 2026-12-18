package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.conversations.HotSwappableAttachmentCoordinator
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class RemoteConnectionMediaTest : RemoteConnectionFixture() {
    @Test
    fun `断网就地重连与跨站发现热升级后历史媒体缓存仍可读且不误退役`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline(workspaceId = "one")
        val backgroundReconnectGate = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection()
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(grace = 100L),
            delayFn = { ms ->
                if (ms >= 60_000L) backgroundReconnectGate.await() else kotlinx.coroutines.delay(ms)
            },
            customScope = coldScope,
            customAccount = coldAccount,
        )
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    coldRuntime.controller.value?.state?.value?.isOnline == true
            }
            val initialController = coldRuntime.controller.value!!
            val mediaPort = WorkbenchController::class.java
                .getDeclaredField("media")
                .apply { isAccessible = true }
                .get(initialController) as HistoricalMediaPort
            val epochBefore = mediaPort.originalEpoch("conv", "att-1")
            assertTrue(epochBefore.isNotBlank())

            // 模拟断网降级 -> 就地重连原地热升级
            coldRuntime.onNetworkLost()
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }
            coldRuntime.reconnectInPlace().join()
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    initialController.state.value.isOnline
            }
            val epochAfterReconnect = mediaPort.originalEpoch("conv", "att-1")
            assertTrue(epochAfterReconnect.isNotBlank())

            // 模拟跨 Host 发现触发原地退网再恢复原通道：媒体缓存句柄依然可用
            coldRuntime.discover(RemoteHostDevice("host-2", "工作站", "linux", "membership", true)).join()
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    initialController.state.value.isOnline
            }
            assertSame(initialController, coldRuntime.controller.value)
            val epochAfterDiscover = mediaPort.originalEpoch("conv", "att-1")
            assertTrue(epochAfterDiscover.isNotBlank())
        } finally {
            backgroundReconnectGate.complete(Unit)
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `建链抛出TimeoutCancellationException时正常降级OFFLINE并复位reconnectingInPlace`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline(workspaceId = "one")
        val backgroundReconnectGate = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            connectTimeoutMillis = 1L
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(attempts = 1),
            delayFn = { ms ->
                if (ms >= 60_000L) backgroundReconnectGate.await() else kotlinx.coroutines.delay(ms)
            },
            customScope = coldScope,
            customAccount = coldAccount,
        )
        val initialController = coldRuntime.controller.value!!
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE &&
                    coldRuntime.agentConnection.value.offlineConfirmed
            }
            assertEquals("CONNECT_TIMEOUT", coldRuntime.agentConnection.value.errorCode)
            assertFalse(coldRuntime.agentConnection.value.reconnectingInPlace)
            assertSame(initialController, coldRuntime.controller.value)

            // 点击就地重试再次超时：必须停留在会话页、给出超时错误码并复位 reconnectingInPlace
            coldRuntime.reconnectInPlace().join()
            assertEquals(AgentConnectionPhase.OFFLINE, coldRuntime.agentConnection.value.phase)
            assertTrue(coldRuntime.agentConnection.value.offlineConfirmed)
            assertFalse(coldRuntime.agentConnection.value.reconnectingInPlace)
            assertEquals("CONNECT_TIMEOUT", coldRuntime.agentConnection.value.errorCode)
            assertSame(initialController, coldRuntime.controller.value)

            // 恢复网络后可再次点击就地重试并成功恢复在线态
            coldAccount.connectTimeoutMillis = null
            coldRuntime.reconnectInPlace().join()
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    !coldRuntime.agentConnection.value.offlineConfirmed &&
                    initialController.state.value.isOnline
            }
            assertFalse(coldRuntime.agentConnection.value.reconnectingInPlace)
        } finally {
            backgroundReconnectGate.complete(Unit)
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `离线订阅HotSwappableAttachmentCoordinator后热升级自动接收VERIFIED`() = runBlocking {
        val hotCoordinator = HotSwappableAttachmentCoordinator()
        val observedStates = CopyOnWriteArrayList<AttachmentState>()
        val observedErrors = CopyOnWriteArrayList<String?>()
        val collectorJob = scope.launch {
            hotCoordinator.observe("draft-1").collect { state ->
                observedStates += state.state
                observedErrors += state.errorMessage
            }
        }
        eventually {
            AttachmentState.RETRYABLE_FAILURE in observedStates &&
                "REMOTE_ATTACHMENT_OFFLINE" in observedErrors
        }

        val onlineFlow = MutableStateFlow(AttachmentDraftState(AttachmentDraftId("draft-1"), AttachmentState.UPLOADING, 0.5f))
        val stubOnline = object : AttachmentDraftCoordinator {
            override fun restoredDrafts(): List<AttachmentDraft> = emptyList()
            override suspend fun prepare(selection: LocalAttachmentSelection) = error("unused")
            override suspend fun armSubmission(draftId: String, revision: Long) = error("unused")
            override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(false)
            override fun observe(draftId: String): Flow<AttachmentDraftState> = onlineFlow
            override fun retry(draftId: String) = Unit
            override suspend fun discard(draftId: String) = Unit
            override suspend fun releaseAfterSubmit(draftId: String) = Unit
            override suspend fun archiveSubmitted(conversationId: String, draftId: String, media: HistoricalMediaPort) = Unit
            override suspend fun ensureSubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort) = Unit
            override suspend fun retrySubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort) = error("unused")
            override fun remoteAttachmentId(draftId: String): String? = null
        }

        try {
            hotCoordinator.attach(stubOnline)
            eventually { AttachmentState.UPLOADING in observedStates }
            onlineFlow.value = AttachmentDraftState(AttachmentDraftId("draft-1"), AttachmentState.VERIFIED, 1.0f)
            eventually { AttachmentState.VERIFIED in observedStates }
        } finally {
            collectorJob.cancelAndJoin()
        }
    }

    @Test
    fun `附件断线期间仍可观察本地校验并丢弃`() = runBlocking {
        val hot = HotSwappableAttachmentCoordinator()
        val local = MutableStateFlow(AttachmentDraftState(AttachmentDraftId("draft-1"), AttachmentState.LOCAL_PREPARING))
        val discarded = mutableListOf<String>()
        val coordinator = object : AttachmentDraftCoordinator {
            override fun restoredDrafts(): List<AttachmentDraft> = emptyList()
            override suspend fun prepare(selection: LocalAttachmentSelection) = error("unused")
            override suspend fun armSubmission(draftId: String, revision: Long) = error("unused")
            override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(false)
            override fun observe(draftId: String): Flow<AttachmentDraftState> = local
            override fun retry(draftId: String) = Unit
            override suspend fun discard(draftId: String) { discarded += draftId }
            override suspend fun releaseAfterSubmit(draftId: String) = Unit
            override suspend fun archiveSubmitted(conversationId: String, draftId: String, media: HistoricalMediaPort) = Unit
            override suspend fun ensureSubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort) = Unit
            override suspend fun retrySubmittedSource(conversationId: String, draftId: String, media: HistoricalMediaPort): AttachmentDraft = error("unused")
            override fun remoteAttachmentId(draftId: String): String? = null
        }
        hot.attach(coordinator)
        hot.detach()
        local.value = AttachmentDraftState(AttachmentDraftId("draft-1"), AttachmentState.VERIFIED)
        assertEquals(AttachmentState.VERIFIED, hot.observe("draft-1").first().state)
        hot.discard("draft-1")
        assertEquals(listOf("draft-1"), discarded)
        assertFalse(hot.isAttached)
    }
}
