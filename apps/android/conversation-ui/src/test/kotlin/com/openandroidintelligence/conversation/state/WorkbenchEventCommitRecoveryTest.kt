package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 通过真实工作台验证事件刷新和快照保存各自的故障恢复。 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchEventCommitRecoveryTest {
    @Test fun normalFlushKeepsReceivingTheNextTerminalEvent() = runTest { scenario(false) }
    @Test fun oneFlushFailureCannotPermanentlyStopReceivingCriticalEvents() = runTest { scenario(true) }
    @Test fun transientFlushFailureRecoversStreamHealthAndClearsLocalSaveNotice() = runTest {
        val host = Host()
        val storage = Storage()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val controller = WorkbenchController(backgroundScope, host, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("synthetic"), emptyList())
        }, { ConversationScope("profile", "gateway", "account", "install") }, supportsConversationManagement = true,
            persistence = storage, mediaDispatcher = dispatcher, persistenceDispatcher = dispatcher,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            storage.failNextFlush = true
            host.events.emit(event("retry-ok", 1)); runCurrent()
            assertEquals(StreamHealth.RECONNECTING, controller.state.value.streamHealth)
            assertTrue(controller.state.value.notice.orEmpty().startsWith("LOCAL_SAVE_FAILED:"))
            advanceTimeBy(251); runCurrent()
            assertEquals("瞬时落盘重试成功后必须立即恢复健康态", StreamHealth.LIVE, controller.state.value.streamHealth)
            assertNull("瞬时落盘重试成功后必须清除 LOCAL_SAVE_FAILED 提示", controller.state.value.notice)
        } finally { controller.close() }
    }
    @Test fun transientFlushFailureRecoversAfterSubscriptionRestartOnForeground() = runTest {
        verifyCommitRecovery(checkpoint = false, restart = true)
    }
    @Test fun transientCheckpointWriteFailureRecoversWithoutNewHealthEmission() = runTest {
        verifyCommitRecovery(checkpoint = true, restart = false)
    }
    @Test fun transientCheckpointWriteFailureRecoversAfterSubscriptionRestart() = runTest {
        verifyCommitRecovery(checkpoint = true, restart = true)
    }
    @Test fun `首次补写等待期间到达的审批在回前台后仍可处理`() = runTest {
        val host = AcknowledgingHost()
        val storage = Storage()
        val controller = recoveryController(host, storage, supportsApprovalCards = true)
        try {
            runCurrent()
            controller.openThread("chat")
            runCurrent()
            storage.rejectEvent = "restart-ok"
            host.publish(event("restart-ok", 1))
            runCurrent()
            assertEquals(1, storage.checkpointFailures)
            assertEquals(StreamHealth.RECONNECTING, controller.state.value.streamHealth)
            storage.rejectEvent = null

            // 宿主在旧订阅仍处于首次退避时发送审批，新订阅不会重放。
            val first = approvalRequest("first", 2)
            val second = approvalRequest("second", 3)
            host.publish(first)
            host.publish(second)
            controller.onForegrounded()
            runCurrent()
            advanceTimeBy(250)
            runCurrent()

            assertEquals(2, host.subscriptions)
            assertTrue("restart-ok" in checkNotNull(storage.checkpoint).eventIds)
            val third = approvalRequest("third", 4)
            host.publish(third)
            runCurrent()
            val rows = (controller.state.value.timeline as Loadable.Ready).value
            assertEquals(listOf(first, second, third).map { ApprovalCardState.Waiting(it.request) },
                rows.mapNotNull { it.approval })
        } finally { controller.close() }
    }

    @Test fun `补写一直阻塞时回前台最多等待两秒再重开订阅`() = runTest {
        val host = AcknowledgingHost()
        val storage = Storage()
        val controller = recoveryController(host, storage)
        try {
            runCurrent()
            controller.openThread("chat")
            runCurrent()
            storage.rejectEvent = "restart-ok"
            host.publish(event("restart-ok", 1))
            runCurrent()
            assertEquals(1, storage.checkpointFailures)
            storage.rejectEvent = null
            storage.hold = CompletableDeferred()

            controller.onForegrounded()
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(1, host.subscriptions)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, host.subscriptions)

            storage.hold?.complete(Unit)
            host.publish(event("next", 2))
            runCurrent()
            assertTrue(checkNotNull(storage.checkpoint).eventIds.containsAll(listOf("restart-ok", "next")))
        } finally { controller.close() }
    }

    private fun approvalRequest(id: String, revision: Long): VerifiedConversationEvent.ApprovalRequested {
        val chat = ConversationId("chat")
        val request = ApprovalRequest(
            ApprovalId(id), chat, "pwd", "查看当前目录",
            options = listOf(ApprovalOption(ApprovalChoice.ONCE), ApprovalOption(ApprovalChoice.DENY)),
            timeoutSeconds = 0, requestedAt = revision, expiresAt = Long.MAX_VALUE,
        )
        return VerifiedConversationEvent.ApprovalRequested("approval:$id", revision, request, chat)
    }

    private fun TestScope.recoveryController(
        host: ConversationRepository, storage: Storage, supportsApprovalCards: Boolean = false,
    ): WorkbenchController {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        return WorkbenchController(backgroundScope, host, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("synthetic"), emptyList())
        }, { ConversationScope("profile", "gateway", "account", "install") }, supportsConversationManagement = true,
            supportsApprovalCards = supportsApprovalCards,
            streamHealthSource = object : StreamHealthSource {
                override val streamHealth = MutableStateFlow(StreamHealth.LIVE)
            }, persistence = storage, mediaDispatcher = dispatcher, persistenceDispatcher = dispatcher,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
    }
    @Test fun `回前台补写创建回执不得再次跳转会话`() = runTest {
        val host = Host()
        val storage = Storage()
        val controller = recoveryController(host, storage)
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            storage.failNextFlush = true
            host.events.emit(VerifiedConversationEvent.CommandResult("created", 1, "/new",
                CommandOutcome.CREATED_CONVERSATION, null, null, ConversationId("other")))
            runCurrent()
            assertEquals(1, storage.flushFailures)
            assertEquals("other", controller.state.value.activeThreadId)
            controller.openThread("chat"); runCurrent()
            controller.onForegrounded(); runCurrent()
            assertTrue("created" in checkNotNull(storage.checkpoint).eventIds)
            assertEquals("chat", controller.state.value.activeThreadId)
        } finally { controller.close() }
    }
    private suspend fun TestScope.verifyCommitRecovery(checkpoint: Boolean, restart: Boolean) {
        val host = Host()
        val storage = Storage()
        val controller = recoveryController(host, storage)
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            if (checkpoint) storage.rejectEvent = "restart-ok" else storage.failNextFlush = true
            host.events.emit(event("restart-ok", 1)); runCurrent()
            assertEquals(if (checkpoint) 1 else 0, storage.checkpointFailures)
            // flush 失败发生在快照写完后，快照本身失败时才应缺少该编号。
            assertEquals(!checkpoint, "restart-ok" in checkNotNull(storage.checkpoint).eventIds)
            assertEquals(StreamHealth.RECONNECTING, controller.state.value.streamHealth)
            assertTrue(controller.state.value.notice.orEmpty().startsWith("LOCAL_SAVE_FAILED:"))
            storage.rejectEvent = null
            // 真实订阅重建不会补发旧事件，健康流也没有新值。
            if (restart) {
                if (checkpoint) storage.hold = CompletableDeferred()
                controller.onForegrounded(); runCurrent()
                assertEquals(1, host.events.subscriptionCount.value)
                host.events.emit(if (checkpoint) event("next", 2) else event("restart-ok", 1))
                if (checkpoint) {
                    // 新订阅已收到下一帧，此时再次回到前台不能丢掉等待补写的帧。
                    runCurrent()
                    controller.onForegrounded(); runCurrent()
                }
                storage.hold?.complete(Unit)
            } else advanceTimeBy(250)
            runCurrent()
            assertTrue("restart-ok" in checkNotNull(storage.checkpoint).eventIds)
            if (checkpoint && restart) assertTrue("next" in checkNotNull(storage.checkpoint).eventIds)
            assertEquals(StreamHealth.LIVE, controller.state.value.streamHealth)
            assertNull(controller.state.value.notice)
        } finally { controller.close() }
    }
    @Test fun transientFlushFailureRestoresAuthoritativeHealthWithoutOverwritingOtherNotice() = runTest {
        val host = Host()
        val healthFlow = MutableStateFlow(StreamHealth.RECONNECTING)
        val failureFlow = MutableStateFlow<String?>("REMOTE_TEMP")
        val source = object : StreamHealthSource {
            override val streamHealth = healthFlow
            override val streamFailure = failureFlow
        }
        val storage = Storage()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val controller = WorkbenchController(backgroundScope, host, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("synthetic"), emptyList())
        }, { ConversationScope("profile", "gateway", "account", "install") }, supportsConversationManagement = true,
            streamHealthSource = source, persistence = storage, mediaDispatcher = dispatcher, persistenceDispatcher = dispatcher,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            storage.failNextFlush = true
            host.events.emit(event("retry-auth", 1)); runCurrent()
            // 模拟重试期间外部来源仍停留在非 IDLE 权威状态，且存在非本地保存类提示
            failureFlow.value = "UPSTREAM_BUSY"
            advanceTimeBy(251); runCurrent()
            assertEquals("必须恢复为仓储权威健康态而非伪造 LIVE", StreamHealth.RECONNECTING, controller.state.value.streamHealth)
            assertEquals("非 LOCAL_SAVE_FAILED 提示不得被误清", "EVENTS_FAILED:UPSTREAM_BUSY", controller.state.value.notice)
        } finally { controller.close() }
    }
    @Test fun transientFlushFailureHonorsColdIdleAndUnknownStreamHealthWithoutFabricatingLive() = runTest {
        verifyColdHealthRecovery(StreamHealth.IDLE, expectedHealth = StreamHealth.IDLE)
        verifyColdHealthRecovery(StreamHealth.CONNECTING, expectedHealth = StreamHealth.CONNECTING)
        verifyColdHealthRecovery(StreamHealth.FAILED, expectedHealth = StreamHealth.FAILED)
        verifyColdHealthRecovery(emitted = null, expectedHealth = StreamHealth.RECONNECTING)
    }
    @Test fun eventCommitRetryRecoveryDoesNotClearInterleavedAttachmentOrCreationFailureWithSameCode() = runTest {
        verifyInterleavedFailureSurvivesEventRecovery(interleavedType = "attachment")
        verifyInterleavedFailureSurvivesEventRecovery(interleavedType = "creation")
    }
    private suspend fun TestScope.verifyInterleavedFailureSurvivesEventRecovery(interleavedType: String) {
        val host = Host(acceptSends = true)
        val storage = Storage()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val coordinator = FailingReleaseAttachmentCoordinator()
        val controller = WorkbenchController(backgroundScope, host, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("synthetic"), emptyList())
        }, { ConversationScope("profile", "gateway", "account", "install") },
            attachmentCoordinator = coordinator,
            supportsConversationManagement = true,
            persistence = storage, mediaDispatcher = dispatcher, persistenceDispatcher = dispatcher,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            if (interleavedType == "attachment") {
                controller.addAttachment(
                    LocalAttachmentSelection("a.png", "image/png", AttachmentContentSource { java.io.ByteArrayInputStream(byteArrayOf(1)) }),
                )
                runCurrent()
                controller.editDraft("发附件触发释放失败")
            }
            // 事件写盘失败并进入 250ms 重试等待（使用统一错误码 SHARED_SAVE_ERROR）。
            storage.flushErrorMessage = "SHARED_SAVE_ERROR"
            storage.failNextFlush = true
            host.events.emit(event("retry-$interleavedType", 1)); runCurrent()
            assertEquals("LOCAL_SAVE_FAILED:SHARED_SAVE_ERROR", controller.state.value.notice)

            // 在 250ms 重试等待期间注入另一来源的同错误码 LOCAL_SAVE_FAILED 故障。
            if (interleavedType == "attachment") {
                coordinator.failRelease = IOException("SHARED_SAVE_ERROR")
                controller.sendDraft(); runCurrent()
            } else {
                // 在创建请求返回前切走会话，避免 createThread 自动 openThread 清掉 CREATION_FLUSH 故障提示。
                host.onCreateSucceeded = {
                    controller.openThread("other")
                    storage.failNextFlush = true
                }
                controller.createThread(); runCurrent()
            }
            assertEquals("LOCAL_SAVE_FAILED:SHARED_SAVE_ERROR", controller.state.value.notice)

            // 放行事件落盘重试成功，绝不能清掉仍未恢复的另一来源故障。
            advanceTimeBy(251); runCurrent()
            assertEquals(
                "事件重试成功不得清掉同错误码的 $interleavedType 保存故障",
                "LOCAL_SAVE_FAILED:SHARED_SAVE_ERROR",
                controller.state.value.notice,
            )
        } finally { controller.close() }
    }
    private suspend fun TestScope.verifyColdHealthRecovery(emitted: StreamHealth?, expectedHealth: StreamHealth) {
        val host = Host()
        // 使用冷 Flow（非 StateFlow），模拟 RemoteConversationRepository 的真实健康态流。
        val coldHealth = flow<StreamHealth> {
            if (emitted != null) emit(emitted)
            awaitCancellation()
        }
        val source = object : StreamHealthSource {
            override val streamHealth = coldHealth
        }
        val storage = Storage()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val controller = WorkbenchController(backgroundScope, host, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("synthetic"), emptyList())
        }, { ConversationScope("profile", "gateway", "account", "install") }, supportsConversationManagement = true,
            streamHealthSource = source, persistence = storage, mediaDispatcher = dispatcher, persistenceDispatcher = dispatcher,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        try {
            runCurrent(); controller.openThread("chat"); runCurrent()
            storage.failNextFlush = true
            host.events.emit(event("retry-cold-${emitted?.name ?: "null"}", 1)); runCurrent()
            assertEquals(StreamHealth.RECONNECTING, controller.state.value.streamHealth)
            advanceTimeBy(251); runCurrent()
            assertEquals("emitted=$emitted 不得被伪造为 LIVE", expectedHealth, controller.state.value.streamHealth)
            assertNotEquals("未知或非 LIVE 健康态恢复后不得冒充 LIVE", if (emitted == StreamHealth.LIVE) null else StreamHealth.LIVE, controller.state.value.streamHealth)
            assertNull("瞬时落盘重试成功后仍须清除 LOCAL_SAVE_FAILED 提示", controller.state.value.notice)
        } finally { controller.close() }
    }
    private suspend fun TestScope.scenario(injectFailure:Boolean) {
        val host=Host()
        val storage=Storage()
        val dispatcher=UnconfinedTestDispatcher(testScheduler)
        val controller=WorkbenchController(backgroundScope,host,object:AgentCommandCatalogRepository {
            override suspend fun get(gatewayId:String,languageCode:String)=AgentCommandCatalog(CatalogVersion("synthetic"),emptyList())
        },{ConversationScope("profile","gateway","account","install")},supportsConversationManagement=true,
            persistence=storage,mediaDispatcher=dispatcher,persistenceDispatcher=dispatcher,
            replyTimeouts=WorkbenchController.ReplyTimeouts(enabled=false))
        try {
            runCurrent();controller.openThread("chat");runCurrent()
            storage.failNextFlush=injectFailure
            host.events.emit(event("first",1));runCurrent()
            host.events.emit(event("terminal",2));runCurrent()
            advanceTimeBy(1001);runCurrent()
            val rows=(controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty()
            val finalVisible=rows.any { it.key=="terminal" }
            println("BUG08_WORKBENCH injectFailure=$injectFailure flushFailures=${storage.flushFailures} eventSubscribers=${host.events.subscriptionCount.value} finalVisible=$finalVisible")
            assertEquals("合成提交故障必须实际发生",if(injectFailure) 1 else 0,storage.flushFailures)
            assertTrue("一次本地 flush 失败后，关键终态仍须自动应用，不能永久结束事件消费者",finalVisible)
        } finally {controller.close()}
    }
    @Test fun persistentStorageFailureStopsWithAVisibleErrorAndReentryCanApplyTheUnmarkedEvent() = runTest {
        val host=Host()
        val storage=Storage()
        val dispatcher=UnconfinedTestDispatcher(testScheduler)
        val controller=WorkbenchController(backgroundScope,host,object:AgentCommandCatalogRepository {
            override suspend fun get(gatewayId:String,languageCode:String)=AgentCommandCatalog(CatalogVersion("synthetic"),emptyList())
        },{ConversationScope("profile","gateway","account","install")},supportsConversationManagement=true,
            persistence=storage,mediaDispatcher=dispatcher,persistenceDispatcher=dispatcher,
            replyTimeouts=WorkbenchController.ReplyTimeouts(enabled=false))
        try {
            runCurrent();controller.openThread("chat");runCurrent()
            storage.rejectEvent="blocked"
            host.events.emit(event("blocked",1));runCurrent()
            advanceTimeBy(2000);runCurrent()
            assertEquals(4,storage.checkpointFailures)
            assertEquals(StreamHealth.FAILED,controller.state.value.streamHealth)
            assertTrue(controller.state.value.notice.orEmpty().startsWith("LOCAL_SAVE_FAILED:"))
            assertFalse("失败事件不能进入已确认集合", "blocked" in storage.checkpoint!!.eventIds)
            storage.rejectEvent=null
            controller.onForegrounded();runCurrent()
            host.events.emit(event("blocked",1));runCurrent()
            assertTrue("恢复存储后重新进入能应用原事件", "blocked" in storage.load()!!.eventIds)
            assertNull("checkpoint 同源故障恢复后必须清理旧保存失败提示", controller.state.value.notice)
        } finally {controller.close()}
    }

    @Test fun aLogicFailureStopsImmediatelyAndDoesNotMarkTheEventHandled()=runTest {
        val host=Host()
        val storage=Storage()
        val dispatcher=UnconfinedTestDispatcher(testScheduler)
        val controller=WorkbenchController(backgroundScope,host,object:AgentCommandCatalogRepository {
            override suspend fun get(gatewayId:String,languageCode:String)=AgentCommandCatalog(CatalogVersion("synthetic"),emptyList())
        },{ConversationScope("profile","gateway","account","install")},supportsConversationManagement=true,
            persistence=storage,mediaDispatcher=dispatcher,persistenceDispatcher=dispatcher,
            replyTimeouts=WorkbenchController.ReplyTimeouts(enabled=false))
        try {
            runCurrent();controller.openThread("chat");runCurrent()
            storage.rejectEvent="illegal"
            storage.logicFailure=true
            host.events.emit(event("illegal",1));runCurrent()
            advanceTimeBy(2000);runCurrent()
            assertEquals(1,storage.checkpointFailures)
            assertEquals(StreamHealth.FAILED,controller.state.value.streamHealth)
            assertTrue(controller.state.value.notice.orEmpty().startsWith("EVENT_APPLY_FAILED:"))
            assertFalse("illegal" in storage.checkpoint!!.eventIds)
        } finally {controller.close()}
    }

    private fun event(id:String,revision:Long)=VerifiedConversationEvent.TimelineUpsert(id,revision,revision,
        TimelineMessage(id,"assistant",listOf(MessagePart.Text(id)),revision,"CONFIRMED",ConversationId("chat"),contentRevision=revision))
    private class Storage:AwaitableWorkbenchPersistence {
        var checkpoint:WorkbenchCheckpoint?=null
        var failNextFlush=false
        var flushFailures=0
        var flushErrorMessage="SYNTHETIC_LOCAL_FLUSH_FAILED"
        var checkpointFailures=0
        var rejectEvent:String?=null
        var hold: CompletableDeferred<Unit>? = null
        var logicFailure=false
        private val atoms=mutableMapOf<String,List<LocalSendAtom>>()
        override fun load()=checkpoint
        override fun save(checkpoint:WorkbenchCheckpoint){this.checkpoint=checkpoint}
        override fun loadSendAtoms(conversationId:String)=atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId:String,atoms:List<LocalSendAtom>){this.atoms[conversationId]=atoms}
        override suspend fun loadTimeline(conversationId:String):TimelinePage?=null
        override suspend fun loadKnownMediaMessages()=emptyList<TimelineMessage>()
        override suspend fun saveCheckpoint(checkpoint:WorkbenchCheckpoint){
            if ("restart-ok" in checkpoint.eventIds) hold?.await()
            if(rejectEvent?.let {it in checkpoint.eventIds}==true){
                checkpointFailures++
                if(logicFailure)throw IllegalStateException("SYNTHETIC_LOGIC_FAILURE")
                throw IOException("SYNTHETIC_PERSISTENT_COMMIT_FAILED")
            }
            save(checkpoint)
        }
        override suspend fun saveSendAtomsDurably(conversationId:String,atoms:List<LocalSendAtom>)=saveSendAtoms(conversationId,atoms)
        override suspend fun flush(){if(failNextFlush){failNextFlush=false;flushFailures++;throw IOException(flushErrorMessage)}}
        override suspend fun closeStore()=Unit
    }
    private class FailingReleaseAttachmentCoordinator : AttachmentDraftCoordinator {
        var failRelease: Throwable? = null
        private val state = MutableStateFlow(AttachmentDraftState(AttachmentDraftId("att_1"), AttachmentState.VERIFIED, progress = 1f))
        override suspend fun prepare(selection: LocalAttachmentSelection) = AttachmentDraft(
            id = state.value.draftId, filename = selection.filename, mediaType = selection.mediaType,
            sizeBytes = 1L, sha256 = "sha256:" + "0".repeat(64), state = AttachmentState.VERIFIED,
        )
        override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(
            SubmitIntentId("intent_$draftId"), ClientMessageId("client_$draftId"), revision, "",
        )
        override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
        override fun observe(draftId: String): Flow<AttachmentDraftState> = state
        override fun retry(draftId: String) = Unit
        override suspend fun discard(draftId: String) = Unit
        override suspend fun releaseAfterSubmit(draftId: String) { failRelease?.let { failRelease = null; throw it } }
        override fun remoteAttachmentId(draftId: String) = "remote_$draftId"
    }
    // 每次订阅只接收当时派发的帧，并在工作台处理完毕或取消后结算在途计数。
    private class AcknowledgingHost : ConversationRepository by Host(), EventCommitBarrier {
        private val inFlight = MutableStateFlow(0)
        private var subscriber: Channel<VerifiedConversationEvent>? = null
        var subscriptions = 0
            private set

        override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = flow {
            check(subscriber == null)
            val channel = Channel<VerifiedConversationEvent>(capacity = 8, onUndeliveredElement = {
                inFlight.update { it - 1 }
            })
            subscriber = channel
            subscriptions++
            try {
                for (event in channel) {
                    try {
                        emit(event)
                    } finally {
                        inFlight.update { it - 1 }
                    }
                }
            } finally {
                subscriber = null
                channel.cancel()
            }
        }

        suspend fun publish(event: VerifiedConversationEvent) {
            val channel = checkNotNull(subscriber)
            inFlight.update { it + 1 }
            channel.send(event)
        }

        override suspend fun awaitPendingEventCommits() {
            inFlight.first { it == 0 }
        }
    }

    private class Host(private val acceptSends: Boolean = false):ConversationRepository {
        val events=MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity=16)
        var onCreateSucceeded: (() -> Unit)? = null
        override suspend fun listConversations(scope:ConversationScope,page:PageRequest)=ConversationPage(
            listOf(ConversationSummary(ConversationId("chat"),"chat",1), ConversationSummary(ConversationId("other"),"other",2)), null)
        override suspend fun readOrganization() = ConversationOrganization()
        override suspend fun timeline(conversationId:String,page:PageRequest)=TimelinePage(emptyList(),null)
        override fun observeEvents(scope:ConversationScope)=events
        override suspend fun createConversation(scope:ConversationScope,clientConversationId:String):Conversation {
            if(!acceptSends) error("synthetic read only")
            onCreateSucceeded?.let { callback -> onCreateSucceeded = null; callback() }
            return Conversation(ConversationId("created"),"created",2)
        }
        override suspend fun submitMessage(message:OutgoingMessage)=if(acceptSends) MessageAcceptance("srv_${message.clientMessageId.value}",message.clientMessageId.value) else error("synthetic read only")
        override suspend fun submitBatch(batch:MessageBatch):BatchAcceptance=error("synthetic read only")
        override suspend fun cancelGeneration(generationId:String,requestId:String)=CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
