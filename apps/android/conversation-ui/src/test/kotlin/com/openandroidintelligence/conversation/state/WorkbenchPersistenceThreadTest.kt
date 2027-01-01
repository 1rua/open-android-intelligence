package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

/** 使用真实 UI/IO 线程验证磁盘端口边界，不能靠测试调度器的同线程执行冒充 IO。 */
class WorkbenchPersistenceThreadTest {
    @Test fun `后台切换工作区必须等到空白页就绪再交接原稿`() = runBlocking {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val lifetime = SupervisorJob()
        val release = CountDownLatch(1)
        val controller = WorkbenchController(CoroutineScope(lifetime + Dispatchers.Default), Host(), emptyCatalog(),
            { ConversationScope("profile", "gateway", "account", "install") }, stateDispatcher = ui,
            initialOnline = false, lazyDraftCreation = true)
        try {
            val blocked = pausePublication(ui, release)
            val ready = async(start = CoroutineStart.UNDISPATCHED) {
                controller.startWorkspaceDraft(null) { target ->
                    assertTrue(target.state.value.isDraftSession)
                    target.editDraftAtVersion("用户确认切换目录的原稿", target.state.value.draftVersion)
                }
                controller.state.value.draft
            }
            assertFalse("界面队列仍被占用，不能提前发布目标控制器", ready.isCompleted)
            release.countDown()
            blocked.join()
            assertEquals("用户确认切换目录的原稿", withTimeout(5_000) { ready.await() })
        } finally {
            release.countDown()
            withContext(ui) { controller.closeAndAwait() }
            lifetime.cancelAndJoin()
            ui.close()
        }
    }

