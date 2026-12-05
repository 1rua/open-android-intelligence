package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkbenchLocalFirstTest {
    private val account = ConversationScope("profile", "core", "account", "install")
    private val savedThread = ConversationSummary(ConversationId("cached"), "已保存的会话", 1)

    @Test fun anOnlineAgentWithoutSendCapabilityKeepsItsOnlineStatusAndTheUnsentDraft() = runTest {
        val controller = WorkbenchController(backgroundScope, Host(), catalog, { account }, restoreLastThread = false)
        try {
            runCurrent()
            controller.editDraft("保留尚未发送的草稿")
            controller.updateRemoteCapabilities(online = true, send = false, delete = false, archive = false, rename = false, approvals = false)
            assertTrue("缺少发送能力不等于 Agent 离线", controller.state.value.isOnline)
            assertFalse(controller.state.value.sendSupported)
            assertFalse(controller.state.value.canSend)
            assertEquals("保留尚未发送的草稿", controller.state.value.draft)
            controller.updateRemoteCapabilities(online = false, send = true, delete = false, archive = false, rename = false, approvals = false)
            assertFalse(controller.state.value.isOnline)
            assertFalse(controller.state.value.canSend)
            assertEquals("保留尚未发送的草稿", controller.state.value.draft)
        } finally { controller.close() }
    }

    @Test fun aNonAuthoritativeEmptyListCannotEraseTheReadableLocalList() = runTest {
        val store = MemoryStore(WorkbenchCheckpoint(listOf(savedThread), null, "", emptyList(), emptyMap(),
            "", 0, emptyList(), null, emptySet(), emptySet()))
        val host = Host().apply { conversations = ConversationPage(emptyList(), null, authoritative = false) }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = store,
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            assertEquals(listOf("cached"), (controller.state.value.threads as Loadable.Ready).value.map { it.id.value })
            runCurrent()
            assertEquals("非权威空结果不得擦除可读镜像", listOf("cached"),
                (controller.state.value.threads as? Loadable.Ready)?.value.orEmpty().map { it.id.value })
        } finally { controller.close() }
    }

    @Test fun returningToAnAlreadyReadConversationPublishesMemoryBeforeAnyIo() = runTest {
        val host = Host().apply {
            conversations = ConversationPage(listOf("a", "b").map { ConversationSummary(ConversationId(it), it, 1) }, null)
            messages["a"] = listOf(TimelineMessage("user-a", "user", listOf(MessagePart.Text("会话 A 的内容")), 1,
                conversationId = ConversationId("a")))
            messages["b"] = listOf(TimelineMessage("user-b", "user", listOf(MessagePart.Text("会话 B 的内容")), 2,
                conversationId = ConversationId("b")))
        }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = MemoryStore(null),
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            controller.openThread("a"); runCurrent()
            assertEquals("会话 A 的内容", (controller.state.value.timeline as Loadable.Ready).value.single().text)
            controller.openThread("b"); runCurrent()
            host.historyGate = CompletableDeferred()
            controller.openThread("a")
            assertEquals("内存命中不能先发布 Loading 或等待 IO", listOf("会话 A 的内容"),
                (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().map { it.text })
            assertFalse(host.historyGate!!.isCompleted)
        } finally { host.historyGate?.complete(Unit); controller.close() }
    }

    @Test fun localListWithoutACheckpointIsReadableBeforeAgentDiscovery() = runTest {
        val store = MemoryStore(null).apply { localConversations = ConversationPage(listOf(savedThread), null, authoritative = false) }
        val controller = WorkbenchController(backgroundScope, Host(), catalog, { account }, persistence = store,
            restoreLastThread = false, canReadConversations = { false }, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            assertEquals("本地列表不能依赖远端 Agent 发现", listOf("cached"),
                (controller.state.value.threads as? Loadable.Ready)?.value.orEmpty().map { it.id.value })
        } finally { controller.close() }
    }

    @Test fun anUnavailableAgentKeepsTheDraftReadableButCannotAcceptASend() = runTest {
        val controller = WorkbenchController(backgroundScope, Host(), catalog, { account }, restoreLastThread = false)
        try {
            runCurrent()
            controller.editDraft("离线时保留的草稿")
            controller.setRemoteConversationOnline(false)
            assertFalse("在线 Core 不能冒充可投递的 Agent", controller.state.value.canSend)
            controller.sendDraft()
            assertEquals("离线时保留的草稿", controller.state.value.draft)
            controller.setRemoteConversationOnline(true)
            assertTrue(controller.state.value.canSend)
        } finally { controller.close() }
    }

    @Test fun `冷开历史失败时新消息和受理回执仍可见`() = runTest {
        val historyRow = historyMessage("cached", "partial", "部分旧记录")
        val store = MemoryStore(null).apply {
            cachedTimelines["cached"] = TimelinePage(listOf(historyRow), null, hasCompleteHistory = false)
        }
        val host = Host().apply { historyFailure = "HISTORY_INCOMPLETE" }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = store,
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler),
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        try {
            runCurrent(); controller.openThread("cached"); runCurrent()
            assertEquals(Loadable.Failed("HISTORY_INCOMPLETE", isHistoryReadFailure = true), controller.state.value.timeline)
            controller.editDraft("本次发送"); controller.sendDraft()
            val optimistic = (controller.state.value.displayedTimeline as Loadable.Ready).value.single()
            assertTrue(optimistic.pendingAcceptance)
            assertEquals("本次发送", optimistic.text)
            runCurrent()
            val acceptedState = controller.state.value
            assertEquals(listOf("本次发送"), host.sent.map { it.text })
            assertEquals("", acceptedState.draft)
            assertEquals(Loadable.Failed("HISTORY_INCOMPLETE", isHistoryReadFailure = true), acceptedState.timeline)
            val accepted = (acceptedState.displayedTimeline as Loadable.Ready).value.single()
            assertEquals("本次发送", accepted.text)
            assertEquals(optimistic.clientMessageId, accepted.clientMessageId)
            assertFalse(accepted.pendingAcceptance)

            host.historyFailure = null
            host.messages["cached"] = listOf(historyRow, historyMessage("cached", "latest", "最新历史"))
            controller.retryTimeline(); runCurrent()
            val recovered = controller.state.value
            assertTrue(recovered.openingSubmissionRows.isEmpty())
            assertEquals(setOf("部分旧记录", "最新历史", "本次发送"),
                (recovered.timeline as Loadable.Ready).value.map { it.text }.toSet())
        } finally { controller.close() }
    }

    @Test fun `不可见的不完整历史不恢复流式轮次`() = runTest {
        val partial = historyMessage("cached", "old-stream", "未收齐的旧回复")
            .copy(state = "STREAMING", generationId = "old-turn")
        val store = MemoryStore(null).apply {
            cachedTimelines["cached"] = TimelinePage(listOf(partial), null, hasCompleteHistory = false)
        }
        val remoteReadGate = CompletableDeferred<Unit>()
        val host = Host().apply {
            historyGate = remoteReadGate
            historyFailure = "HISTORY_INCOMPLETE"
        }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = store,
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent(); controller.openThread("cached"); runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            remoteReadGate.complete(Unit); runCurrent()
            assertEquals(Loadable.Failed("HISTORY_INCOMPLETE", isHistoryReadFailure = true), controller.state.value.timeline)
            assertEquals(GenerationState.IDLE, controller.state.value.generation)

            controller.setRemoteConversationOnline(false); runCurrent()
            assertTrue((controller.state.value.timeline as Loadable.Ready).value.single().isStreaming)
            assertEquals(GenerationState.RUNNING, controller.state.value.generation)
        } finally { remoteReadGate.complete(Unit); controller.close() }
    }

    @Test fun `冷开宿主未返回历史时显示部分记录且不恢复旧轮次`() = runTest {
        val partial = historyMessage("cached", "partial", "尚未补齐的旧回复")
            .copy(state = "STREAMING", generationId = "old-turn")
        val store = MemoryStore(null).apply {
            cachedTimelines["cached"] = TimelinePage(listOf(partial), null, hasCompleteHistory = false)
        }
        var reply = CompletableDeferred<TimelinePage>()
        val host = Host().apply { readPage = { id, _ -> if (id == "cached") reply.await() else TimelinePage(emptyList(), null) } }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = store,
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent(); controller.openThread("cached"); runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            reply.completeExceptionally(IllegalStateException("REMOTE_HISTORY_NOT_RETURNED")); runCurrent()
            val fallback = controller.state.value
            assertEquals(listOf("尚未补齐的旧回复"), (fallback.displayedTimeline as? Loadable.Ready)?.value?.map { it.text })
            assertEquals("local", fallback.timelineDataSource)
            assertEquals("HISTORY_SYNC_FAILED:REMOTE_HISTORY_NOT_RETURNED", fallback.notice)
            assertEquals(GenerationState.IDLE, fallback.generation)
            assertFalse((fallback.displayedTimeline as Loadable.Ready).value.single().isStreaming)

            reply = CompletableDeferred()
            controller.retryTimeline(); runCurrent()
            assertEquals(2, host.fullHistoryReads)
            assertEquals(GenerationState.IDLE, controller.state.value.generation)
            assertEquals(fallback.displayedTimeline, controller.state.value.displayedTimeline)
            controller.openThread("other"); runCurrent()
            controller.openThread("cached"); runCurrent()
            assertEquals("部分记录不能作为完整内存快照复用", Loadable.Loading, controller.state.value.timeline)
        } finally { controller.close() }
    }

    @Test fun `历史重试失败保留当前会话实时诊断且不会提前显示旧诊断`() = runTest {
        fun failureRow(conversation: String, id: String, detail: String) = TimelineMessage(
            id, "assistant", emptyList(), 1, state = "FAILED", conversationId = ConversationId(conversation),
            generationId = id, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            failure = ConversationFailure(ConversationFailureOrigin.REMOTE, message = detail),
        )
        val old = failureRow("cached", "old", "镜像里的旧错误")
        val replay = failureRow("cached", "replay", "历史补帧里的旧错误")
        val other = failureRow("other", "other", "另一个会话的错误")
        val live = failureRow("cached", "live", "同会话的实时错误")
        val receipt = ConversationFailure(ConversationFailureOrigin.REMOTE, message = "另一轮的失败回执")
        val store = MemoryStore(null).apply {
            cachedTimelines["cached"] = TimelinePage(listOf(old), null, hasCompleteHistory = false)
        }
        val remoteReadGate = CompletableDeferred<Unit>()
        val host = Host().apply {
            historyGate = remoteReadGate
            historyFailure = "HISTORY_INCOMPLETE"
        }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = store,
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        fun assertOnlyLiveFailures() {
            val entries = (controller.state.value.displayedTimeline as Loadable.Ready).value
            assertEquals(2, entries.size)
            assertTrue(entries.all { it.failureDiagnostic })
            assertEquals(setOf(live.failure, receipt), entries.map { it.failure }.toSet())
        }
        try {
            runCurrent(); controller.openThread("cached"); runCurrent()
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("replay", 1, 1, replay, StreamPresentationOrigin.SNAPSHOT))
            host.events.emit(VerifiedConversationEvent.TimelineUpsert("other", 1, 1, other, StreamPresentationOrigin.LIVE))
            runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.displayedTimeline)

            host.events.emit(VerifiedConversationEvent.TimelineUpsert("live", 2, 2, live, StreamPresentationOrigin.LIVE))
            host.events.emit(VerifiedConversationEvent.MessageStatus(
                "receipt", 3, ConversationId("cached"), "user-with-receipt", ClientMessageId("receipt-client"),
                AgentMessageStatus.FAILED, 2, AgentMessageErrorCode.AGENT_UNAVAILABLE, "receipt-turn", receipt,
            ))
            runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            assertOnlyLiveFailures()
            remoteReadGate.complete(Unit); runCurrent()
            controller.retryTimeline(); runCurrent()
            assertEquals(Loadable.Failed("HISTORY_INCOMPLETE", isHistoryReadFailure = true), controller.state.value.timeline)
            assertEquals(2, host.fullHistoryReads)
            assertOnlyLiveFailures()

            host.historyFailure = null
            host.messages["cached"] = listOf(old, replay, live)
            controller.retryTimeline(); runCurrent()
            val complete = (controller.state.value.timeline as Loadable.Ready).value
            assertTrue(controller.state.value.openingSubmissionRows.isEmpty())
            assertEquals(setOf(old.failure, replay.failure, live.failure, receipt), complete.map { it.failure }.toSet())
            assertEquals(4, complete.count { it.failureDiagnostic })
        } finally { remoteReadGate.complete(Unit); controller.close() }
    }

    @Test fun `启动恢复不发布也不缓存尚未收齐的历史`() = runTest {
        val partial = historyMessage("cached", "partial", "部分旧记录")
        val full = historyMessage("cached", "full", "最新历史")
        val store = MemoryStore(WorkbenchCheckpoint(listOf(savedThread), "cached", "缓存", listOf(partial),
            emptyMap(), "保留的草稿", 1, emptyList(), null, emptySet(), emptySet(), draftExplicit = true)).apply {
            cachedTimelines["cached"] = TimelinePage(listOf(partial), null, hasCompleteHistory = false)
        }
        val lastPage = CompletableDeferred<TimelinePage>()
        val host = Host().apply {
            readPage = { thread, page ->
                when {
                    thread != "cached" -> TimelinePage(emptyList(), null)
                    page.cursor == null -> TimelinePage(listOf(full), "older")
                    else -> lastPage.await()
                }
            }
        }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = store,
            persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            assertEquals("保留的草稿", controller.state.value.draft)
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            controller.openThread("other"); runCurrent()
            controller.openThread("cached")
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            runCurrent()
            lastPage.complete(TimelinePage(listOf(partial), null)); runCurrent()
            assertEquals(listOf("部分旧记录", "最新历史"), (controller.state.value.timeline as Loadable.Ready).value.map { it.text })
        } finally { controller.close() }
    }

    @Test fun `历史失败后转离线立即显示当前会话的部分本地记录`() = runTest {
        val store = MemoryStore(null).apply {
            cachedTimelines["cached"] = TimelinePage(listOf(historyMessage("cached", "local", "本地记录")), null,
                hasCompleteHistory = false)
        }
        val host = Host().apply { historyFailure = "HISTORY_INCOMPLETE" }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = store,
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent(); controller.openThread("cached"); runCurrent()
            assertEquals(Loadable.Failed("HISTORY_INCOMPLETE", isHistoryReadFailure = true), controller.state.value.timeline)
            controller.setRemoteConversationOnline(false); runCurrent()
            assertEquals(listOf("本地记录"), (controller.state.value.timeline as Loadable.Ready).value.map { it.text })
            assertEquals(1, host.fullHistoryReads)
        } finally { controller.close() }
    }

    @Test fun `转离线时取消在途历史且迟到结果不会盖掉新会话`() = runTest {
        val pending = CompletableDeferred<TimelinePage>()
        val local = historyMessage("cached", "local", "本地记录")
        val other = historyMessage("other", "other", "另一个会话的记录")
        val store = MemoryStore(null).apply {
            cachedTimelines["cached"] = TimelinePage(listOf(local), null, hasCompleteHistory = false)
            cachedTimelines["other"] = TimelinePage(listOf(other), null)
        }
        val host = Host().apply { readPage = { _, _ ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { pending.await() }
        } }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = store,
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent(); controller.openThread("cached"); runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            controller.updateRemoteCapabilities(online = false, send = true, delete = false, archive = false,
                rename = false, approvals = false)
            runCurrent()
            assertEquals(listOf("本地记录"), (controller.state.value.timeline as Loadable.Ready).value.map { it.text })
            controller.openThread("other"); runCurrent()
            pending.complete(TimelinePage(listOf(historyMessage("cached", "late", "迟到历史")), null)); runCurrent()
            assertEquals("other", controller.state.value.activeThreadId)
            assertEquals(listOf("另一个会话的记录"), (controller.state.value.timeline as Loadable.Ready).value.map { it.text })
        } finally { pending.complete(TimelinePage(emptyList(), null)); controller.close() }
    }

    @Test fun `历史加载中断网且本地无记录时出现重试入口`() = runTest {
        val pending = CompletableDeferred<TimelinePage>()
        val host = Host().apply { readPage = { _, _ -> pending.await() } }
        val controller = WorkbenchController(backgroundScope, host, catalog, { account }, persistence = MemoryStore(null),
            restoreLastThread = false, persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            runCurrent(); controller.openThread("cached"); runCurrent()
            assertEquals(Loadable.Loading, controller.state.value.timeline)
            controller.setRemoteConversationOnline(false); runCurrent()
            assertEquals(Loadable.Failed("LOCAL_HISTORY_UNAVAILABLE", isHistoryReadFailure = true), controller.state.value.timeline)
            assertEquals(1, host.fullHistoryReads)
            controller.updateRemoteCapabilities(online = true, send = true, delete = false, archive = false,
                rename = false, approvals = false)
            pending.complete(TimelinePage(listOf(historyMessage("cached", "remote", "重连后取得历史")), null))
            runCurrent()
            assertEquals(listOf("重连后取得历史"), (controller.state.value.timeline as Loadable.Ready).value.map { it.text })
        } finally { controller.close() }
    }

    @Test fun `启动恢复有明确完整镜像时首帧可直接显示`() = runTest {
        val history = historyMessage("cached", "verified", "已确认完整的本地记录")
        val checkpoint = WorkbenchCheckpoint(listOf(savedThread), "cached", "缓存", listOf(history), emptyMap(),
            "草稿", 1, emptyList(), null, emptySet(), emptySet(), hasCompleteHistory = true)
        val controller = WorkbenchController(backgroundScope, Host(), catalog, { account }, persistence = MemoryStore(checkpoint),
            persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            assertEquals(listOf("已确认完整的本地记录"), (controller.state.value.timeline as Loadable.Ready).value.map { it.text })
            assertEquals("local", controller.state.value.timelineDataSource)
        } finally { controller.close() }
    }

    private fun historyMessage(threadId: String, id: String, text: String) = TimelineMessage(
        id, "assistant", listOf(MessagePart.Text(text)), if (id == "partial") 1 else 2,
        conversationId = ConversationId(threadId),
    )

    @Test fun restoringAnExplicitEmptyDraftDoesNotRefillAnOlderSubmission() = runTest {
        val saved = WorkbenchCheckpoint(listOf(savedThread), "cached", "已保存的会话", emptyList(), emptyMap(),
            "", 4, emptyList(), SavedSubmission("旧发送内容", emptyList(), 3, "cached", "client-old"),
            emptySet(), emptySet(), draftExplicit = true)
        val controller = WorkbenchController(backgroundScope, Host(), catalog, { account }, persistence = MemoryStore(saved),
            persistenceDispatcher = StandardTestDispatcher(testScheduler))
        try {
            assertEquals("已保存的空草稿不能由旧发送推断回填", "", controller.state.value.draft)
        } finally { controller.close() }
    }

    @Test fun switchingCachedConversationsKeepsEachDraftWithItsOwnConversation() = runTest {
        val controller = WorkbenchController(backgroundScope, Host(), catalog, { account }, restoreLastThread=false)
        try {
            runCurrent(); controller.openThread("a"); runCurrent(); controller.editDraft("A 的草稿")
            controller.openThread("b"); runCurrent(); controller.editDraft("B 的草稿")
            controller.openThread("a")
            assertEquals("A 的草稿", controller.state.value.draft)
            controller.openThread("b")
            assertEquals("B 的草稿", controller.state.value.draft)
        } finally { controller.close() }
    }

    @Test fun cachedHistoryUsesTheNegotiatedEventSynchronizerWithoutASecondFullRead() = runTest {
        val message=TimelineMessage("saved","assistant",listOf(MessagePart.Text("已保存正文")),1,
            conversationId=ConversationId("cached"))
        val checkpoint=WorkbenchCheckpoint(listOf(savedThread),"cached","缓存",listOf(message),emptyMap(),"",0,
            emptyList(),null,emptySet(),emptySet())
        val host=Host()
        val eventRepository=object:ConversationRepository by host, EventSynchronizedHistory {
            override fun observesHistory(conversationId:String)=true
        }
        val storage = MemoryStore(checkpoint).apply {
            cachedTimelines["cached"] = TimelinePage(listOf(message), null)
        }
        val controller=WorkbenchController(backgroundScope,eventRepository,catalog,{account},persistence=storage,
            restoreLastThread=false,persistenceDispatcher=StandardTestDispatcher(testScheduler))
        try {
            runCurrent(); controller.openThread("cached"); runCurrent()
            assertEquals("事件同步已负责补偿时不重复完整历史请求",0,host.fullHistoryReads)
            assertEquals("已保存正文",(controller.state.value.timeline as Loadable.Ready).value.single().text)
        } finally { controller.close() }
    }

    @Test fun rebuildingOneConversationRestoresOnlyItsOwnAttachmentDrafts() = runTest {
        val a=AttachmentDraft(AttachmentDraftId("attachment-a"),"a.png","image/png",1,"",AttachmentState.UPLOADING)
        val b=AttachmentDraft(AttachmentDraftId("attachment-b"),"b.png","image/png",1,"",AttachmentState.UPLOADING)
        val saved=WorkbenchCheckpoint(listOf(savedThread),"cached","缓存",emptyList(),emptyMap(),"B",2,listOf(b),null,
            emptySet(),emptySet(),draftExplicit=true,
            composerDrafts=listOf(SavedComposerDraft("other","A",1,listOf(a)),SavedComposerDraft("cached","B",2,listOf(b))))
        val drafts=object:AttachmentDraftCoordinator {
            override fun restoredDrafts()=listOf(a,b)
            override fun remoteAttachmentId(draftId:String):String?=null
            override suspend fun prepare(selection:LocalAttachmentSelection):AttachmentDraft=error("未准备附件")
            override suspend fun armSubmission(draftId:String,revision:Long):PendingSubmissionIntent=error("未发送")
            override suspend fun cancelSubmission(intentId:String)=CancelSubmissionResult(true)
            override fun observe(draftId:String)=kotlinx.coroutines.flow.emptyFlow<AttachmentDraftState>()
            override fun retry(draftId:String)=Unit
            override suspend fun discard(draftId:String)=Unit
            override suspend fun releaseAfterSubmit(draftId:String)=Unit
        }
        val controller=WorkbenchController(backgroundScope,Host(),catalog,{account},attachmentCoordinator=drafts,
            persistence=MemoryStore(saved),persistenceDispatcher=StandardTestDispatcher(testScheduler))
        try { assertEquals(listOf("attachment-b"),controller.state.value.attachments.map { it.id.value }) }
        finally { controller.close() }
    }

    @Test fun aRebuiltControllerDisplaysTheDurableFrozenMessageWithoutAutomaticallySendingIt() = runTest {
        val saved=WorkbenchCheckpoint(listOf(savedThread),"cached","缓存",emptyList(),emptyMap(),"",4,emptyList(),null,
            emptySet(),emptySet(),draftExplicit=true,
            pendingSubmissions=listOf(SavedSubmission("持久冻结消息",listOf("attachment-local"),4,"cached","frozen-client")))
        val controller=WorkbenchController(backgroundScope,Host(),catalog,{account},persistence=MemoryStore(saved),
            persistenceDispatcher=StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            assertEquals(listOf("持久冻结消息"),(controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().filter { it.isUser }.map { it.text })
            assertEquals("",controller.state.value.draft)
            assertTrue(controller.state.value.hasRecoverableSubmissions)
        } finally { controller.close() }
    }

    @Test fun aForwardedEditCannotReviveADraftAlreadyFrozenByTheReplacementController() = runTest {
        val controller=WorkbenchController(backgroundScope,Host(),catalog,{account},restoreLastThread=false)
        try {
            runCurrent();controller.openThread("cached");runCurrent()
            controller.editDraft("发送过的内容")
            val version=controller.state.value.draftVersion
            controller.sendDraft()
            controller.editDraftAtVersion("发送过的内容",version)
            assertEquals("交接旧输入不能复活已经冻结的草稿","",controller.state.value.draft)
        } finally { controller.close() }
    }

    private val catalog = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) =
            AgentCommandCatalog(CatalogVersion("test"), emptyList())
    }
    internal class MemoryStore(var checkpoint: WorkbenchCheckpoint?) : AwaitableWorkbenchPersistence {
        var localConversations: ConversationPage? = null
        val cachedTimelines = mutableMapOf<String, TimelinePage>()
        override suspend fun loadConversations() = localConversations
        override suspend fun loadTimeline(conversationId: String): TimelinePage? = cachedTimelines[conversationId]
        override suspend fun loadKnownMediaMessages() = emptyList<TimelineMessage>()
        override suspend fun saveCheckpoint(checkpoint: WorkbenchCheckpoint) = save(checkpoint)
        override suspend fun saveSendAtomsDurably(conversationId: String, atoms: List<LocalSendAtom>) = saveSendAtoms(conversationId, atoms)
        override suspend fun flush() = Unit
        override suspend fun closeStore() = Unit
        private val atoms = mutableMapOf<String, List<LocalSendAtom>>()
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) { this.atoms[conversationId] = atoms }
    }
    internal class Host : ConversationRepository {
        var conversations = ConversationPage(emptyList(), null)
        val messages = mutableMapOf<String, List<TimelineMessage>>()
        var historyGate: CompletableDeferred<Unit>? = null
        var historyFailure: String? = null
        var readPage: (suspend (String, PageRequest) -> TimelinePage)? = null
        var fullHistoryReads = 0
        val sent = mutableListOf<OutgoingMessage>()
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 8)
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = conversations
        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
            fullHistoryReads++
            historyGate?.await()
            historyFailure?.let { error(it) }
            return readPage?.invoke(conversationId, page) ?: TimelinePage(messages[conversationId].orEmpty(), null)
        }
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation = error("未创建会话")
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
            sent += message
            return MessageAcceptance("accepted_${sent.size}", message.clientMessageId.value)
        }
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("未发送批次")
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        override fun observeEvents(scope: ConversationScope) = events
    }
}
