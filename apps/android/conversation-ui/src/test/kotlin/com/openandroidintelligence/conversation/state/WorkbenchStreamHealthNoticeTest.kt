package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.MessagePart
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
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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
    @Test fun 补读期间再次断流与超时共用三次额度且耗尽后仍能手动恢复() = runTest {
        val health = MutableStateFlow(StreamHealth.LIVE)
        val detail = MutableStateFlow<ConversationStreamFailure?>(null)
        val attempts = mutableListOf<Long>()
        val initial = ConversationStreamFailure("chat",
            ConversationFailure(ConversationFailureOrigin.LOCAL, "EVENT_DELIVERY_FAILED"),
            sessionNotice = true, canRetry = true, gapSequence = 1)
        val controller = createController(health, detail, UnconfinedTestDispatcher(testScheduler), history = {
            if (detail.value == null) return@createController TimelinePage(emptyList(), null)
            attempts += testScheduler.currentTime
            when (attempts.size) {
                1 -> detail.value = initial.copy(gapSequence = 2)
                2 -> throw java.io.IOException("RPC_TIMEOUT")
                3 -> detail.value = initial.copy(gapSequence = 3)
                else -> detail.value = null
            }
            TimelinePage(emptyList(), null)
        })
        try {
            runCurrent()
            controller.openThread("chat")
            runCurrent()
            detail.value = initial
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(listOf(0L, 250L, 750L), attempts)
            assertEquals(3L, controller.state.value.streamFailureDetail?.gapSequence)
            controller.retryTimeline()
            runCurrent()
            assertEquals(null, controller.state.value.streamFailureDetail)
        } finally { controller.close() }
    }

    @Test fun 会话列表刷新失败保留已有行并在成功后撤回旧提示() = runTest {
        val health = MutableStateFlow(StreamHealth.LIVE)
        val detail = MutableStateFlow<ConversationStreamFailure?>(null)
        var catalogAvailable = true
        val controller = createController(health, detail, UnconfinedTestDispatcher(testScheduler), beforeList = {
            if (!catalogAvailable) throw java.io.IOException("RPC_TIMEOUT")
        })
        try {
            runCurrent()
            catalogAvailable = false
            controller.refreshThreads()
            runCurrent()
            val stale = controller.state.value
            assertEquals("chat", (stale.threads as Loadable.Ready).value.single().id.value)
            assertEquals("THREAD_SYNC_FAILED:RPC_TIMEOUT", stale.notice)
            catalogAvailable = true
            controller.refreshThreads()
            runCurrent()
            assertEquals(null, controller.state.value.notice)
        } finally { controller.close() }
    }

    @Test fun 在线会话的本地事件缺口立即补读并在临时失败后取回漏掉的回复() = runTest {
        val health = MutableStateFlow(StreamHealth.LIVE)
        val detail = MutableStateFlow<ConversationStreamFailure?>(null)
        val attempts = mutableListOf<Long>()
        val controller = createController(health, detail, UnconfinedTestDispatcher(testScheduler), history = { id ->
            if (detail.value == null) return@createController TimelinePage(emptyList(), null)
            assertEquals("chat", id)
            attempts += testScheduler.currentTime
            if (attempts.size < 3) throw java.io.IOException("RPC_TIMEOUT")
            detail.value = null
            val answer = TimelineMessage("recovered", "assistant", listOf(MessagePart.Text("缺失的回复")), 1L,
                "CONFIRMED", ConversationId(id))
            TimelinePage(listOf(answer), null)
        })
        try {
            runCurrent()
            controller.openThread("chat")
            runCurrent()
            detail.value = ConversationStreamFailure("chat",
                ConversationFailure(ConversationFailureOrigin.LOCAL, "EVENT_DELIVERY_FAILED"),
                sessionNotice = true, canRetry = true)
            runCurrent()
            assertEquals(listOf(0L), attempts)
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(listOf(0L, 250L, 750L), attempts)
            val rows = (controller.state.value.timeline as Loadable.Ready).value
            assertEquals("recovered", rows.single().key)
            assertEquals(null, controller.state.value.streamFailureDetail)
        } finally { controller.close() }
    }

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

    @Test
    fun retryPendingDeliveryFailureDoesNotKillStreamHealthOrDetailListeners() = runTest {
        val failures = listOf(
            IllegalStateException("REMOTE_SUBMISSION_NOT_SENT"),
            java.io.IOException("STREAM_OPEN_FAILED"),
        )
        failures.forEach { failure ->
            val health = MutableStateFlow(StreamHealth.CONNECTING)
            val detail = MutableStateFlow<ConversationStreamFailure?>(null)
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            var retries = 0
            val controller = createController(health, detail, dispatcher) {
                retries++
                throw failure
            }
            try {
                runCurrent(); controller.openThread("chat"); runCurrent()
                health.value = StreamHealth.LIVE
                runCurrent()
                assertEquals(1, retries)
                assertEquals(StreamHealth.LIVE, controller.state.value.streamHealth)

                val expectedDetail = ConversationStreamFailure(
                    conversationId = "chat",
                    failure = ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT, message = "连接中断"),
                    sessionNotice = false,
                    canRetry = true,
                )
                health.value = StreamHealth.FAILED
                detail.value = expectedDetail
                runCurrent()
                assertEquals("重试开流失败后健康监听必须仍能收到 FAILED", StreamHealth.FAILED, controller.state.value.streamHealth)
                assertEquals("重试开流失败后错误详情监听必须仍能收到推送", expectedDetail, controller.state.value.streamFailureDetail)
                assertEquals(STREAM_FAILED_NOTICE, controller.state.value.notice)
            } finally { controller.close() }
        }
    }

    private fun kotlinx.coroutines.test.TestScope.createController(
        health: MutableStateFlow<StreamHealth>,
        detail: MutableStateFlow<ConversationStreamFailure?>,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        history: suspend (String) -> TimelinePage = { TimelinePage(emptyList(), null) },
        beforeList: () -> Unit = {},
        onRetryAllPendingDeliveries: suspend () -> Unit = {},
    ): WorkbenchController = WorkbenchController(
        scope = backgroundScope,
        repository = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage {
                beforeList()
                return ConversationPage(listOf(ConversationSummary(ConversationId("chat"), "chat", 1)), null)
            }
            override suspend fun timeline(conversationId: String, page: PageRequest) = history(conversationId)
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation =
                error("只读测试夹具")
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = error("只读测试夹具")
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("只读测试夹具")
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
            override suspend fun retryAllPendingDeliveries() = onRetryAllPendingDeliveries()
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