    private fun emptyCatalog() = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
    }

    @Test fun `重连和实时事件不能从后台改写正在提交的界面快照`() = runBlocking {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val lifetime = SupervisorJob()
        val host = Host()
        val persistence = ThreadCheckingPersistence(withContext(ui) { Thread.currentThread() })
        persistence.coldReadGate.countDown()
        val releaseUi = CountDownLatch(1)
        val controller = WorkbenchController(CoroutineScope(lifetime + Dispatchers.Default), host, emptyCatalog(),
            { ConversationScope("profile", "gateway", "account", "install") }, stateDispatcher = ui, persistence = persistence,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
        try {
            withContext(ui) { controller.openThread("conv_io") }
            withTimeout(5_000) { host.events.subscriptionCount.first { it > 0 } }
            withTimeout(5_000) { controller.state.first { it.historyHydrated && it.activeThreadId == "conv_io" } }
            // 真实故障在复制已有的 13 行时，第 14 行由后台抵达。
            for (index in 1..13) host.events.emit(incoming(index))
            awaitMessages(controller, 13)
            val paused = pausePublication(ui, releaseUi)
            withContext(Dispatchers.Default) {
                controller.setRemoteConversationOnline(false)
                host.events.emit(incoming(14))
            }
            assertTrue("界面提交尚未结束，后台不得先写入离线状态", controller.state.value.isOnline)
            releaseUi.countDown()
            paused.join()
            awaitMessages(controller, 14)
            controller.flushPendingPersistence()
            val saved = requireNotNull(persistence.load())
            assertEquals((1..14).map { "row-$it" }, saved.messages.map { it.id })
            saved.messages.forEachIndexed { index, row -> assertEquals(index + 1L, saved.revisions[row.id]) }
            withTimeout(5_000) { controller.state.first { !it.isOnline } }
            controller.updateRemoteCapabilities(true, true, false, false, true, false)
            withTimeout(5_000) { controller.state.first { it.isOnline } }
            withContext(ui) {
                controller.editDraft("重新连接后的发送")
                controller.sendDraft()
            }
            assertEquals("重新连接后的发送", withTimeout(5_000) { host.submitted.await() }.text)
            assertEquals(1, host.sent.size)
            assertTrue(persistence.uiViolations.isEmpty())
        } finally {
            releaseUi.countDown()
            withContext(ui) { controller.closeAndAwait() }
            lifetime.cancelAndJoin()
            ui.close()
        }
    }

    private suspend fun CoroutineScope.pausePublication(ui: CoroutineDispatcher, gate: CountDownLatch): Job {
        val entered = CompletableDeferred<Unit>()
        val paused = launch(ui) {
            entered.complete(Unit)
            check(gate.await(10, TimeUnit.SECONDS))
        }
        entered.await()
        return paused
    }

    private suspend fun awaitMessages(controller: WorkbenchController, count: Int) {
        withTimeout(5_000) {
            controller.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value?.count { it.key.startsWith("row-") } == count
            }
        }
    }

    private fun incoming(index: Int): VerifiedConversationEvent.TimelineUpsert {
        val row = TimelineMessage("row-$index", "assistant", listOf(MessagePart.Text("消息$index")),
            index.toLong(), "CONFIRMED", conversationId = ConversationId("conv_io"))
        return VerifiedConversationEvent.TimelineUpsert("event-$index", index.toLong(), index.toLong(), row)
    }

    @Test fun coldHistoryAndSendCommitsNeverReadWriteOrEncodeOnTheUiThread() = runBlocking {
        val ui=Executors.newSingleThreadExecutor { command -> Thread(command,"工作台测试UI") }.asCoroutineDispatcher()
        val lifecycle=SupervisorJob()
        val scope=CoroutineScope(lifecycle+ui)
        val uiThread=withContext(ui) { Thread.currentThread() }
        val persistence=ThreadCheckingPersistence(uiThread)
        val host=Host()
        val controller=withContext(Dispatchers.IO) {
            WorkbenchController(scope,host,object:AgentCommandCatalogRepository {
                override suspend fun get(gatewayId:String,languageCode:String):AgentCommandCatalog {
                    host.initialRequests.await()
                    return AgentCommandCatalog(CatalogVersion("test"),emptyList())
                }
            },{ConversationScope("profile","gateway","account","install")},persistence=persistence,
                replyTimeouts=WorkbenchController.ReplyTimeouts(enabled=false))
        }
        try {
            restoreBeforeSend(ui, controller, host, persistence)
            val sent=withTimeout(5_000) { host.submitted.await() }
            withTimeout(5_000) { controller.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value?.any { it.key=="server_${sent.clientMessageId.value}" } == true
            } }
            withContext(ui) { controller.flushPendingPersistence() }
            assertTrue(persistence.calls.any { it=="read-atoms" })
            assertTrue(persistence.calls.any { it=="save-atoms" })
            assertTrue(persistence.calls.any { it=="encode-checkpoint" })
            assertTrue(persistence.calls.any { it=="encode-atoms" })
            assertTrue("所有存储调用都必须离开 UI 线程",persistence.uiViolations.isEmpty())
            host.events.emit(VerifiedConversationEvent.TimelineTombstoned("evt_deleted",4,"server_${sent.clientMessageId.value}",4,
                ConversationId("conv_io")))
            withTimeout(5_000) { controller.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value?.none { it.key=="server_${sent.clientMessageId.value}" } == true
            } }
            withContext(ui) { controller.closeAndAwait() }
            assertTrue("删除与关闭也不能回到 UI 线程读写存储",persistence.uiViolations.isEmpty())
        } finally {
            persistence.coldReadGate.countDown()
            controller.close()
            lifecycle.cancelAndJoin()
            ui.close()
        }
    }

    private suspend fun restoreBeforeSend(
        ui: CoroutineDispatcher,
        controller: WorkbenchController,
        host: Host,
        persistence: ThreadCheckingPersistence,
    ) {
        withContext(ui) { controller.openThread("conv_io") }
        withTimeout(5_000) { persistence.coldReadStarted.await() }
        withContext(ui) {
            assertEquals(Loadable.Loading,controller.state.value.timeline)
            controller.editDraft("恢复完成前保留的新草稿")
            controller.sendDraft()
            assertTrue("磁盘历史尚未恢复时不能提交消息",host.sent.isEmpty())
        }
        persistence.coldReadGate.countDown()
        withTimeout(5_000) { controller.state.first { state ->
            state.historyHydrated && state.timeline !is Loadable.Loading && state.hasRecoverableSubmissions
        } }
        withContext(ui) {
            val rows=(controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty()
            assertTrue(rows.none { it.isUser })
            assertEquals(listOf(MessagePart.Text("已保存的旧消息")), withContext(Dispatchers.IO) {
                persistence.loadSendAtoms("conv_io").single().parts
            })
            assertEquals("恢复完成前保留的新草稿",controller.state.value.draft)
            controller.editDraft("新的已确认提交")
            controller.sendDraft()
        }
    }

    private class ThreadCheckingPersistence(private val uiThread:Thread):WorkbenchPersistence {
        val calls=CopyOnWriteArrayList<String>()
        val uiViolations=CopyOnWriteArrayList<String>()
        val coldReadStarted=CompletableDeferred<Unit>()
        val coldReadGate=CountDownLatch(1)
        private var checkpoint:WorkbenchCheckpoint?=null
        private val atoms=ConcurrentHashMap<String,List<LocalSendAtom>>().apply {
            put("conv_io",listOf(LocalSendAtom(ConversationId("conv_io"),ClientMessageId("cm_saved"),
                listOf(MessagePart.Text("已保存的旧消息")),1,submissionState=LocalSubmissionState.PREPARED)))
        }
        private fun record(operation:String) {
            calls+=operation
            if (Thread.currentThread()===uiThread) {
                uiViolations+=operation
                error("PERSISTENCE_ON_UI:$operation")
            }
        }
        override fun load():WorkbenchCheckpoint? { record("load-checkpoint"); return checkpoint }
        override fun save(checkpoint:WorkbenchCheckpoint) {
            record("save-checkpoint")
            record("encode-checkpoint")
            ByteArrayOutputStream().use { bytes -> DataOutputStream(bytes).use { it.writeUTF(checkpoint.draft) } }
            this.checkpoint=checkpoint
        }
        override fun loadSendAtoms(conversationId:String):List<LocalSendAtom> {
            record("read-atoms")
            if (conversationId=="conv_io") {
                coldReadStarted.complete(Unit)
                check(coldReadGate.await(5,TimeUnit.SECONDS)) { "TEST_COLD_READ_NOT_RELEASED" }
            }
            return atoms[conversationId].orEmpty().toList()
        }
        override fun saveSendAtoms(conversationId:String,atoms:List<LocalSendAtom>) {
            record("save-atoms")
            record("encode-atoms")
            ByteArrayOutputStream().use { bytes -> DataOutputStream(bytes).use { output ->
                atoms.forEach { output.writeUTF(it.clientMessageId.value) }
            } }
            this.atoms[conversationId]=atoms.toList()
        }
    }

    private class Host:ConversationRepository {
        val initialRequests=CompletableDeferred<Unit>()
        val sent=CopyOnWriteArrayList<OutgoingMessage>()
        val submitted=CompletableDeferred<OutgoingMessage>()
        val events=MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity=16)
        override suspend fun listConversations(scope:ConversationScope,page:PageRequest):ConversationPage {
            initialRequests.await()
            return ConversationPage(emptyList(),null)
        }
        override suspend fun timeline(conversationId:String,page:PageRequest)=TimelinePage(emptyList(),null)
        override suspend fun submitMessage(message:OutgoingMessage)=submitMessage("conv_io",message)
        override suspend fun submitMessage(conversationId:String,message:OutgoingMessage):MessageAcceptance {
            sent+=message
            submitted.complete(message)
            return MessageAcceptance("server_${message.clientMessageId.value}",message.clientMessageId.value)
        }
        override fun observeEvents(scope:ConversationScope)=events
        override suspend fun submitBatch(batch:MessageBatch):BatchAcceptance=error("本测试不合并消息")
        override suspend fun createConversation(scope:ConversationScope,clientConversationId:String):Conversation=error("本测试不创建会话")
        override suspend fun cancelGeneration(generationId:String,requestId:String)=CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
