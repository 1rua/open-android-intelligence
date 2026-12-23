package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import com.openandroidintelligence.mobile.conversations.readPriorStreams
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 中间流式快照按间隔合并落盘，终态与非流式事件始终立即落盘。
 *
 * 逐帧加密事务会把上游读流压成背压，而中间快照不是最终事实：崩溃最多丢一个间隔内的
 * 中间文本，终态快照必然持久化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class MirrorStreamingPersistenceTest {
    private val context get()=ApplicationProvider.getApplicationContext<Application>()
    private val key=object:AesGcmKeyProvider {override fun getOrCreate()=SecretKeySpec(ByteArray(32){11},"AES");override fun delete(){}}
    private val scope=ConversationScope("profile_stream_persist","https://stream.example","acct_stream","install_stream")

    @Test fun `慢窗口遇到比替换事件更晚的持久回复时只保留一个气泡`() = runTest {
        val mirror = EncryptedConversationMirror(context, scope, key, StandardTestDispatcher(testScheduler))
        val queued = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 8)
        val release = CompletableDeferred<Unit>()
        val fast = openWindow(mirror, queued)
        val slow = openWindow(mirror, queued.onEach { if (it.eventId == "temporary-archive") release.await() })
        fun visible(window: WorkbenchController) = (window.state.value.timeline as? Loadable.Ready)?.value.orEmpty().map { it.key }
        try {
            runCurrent()
            val partial = upsert("temporary", "草稿内容", 1, "STREAMING")
            mirror.applyAndCommit(partial)
            queued.emit(partial)
            runCurrent()
            assertEquals(listOf("stream_reply"), visible(slow))

            // 同一队列的快窗口立即接收归档，慢窗口等修订也保存后才消费归档。
            val replacement = archivedReply(partial, "正式回答")
            val newer = replacement.copy(eventId = "edited", revision = 4, projectionRetractions = emptyMap(),
                message = replacement.message.copy(parts = listOf(MessagePart.Text("正式回答修订")), contentRevision = 4))
            mirror.applyAndCommit(replacement)
            queued.emit(replacement)
            runCurrent()
            assertEquals(listOf("host-reply"), visible(fast))
            assertEquals(listOf("stream_reply"), visible(slow))
            mirror.applyAndCommit(newer)
            queued.emit(newer)
            release.complete(Unit)
            runCurrent()
            for (window in listOf(fast, slow)) {
                assertEquals("旧临时气泡必须随替换退休", listOf("host-reply"), visible(window))
                assertEquals("正式回答修订", (window.state.value.timeline as Loadable.Ready).value.single().text)
            }

            // 同文的独立原生回复必须保留，不按文本相等去重。
            val independent = newer.copy(eventId = "next", revision = 5, message = newer.message.copy(id = "different", contentRevision = 5))
            mirror.applyAndCommit(independent)
            queued.emit(independent)
            runCurrent()
            assertEquals(listOf("host-reply", "different"), visible(slow))
            assertEquals(visible(slow), visible(fast))
        } finally {
            release.complete(Unit)
            slow.closeAndAwait()
            fast.closeAndAwait()
            mirror.closeStore()
        }
    }

    private fun TestScope.openWindow(mirror: EncryptedConversationMirror, events: Flow<VerifiedConversationEvent>): WorkbenchController {
        val incoming = MirroredConversationRepository(Host(events), mirror, eventCommitsByDelegate = true)
        val commands = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        }
        return WorkbenchController(backgroundScope, Host(incoming.observeEvents(scope)), commands, { scope },
            authoritativeMessageIds = true, restoreLastThread = false).also { it.openThread("conv_a") }
    }

    @Test fun `普通重放不能用较早的实时前缀覆盖已保存正文`() = runTest {
        val mirror = EncryptedConversationMirror(context, scope, key, StandardTestDispatcher(testScheduler))
        fun live(revision: Long, text: String) = upsert("e$revision", text, revision, "STREAMING").let {
            it.copy(message = it.message.copy(contentRevision = revision), presentationOrigin = StreamPresentationOrigin.LIVE)
        }
        try {
            val older = live(1, "甲")
            val current = live(2, "甲乙")
            mirror.applyAndCommit(older)
            mirror.applyAndCommit(current)
            assertNull(mirror.projectEvent(older))
            assertEquals(current, mirror.projectEvent(current))
        } finally {
            mirror.closeStore()
        }
    }

    @Test fun `新连接从加密镜像只读取当前会话尚未撤下的临时回复证据`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val writer = EncryptedConversationMirror(context, scope, key, dispatcher)
        val partial = upsert("start", "临时回复", 1, "STREAMING").let { event ->
            event.copy(presentationOrigin = StreamPresentationOrigin.LIVE, message = event.message.copy(
                id = "remote-stream:attempt", localPlaceholder = true, contentRevision = 1,
                streamAttemptPosition = StreamAttemptPosition(3, 1, 42),
            ))
        }
        try {
            writer.applyAndCommit(partial)
        } finally { writer.closeStore() }
        val mirror = EncryptedConversationMirror(context, scope, key, dispatcher)
        try {
            assertTrue(mirror.readPriorStreams("conv_b").isEmpty())
            assertEquals(partial.message.streamAttemptPosition, mirror.readPriorStreams("conv_a").single().streamAttemptPosition)
            mirror.applyAndCommit(archivedReply(partial, "正式回答"))
            assertTrue(mirror.readPriorStreams("conv_a").isEmpty())
        } finally { mirror.closeStore() }
    }

    @Test fun `归档和冻结段的关联在镜像重开后依然可用于恢复`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val writer = EncryptedConversationMirror(context, scope, key, dispatcher)
        val prefix = upsert("prefix", "请确认", 1, "CONFIRMED").let { event ->
            event.copy(presentationOrigin = StreamPresentationOrigin.LIVE, message = event.message.copy(
                id = "remote-stream:attempt", localPlaceholder = true, contentRevision = 1, endsExecutionSegment = true,
                streamAttemptPosition = StreamAttemptPosition(3, 1, 42, "attempt", setOf("text:0")),
            ))
        }
        val tail = prefix.copy(eventId = "tail", revision = 2, message = prefix.message.copy(
            id = "remote-stream-segment:7:attempt:1", contentRevision = 2, endsExecutionSegment = false,
            parts = listOf(MessagePart.Text("未确认的答复")),
        ))
        val archive = archivedReply(tail, "正式答复").let { event ->
            event.copy(message = event.message.copy(localPlaceholder = false, streamAttemptPosition = null,
                executionPrefixIds = listOf(prefix.message.id), contentRevision = 3))
        }
        try {
            writer.applyAndCommit(prefix)
            writer.applyAndCommit(tail)
            assertEquals(listOf(prefix.message.id, tail.message.id), writer.readPriorStreams("conv_a").map { it.id })
            writer.applyAndCommit(archive)
        } finally { writer.closeStore() }
        val reader = EncryptedConversationMirror(context, scope, key, dispatcher)
        try {
            val rows = reader.readPriorStreams("conv_a")
            assertEquals(listOf(prefix.message.id, archive.message.id), rows.map { it.id })
            assertEquals(prefix.message.streamAttemptPosition, rows.first().streamAttemptPosition)
            assertEquals(listOf(prefix.message.id), rows.last().executionPrefixIds)
        } finally { reader.closeStore() }
    }

    @Test fun intermediateStreamingSnapshotsAreCoalescedAndTerminalIsPersisted() = runTest {
        val dispatcher=StandardTestDispatcher(testScheduler)
        val mirror=EncryptedConversationMirror(context,scope,key,dispatcher)
        val events=MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity=16)
        var nowNanos=0L
        val repository=MirroredConversationRepository(
            delegate=Host(events),
            mirror=mirror,
            media=null,
            streamingPersistIntervalMillis=500L,
            clock={nowNanos},
        )
        val collector=launch { repository.observeEvents(scope).collect { } }
        runCurrent()

        events.emit(upsert("s1","a",1,"STREAMING")); runCurrent()
        assertEquals("a",assistantText(mirror))
        // 假时钟没走：同一间隔内的后续快照不得再落盘。
        events.emit(upsert("s2","ab",2,"STREAMING")); runCurrent()
        events.emit(upsert("s3","abc",3,"STREAMING")); runCurrent()
        assertEquals("a",assistantText(mirror))

        // 越过间隔后下一个快照可以落盘。
        nowNanos+=600_000_000L
        events.emit(upsert("s4","abcd",4,"STREAMING")); runCurrent()
        assertEquals("abcd",assistantText(mirror))

        // 终态不受间隔限制：即使时钟不动也必须立即落盘。
        events.emit(upsert("s5","abcde",5,"CONFIRMED")); runCurrent()
        assertEquals("abcde",assistantText(mirror))
        collector.cancel()
        mirror.wipe()
    }

    @Test fun `离线镜像重开后只展示持久回复并忽略迟到临时正文`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val mirror = EncryptedConversationMirror(context, scope, key, dispatcher)
        try {
            val partial = upsert("partial", "已经生成的正文", 1, "STREAMING")
            mirror.commitNativeEvents(listOf(partial))
            val archive = archivedReply(partial, "最终正文")
            mirror.commitNativeEvents(listOf(archive))
            mirror.commitNativeEvents(listOf(upsert("late", "迟到的正文", 3, "STREAMING")))
            mirror.closeStore()
            val restored = EncryptedConversationMirror(context, scope, key, dispatcher)
            try {
                val visible = OfflineMirrorRepository(restored).timeline("conv_a", PageRequest())
                assertEquals(listOf("host-reply"), visible.messages.map { it.id })
                assertEquals(listOf(MessagePart.Text("最终正文")), visible.messages.single().parts)
                assertEquals(mapOf(partial.message.id to archive.revision), visible.projectionRetractions)
            } finally {
                restored.closeStore()
            }
        } finally {
            mirror.wipe()
        }
    }

    // 同一账号的两个镜像句柄在并发读写时也只能看到完整的前态或后态。
    @Test fun `离线读取与回复替换并发时始终保留一条回复`() = runTest {
        val writer = EncryptedConversationMirror(context, scope, key)
        val reader = EncryptedConversationMirror(context, scope, key)
        try {
            repeat(12) { index ->
                val id = "conv_$index"
                val partial = upsert("partial-$index", "相同的回复正文", 1, "STREAMING", id)
                val archive = archivedReply(partial, "相同的回复正文")
                writer.applyAndCommit(partial)
                val offline = OfflineMirrorRepository(reader)
                assertEquals(listOf(partial.message.id), offline.timeline(id, PageRequest()).messages.map { it.id })
                val snapshot = readWhileReplacing(offline, writer, id, archive)
                val byReply = mapOf(partial.message.id to emptyMap(), archive.message.id to archive.projectionRetractions)
                assertEquals(listOf(MessagePart.Text("相同的回复正文")), snapshot.messages.single().parts)
                assertEquals(byReply.getValue(snapshot.messages.single().id), snapshot.projectionRetractions)
                assertEquals(listOf(archive.message.id), offline.timeline(id, PageRequest()).messages.map { it.id })
            }
        } finally {
            reader.closeStore()
            writer.wipe()
        }
    }

    private suspend fun readWhileReplacing(
        reader: OfflineMirrorRepository,
        writer: EncryptedConversationMirror,
        id: String,
        archive: VerifiedConversationEvent.TimelineUpsert,
    ): TimelinePage = coroutineScope {
        val start = CompletableDeferred<Unit>()
        val read = async(Dispatchers.IO) { start.await(); reader.timeline(id, PageRequest()) }
        val write = launch(Dispatchers.IO) { start.await(); writer.applyAndCommit(archive) }
        start.complete(Unit)
        read.await().also { write.join() }
    }

    private fun archivedReply(partial: VerifiedConversationEvent.TimelineUpsert, text: String): VerifiedConversationEvent.TimelineUpsert =
        partial.copy(
            eventId = "${partial.eventId}-archive", revision = 3,
            message = partial.message.copy(id = "host-reply", parts = listOf(MessagePart.Text(text)), state = "CONFIRMED"),
            projectionRetractions = mapOf(partial.message.id to 3L),
        )

    private fun assistantText(mirror:EncryptedConversationMirror):String =
        mirror.timeline("conv_a")?.messages?.firstOrNull { it.sender=="assistant" }?.parts
            ?.filterIsInstance<MessagePart.Text>()?.joinToString("") { it.value }.orEmpty()

    private fun upsert(eventId: String, text: String, revision: Long, state: String, id: String = "conv_a") =
        VerifiedConversationEvent.TimelineUpsert(eventId, revision, revision,
            TimelineMessage("stream_reply", "assistant", listOf(MessagePart.Text(text)), 2, state, ConversationId(id),
                generationId = "gen_a", bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE))

    private class Host(private val events:Flow<VerifiedConversationEvent>) : ConversationRepository {
        override suspend fun listConversations(scope:ConversationScope,page:PageRequest)=ConversationPage(emptyList(),null)
        override suspend fun timeline(conversationId:String,page:PageRequest)=TimelinePage(emptyList(),null)
        override suspend fun createConversation(scope:ConversationScope,clientConversationId:String):Conversation=error("测试不创建会话")
        override suspend fun submitMessage(message:OutgoingMessage):MessageAcceptance=error("测试不发送消息")
        override suspend fun submitBatch(batch:MessageBatch):BatchAcceptance=error("测试不发送批次")
        override fun observeEvents(scope:ConversationScope)=events
        override suspend fun cancelGeneration(generationId:String,requestId:String)=CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
