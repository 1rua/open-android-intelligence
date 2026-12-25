package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamHealthSource
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证会话级业务拒绝不会误报为实时通道断开。 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchStreamHealthNoticeTest {
    @Test
    fun sessionNoticeBeforeStreamFailedDoesNotWriteStreamFailedNotice() = runTest {
        val health = MutableStateFlow(StreamHealth.LIVE)
        val detail = MutableStateFlow<ConversationStreamFailure?>(null)
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val controller = createController(health, detail, dispatcher)
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            detail.value = ConversationStreamFailure(
                conversationId = "chat",
                failure = ConversationFailure(ConversationFailureOrigin.REMOTE, "INVALID_MESSAGE", "消息内容无效"),
                sessionNotice = true,
                canRetry = true,
            )
            runCurrent()
            health.value = StreamHealth.FAILED
            runCurrent()
            assertNotEquals("会话级业务拒绝不得写入通道断开提示", STREAM_FAILED_NOTICE, controller.state.value.notice)
        } finally { controller.close() }
    }

    @Test
    fun sessionNoticeArrivingAfterStreamFailedClearsMisleadingDisconnectNotice() = runTest {
        val health = MutableStateFlow(StreamHealth.LIVE)
        val detail = MutableStateFlow<ConversationStreamFailure?>(null)
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val controller = createController(health, detail, dispatcher)
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            health.value = StreamHealth.FAILED
            runCurrent()
            assertEquals(STREAM_FAILED_NOTICE, controller.state.value.notice)
            detail.value = ConversationStreamFailure(
                conversationId = "chat",
                failure = ConversationFailure(ConversationFailureOrigin.REMOTE, "INVALID_MESSAGE", "消息内容无效"),
                sessionNotice = true,
                canRetry = true,
            )
            runCurrent()
            assertNotEquals("收到会话级业务拒绝后应撤回误报的通道断开提示", STREAM_FAILED_NOTICE, controller.state.value.notice)
        } finally { controller.close() }
    }

    @Test
    fun realTransportFailureStillWritesStreamFailedNotice() = runTest {
        val health = MutableStateFlow(StreamHealth.LIVE)
        val detail = MutableStateFlow<ConversationStreamFailure?>(null)
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val controller = createController(health, detail, dispatcher)
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            detail.value = ConversationStreamFailure(
                conversationId = "chat",
                failure = ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT, message = "连接断开"),
                sessionNotice = false,
                canRetry = true,
            )
            runCurrent()
            health.value = StreamHealth.FAILED
            runCurrent()
            assertEquals(STREAM_FAILED_NOTICE, controller.state.value.notice)
        } finally { controller.close() }
    }

    @Test
    fun steeringCapabilityPropagatesAndLegacySevenArgUpdatePreservesIt() = runTest {
        val health = MutableStateFlow(StreamHealth.LIVE)
        val detail = MutableStateFlow<ConversationStreamFailure?>(null)
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val controller = createController(health, detail, dispatcher)
        try {
            runCurrent()
            assertTrue("默认保持向后兼容为支持引导", controller.state.value.steeringSupported)
            controller.updateRemoteCapabilities(
                online = true, send = true, delete = false, archive = false,
                rename = false, approvals = false, unarchive = false, steer = false,
            )
            assertFalse(controller.state.value.steeringSupported)
            // 旧 7 参调用变更其他能力时不能将 steer=false 错误重置为 true
            controller.updateRemoteCapabilities(
                online = true, send = true, delete = false, archive = true,
                rename = false, approvals = false, unarchive = false,
            )
            assertFalse(controller.state.value.steeringSupported)
            controller.updateRemoteCapabilities(
                online = true, send = true, delete = false, archive = true,
                rename = false, approvals = false, unarchive = false, steer = true,
            )
            assertTrue(controller.state.value.steeringSupported)
        } finally { controller.close() }
    }

    private fun kotlinx.coroutines.test.TestScope.createController(
        health: MutableStateFlow<StreamHealth>,
        detail: MutableStateFlow<ConversationStreamFailure?>,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): WorkbenchController = WorkbenchController(
        scope = backgroundScope,
        repository = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
                ConversationPage(listOf(ConversationSummary(ConversationId("chat"), "chat", 1)), null)
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation =
                error("只读测试夹具")
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = error("只读测试夹具")
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("只读测试夹具")
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        },
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("synthetic"), emptyList())
        },
        scopeFactory = { ConversationScope("profile", "gateway", "account", "install") },
        streamHealthSource = object : StreamHealthSource {
            override val streamHealth = health
            override val streamFailureDetail = detail
        },
        mediaDispatcher = dispatcher,
        persistenceDispatcher = dispatcher,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )
}
