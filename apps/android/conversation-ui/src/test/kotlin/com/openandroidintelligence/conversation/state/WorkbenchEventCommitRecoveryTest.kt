package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 真实 WorkbenchController，存储只在 flush 注入一次失败，后续立刻恢复正常。 */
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
        var checkpointFailures=0
        var rejectEvent:String?=null
        var logicFailure=false
        private val atoms=mutableMapOf<String,List<LocalSendAtom>>()
        override fun load()=checkpoint
        override fun save(checkpoint:WorkbenchCheckpoint){this.checkpoint=checkpoint}
        override fun loadSendAtoms(conversationId:String)=atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId:String,atoms:List<LocalSendAtom>){this.atoms[conversationId]=atoms}
        override suspend fun loadTimeline(conversationId:String):TimelinePage?=null
        override suspend fun loadKnownMediaMessages()=emptyList<TimelineMessage>()
        override suspend fun saveCheckpoint(checkpoint:WorkbenchCheckpoint){
            if(rejectEvent?.let {it in checkpoint.eventIds}==true){
                checkpointFailures++
                if(logicFailure)throw IllegalStateException("SYNTHETIC_LOGIC_FAILURE")
                throw IOException("SYNTHETIC_PERSISTENT_COMMIT_FAILED")
            }
            save(checkpoint)
        }
        override suspend fun saveSendAtomsDurably(conversationId:String,atoms:List<LocalSendAtom>)=saveSendAtoms(conversationId,atoms)
        override suspend fun flush(){if(failNextFlush){failNextFlush=false;flushFailures++;throw IOException("SYNTHETIC_LOCAL_FLUSH_FAILED")}}
        override suspend fun closeStore()=Unit
    }
    private class Host:ConversationRepository {
        val events=MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity=16)
        override suspend fun listConversations(scope:ConversationScope,page:PageRequest)=ConversationPage(listOf(ConversationSummary(ConversationId("chat"),"chat",1)),null)
        override suspend fun timeline(conversationId:String,page:PageRequest)=TimelinePage(emptyList(),null)
        override fun observeEvents(scope:ConversationScope)=events
        override suspend fun createConversation(scope:ConversationScope,clientConversationId:String):Conversation=error("synthetic read only")
        override suspend fun submitMessage(message:OutgoingMessage):MessageAcceptance=error("synthetic read only")
        override suspend fun submitBatch(batch:MessageBatch):BatchAcceptance=error("synthetic read only")
        override suspend fun cancelGeneration(generationId:String,requestId:String)=CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
