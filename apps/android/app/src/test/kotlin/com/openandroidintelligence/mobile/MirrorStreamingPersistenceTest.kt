package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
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
