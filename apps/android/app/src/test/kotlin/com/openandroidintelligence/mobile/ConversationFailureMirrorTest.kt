package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.HotSwappableConversationRepository
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import java.io.File
import java.io.IOException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ConversationFailureMirrorTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val scope = ConversationScope("failure_profile", "https://failure.example", "failure_account", "failure_install")
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 23 }, "AES")
        override fun delete() = Unit
    }
    private val conversation = ConversationId("conv_a")
    private val client = ClientMessageId("client_a")
    private val remote = ConversationFailure(
        ConversationFailureOrigin.REMOTE,
        code = "RATE_LIMIT",
        message = "模型返回 HTTP 429",
        reason = "请求过于频繁",
        details = "限制：每分钟 20 次\n窗口：60 秒",
        rawText = "Provider 429: private-fragment\nsecond line\n ",
    )

    @Test fun failureStatusRoundTripsAndLateDetailCannotBeReplacedByOlderOrGenericReceipts() = runBlocking {
        val mirror = open()
        try {
            mirror.saveSendAtoms(conversation.value, listOf(LocalSendAtom(conversation, client,
                listOf(MessagePart.Text("问题")), 1L, messageId = "question")))
            mirror.applyAndCommit(status(2, AgentMessageStatus.FAILED))
            mirror.applyAndCommit(status(2, AgentMessageStatus.FAILED, remote))
            mirror.applyAndCommit(status(3, AgentMessageStatus.FAILED))
            mirror.applyAndCommit(status(1, AgentMessageStatus.DELIVERED))
            mirror.applyAndCommit(status(7, AgentMessageStatus.FAILED, remote.copy(message = "其他轮次"))
                .copy(generationId = "gen_other"))
        } finally {
            mirror.closeStore()
        }
        val reopened = open()
        try {
            val row = OfflineMirrorRepository(reopened).timeline(conversation.value, PageRequest()).messages.single()
            assertEquals(AgentMessageStatus.FAILED.wireValue, row.state)
            assertEquals(remote, row.failure)
            assertEquals(remote, reopened.loadSendAtoms(conversation.value).single().failure)

            // 较新的权威状态可结算这条发送记录，历史详情不会粘到非失败状态上。
            reopened.applyAndCommit(status(4, AgentMessageStatus.COMPLETED))
            val completed = OfflineMirrorRepository(reopened).timeline(conversation.value, PageRequest()).messages.single()
            assertEquals(AgentMessageStatus.COMPLETED.wireValue, completed.state)
            assertNull(completed.failure)
            assertNull(reopened.loadSendAtoms(conversation.value).single().failure)
        } finally {
            reopened.closeStore()
        }
    }

    @Test fun verifiedEmptyFailureRowAndPartialAnswerSurviveLateSnapshotAndOfflineReopen() = runBlocking {
        val partial = assistant("partial", "gen_a", "STREAMING", 1, text = "已收到的正文")
        val error = assistant("error", "gen_a", AgentMessageStatus.FAILED.wireValue, 2, failure = remote)
        val stale = assistant("partial", "gen_a", "STREAMING", 3, text = "迟到的旧正文")
        val otherTurn = assistant("other", "gen_b", "STREAMING", 4, text = "下一轮")
        val mirror = open()
        try {
            val host = FailureHost(
                TimelinePage(listOf(stale.copy(contentRevision = 8L), error.copy(
                    failure = ConversationFailure(ConversationFailureOrigin.UNKNOWN), contentRevision = 9L,
                )), null),
                listOf(upsert(partial), upsert(error), upsert(stale), upsert(otherTurn)),
            )
            val online = MirroredConversationRepository(host, mirror, streamingPersistIntervalMillis = 0)
            val delivered = online.observeEvents(scope).toList().filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            assertEquals(listOf("partial", "error", "other"), delivered.map { it.message.id })
            assertEquals(remote, delivered.single { it.message.id == "error" }.message.failure)
            val refreshed = online.timeline(conversation.value, PageRequest())
            assertEquals(remote, refreshed.messages.single { it.id == "error" }.failure)
        } finally {
            mirror.closeStore()
        }

        val reopened = open()
        val otherScope = open(scope.copy(accountId = "other_account"))
        try {
            val restored = OfflineMirrorRepository(reopened).timeline(conversation.value, PageRequest()).messages.associateBy { it.id }
            assertEquals(remote, restored.getValue("error").failure)
            assertTrue(restored.getValue("error").parts.isEmpty())
            assertEquals("CONFIRMED", restored.getValue("partial").state)
            assertEquals(listOf(MessagePart.Text("已收到的正文")), restored.getValue("partial").parts)
            assertEquals("STREAMING", restored.getValue("other").state)
            val sameGenerationElsewhere = partial.copy(conversationId = ConversationId("conv_b"))
            reopened.applyAndCommit(upsert(sameGenerationElsewhere))
            otherScope.applyAndCommit(upsert(partial))
            assertEquals("STREAMING", reopened.loadTimeline("conv_b")!!.messages.single().state)
            assertEquals("STREAMING", otherScope.loadTimeline(conversation.value)!!.messages.single().state)
            assertEquals(remote, restored.getValue("error").failure)
            assertTrue(File(context.noBackupFilesDir, "conversation-mirror").walkTopDown().filter { it.isFile }
                .none { it.readBytes().decodeToString().contains("private-fragment") })
        } finally {
            reopened.closeStore()
            otherScope.closeStore()
        }
    }

    @Test fun failureReceiptBeforeAnyAssistantRowClosesOnlyItsOwnGeneration() = runBlocking {
        val mirror = open()
        try {
            mirror.applyAndCommit(status(2, AgentMessageStatus.FAILED, remote))
            mirror.applyAndCommit(upsert(assistant("stale", "gen_a", "STREAMING", 3, text = "迟到的流式帧")))
            mirror.applyAndCommit(upsert(assistant("other", "gen_b", "STREAMING", 4, text = "不同轮次")))
            val rows = OfflineMirrorRepository(mirror).timeline(conversation.value, PageRequest()).messages
            assertEquals(listOf("other"), rows.map { it.id })
            assertEquals("STREAMING", rows.single().state)
        } finally {
            mirror.closeStore()
        }
    }

    @Test fun oldTimelineAndStatusWithoutFailureFieldsStillLoad() = runBlocking {
        val documentScope = "conversation-mirror-v1:" + Json.canonical(Json.of(
            listOf(scope.profileId, scope.gatewayId, scope.accountId, scope.installId),
        ))
        val old = EncryptedDocuments(context, documentScope, key)
        old.write("timeline:conv_a", Json.canonical(Json.of(mapOf("messages" to listOf(mapOf(
            "id" to "question", "sender" to "user", "parts" to listOf(mapOf("type" to "text", "text" to "旧版消息")),
            "timestamp" to 1L, "state" to "CONFIRMED", "bodyOrigin" to "REMOTE_VISIBLE",
        ))))).encodeToByteArray())
        old.write("message-status:conv_a:question", Json.canonical(Json.of(mapOf(
            "status" to "failed", "revision" to 2L, "errorCode" to "AGENT_REQUEST_FAILED",
        ))).encodeToByteArray())
        val mirror = open()
        try {
            val row = OfflineMirrorRepository(mirror).timeline(conversation.value, PageRequest()).messages.single()
            assertEquals(listOf(MessagePart.Text("旧版消息")), row.parts)
            assertEquals("failed", row.state)
            assertEquals("AGENT_REQUEST_FAILED", row.errorCode)
            assertNull(row.failure)
        } finally {
            mirror.closeStore()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun observationFailureIsForwardedAndClearedWhenOnlineIdentityChanges() = runTest {
        val mirror = open()
        try {
            val hostA = FailureHost()
            val hostB = FailureHost()
            val hot = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), backgroundScope)
            val repoA = MirroredConversationRepository(hostA, mirror)
            val repoB = MirroredConversationRepository(hostB, mirror)
            val failureA = ConversationStreamFailure("conv_a", remote)
            val failureB = ConversationStreamFailure("conv_b", ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT))

            hot.attachOnline(repoA)
            runCurrent()
            hostA.streamFailureDetail.value = failureA
            runCurrent()
            assertEquals(failureA, repoA.streamFailureDetail.first())
            assertEquals(failureA, hot.streamFailureDetail.first())

            hot.attachOnline(repoB)
            assertNull(hot.streamFailureDetail.first())
            hostA.streamFailureDetail.value = failureA.copy(conversationId = "conv_old")
            hostB.streamFailureDetail.value = failureB
            runCurrent()
            assertEquals(failureB, hot.streamFailureDetail.first())

            hostB.streamFailureDetail.value = null
            runCurrent()
            assertNull(hot.streamFailureDetail.first())
            hostB.streamFailureDetail.value = failureB
            runCurrent()
            hot.detachOnline()
            assertNull(hot.streamFailureDetail.first())
            hostB.streamFailureDetail.value = failureB.copy(conversationId = "conv_detached")
            runCurrent()
            assertNull(hot.streamFailureDetail.first())
        } finally {
            mirror.closeStore()
        }
    }

    @Test fun `纯上下文回执对展示不可见但重试不得据此重发`() = runTest {
        val mirror = open()
        val hot = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), backgroundScope)
        val remote = object : FailureHost(), MessageOutcomeQuery {
            override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId) =
                MessageReceipt.Found(TimelineMessage("hidden", "user", listOf(MessagePart.Text("<system-reminder>内部</system-reminder>")),
                    1, "CONFIRMED", conversation, clientMessageId = clientMessageId))
        }
        try {
            hot.attachOnline(MirroredConversationRepository(remote, mirror))
            assertNull(hot.queryMessage(conversation.value, client))
            assertTrue(runCatching { hot.queryForRetry(conversation.value, client) }.exceptionOrNull() is IOException)
        } finally {
            hot.detachOnline()
            mirror.closeStore()
        }
    }

    @Test fun `点击后通道已经解绑时明确告知当前消息尚未派发`() = runTest {
        val mirror = open()
        val hot = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), backgroundScope)
        try {
            hot.attachOnline(MirroredConversationRepository(FailureHost(), mirror))
            hot.detachOnline()
            val cause = runCatching { hot.submitMessage(conversation.value, OutgoingMessage(client, "原文")) }.exceptionOrNull()
            assertTrue(cause is IOException && cause is ConfirmedUnsentFailure && cause.confirmedNotDelivered)
        } finally {
            mirror.closeStore()
        }
    }

    @Test fun `离线或不支持查询不能冒充原请求不存在且重连后只采信实际查询`() = runTest {
        val mirror = open()
        val hot = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), backgroundScope)
        val client = ClientMessageId("original")
        val remote = object : FailureHost(), MessageOutcomeQuery {
            override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId): MessageReceipt {
                assertEquals(client, clientMessageId)
                return MessageReceipt.NotFound
            }
        }
        try {
            hot.attachOnline(MirroredConversationRepository(remote, mirror))
            hot.detachOnline()
            assertTrue(runCatching { hot.queryForRetry(conversation.value, client) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { hot.queryMessage(conversation.value, client) }.exceptionOrNull() is IOException)
            hot.attachOnline(MirroredConversationRepository(FailureHost(), mirror))
            assertTrue(runCatching { hot.queryForRetry(conversation.value, client) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { hot.queryMessage(conversation.value, client) }.exceptionOrNull() is IOException)
            hot.attachOnline(MirroredConversationRepository(remote, mirror))
            assertNull(hot.queryForRetry(conversation.value, client))
            assertNull(hot.queryMessage(conversation.value, client))
            val superseded = object : FailureHost(), MessageOutcomeQuery {
                override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId): MessageReceipt {
                    hot.detachOnline()
                    hot.attachOnline(MirroredConversationRepository(remote, mirror))
                    return MessageReceipt.NotFound
                }
            }
            hot.attachOnline(MirroredConversationRepository(superseded, mirror))
            assertTrue(runCatching { hot.queryForRetry(conversation.value, client) }.exceptionOrNull() is IOException)
            hot.attachOnline(MirroredConversationRepository(superseded, mirror))
            assertTrue(runCatching { hot.queryMessage(conversation.value, client) }.exceptionOrNull() is IOException)
        } finally {
            hot.detachOnline()
            mirror.closeStore()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `热切换仓库在工作台处理事件前不得确认交付`() = runTest {
        // 与收件方共用测试时钟，runCurrent 也要推进独立的镜像读取队列。
        val mirror = EncryptedConversationMirror(context, scope, key, StandardTestDispatcher(testScheduler))
        val hot = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), backgroundScope)
        val approval = VerifiedConversationEvent.ApprovalTextFallback(
            "approval", 1L, conversation, ApprovalId("pending"), "pwd", "查看当前目录",
        )
        val received = CompletableDeferred<VerifiedConversationEvent>()
        val finish = CompletableDeferred<Unit>()
        val collector = backgroundScope.launch {
            hot.observeEvents(scope).collect { event ->
                received.complete(event)
                finish.await()
            }
        }
        try {
            hot.attachOnline(MirroredConversationRepository(
                FailureHost(events = listOf(approval)), mirror, eventCommitsByDelegate = true,
            ))
            runCurrent()
            assertTrue("已连接的工作台应收到宿主审批", received.isCompleted)
            assertEquals(approval, received.await())

            val committed = backgroundScope.launch { hot.awaitPendingEventCommits() }
            runCurrent()
            assertFalse("工作台仍在处理，仓库不能提前确认交付", committed.isCompleted)
            finish.complete(Unit)
            runCurrent()
            assertTrue(committed.isCompleted)
        } finally {
            collector.cancelAndJoin()
            hot.detachOnline()
            mirror.closeStore()
        }
    }

    private fun open(accountScope: ConversationScope = scope) = EncryptedConversationMirror(context, accountScope, key)

    private fun status(revision: Long, status: AgentMessageStatus, failure: ConversationFailure? = null) =
        VerifiedConversationEvent.MessageStatus("status_${revision}_${failure != null}", revision, conversation, "question", client,
            status, revision, AgentMessageErrorCode.AGENT_REQUEST_FAILED.takeIf { status == AgentMessageStatus.FAILED }, "gen_a", failure)

    private fun assistant(id: String, generation: String, state: String, revision: Long, text: String? = null, failure: ConversationFailure? = null) =
        TimelineMessage(id, "assistant", listOfNotNull(text?.let { MessagePart.Text(it) }), revision, state, conversation,
            generationId = generation, contentRevision = revision, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, failure = failure)

    private fun upsert(row: TimelineMessage) = VerifiedConversationEvent.TimelineUpsert(
        "event_${row.id}_${row.contentRevision}", row.timestamp, checkNotNull(row.contentRevision), row,
    )

    private open class FailureHost(
        private val page: TimelinePage = TimelinePage(emptyList(),null),
        private val events: List<VerifiedConversationEvent> = emptyList(),
    ) : ConversationRepository, GenerationTracker, StreamHealthSource {
        override val generationId = MutableStateFlow<String?>(null)
        override val streamHealth = MutableStateFlow(StreamHealth.LIVE)
        override val streamFailureDetail = MutableStateFlow<ConversationStreamFailure?>(null)
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun timeline(conversationId: String, page: PageRequest) = this.page
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation = error("测试不创建会话")
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = error("测试不发送消息")
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("测试不发送批次")
        override fun observeEvents(scope: ConversationScope) = flowOf(*events.toTypedArray())
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
