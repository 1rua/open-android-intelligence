package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.loadAssistantReadingState
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchReadingProgressTest : WorkbenchSendFixture() {
    @Test fun 两个窗口同一回复追加时保留更远的阅读位置且真实更正可以缩短() = runTest {
        val initial = "甲".repeat(100)
        val conversation = ConversationId("conv_a")
        var message = TimelineMessage("reply", "assistant", listOf(MessagePart.Text(initial)), 1,
            conversationId = conversation, generationId = "g", contentRevision = 8)
        val repo = object : RecordingRepository() {
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(listOf(message), null)
        }
        val store = ConversationReadingProgressStore(testScopeIdentity(), dispatcher = StandardTestDispatcher(testScheduler))
        val fast = controller(store, repo)
        val slow = controller(store, repo)
        try {
            fast.openThread(conversation.value)
            runCurrent()
            fast.recordReadingProgress(conversation.value, readPrefix(initial, 100, 8))

            val appended = initial + "乙".repeat(20)
            message = message.copy(parts = listOf(MessagePart.Text(appended)), contentRevision = 9)
            slow.openThread(conversation.value)
            runCurrent()
            slow.recordReadingProgress(conversation.value, readPrefix("无效前缀".repeat(10), 20, 9))
            assertEquals(100, slow.cachedReadingProgress(conversation.value)?.marks?.single()?.offset)
            slow.recordReadingProgress(conversation.value, readPrefix(appended, 20, 9))
            val retained = slow.cachedReadingProgress(conversation.value)?.marks?.single()
            assertEquals(100, retained?.offset)
            assertEquals(9L, retained?.revision)

            val corrected = "甲".repeat(21) + "丙".repeat(110)
            message = message.copy(parts = listOf(MessagePart.Text(corrected)), contentRevision = 10)
            slow.retryTimeline()
            runCurrent()
            slow.recordReadingProgress(conversation.value, readPrefix(corrected, 20, 10))
            assertEquals(readPrefix(corrected, 20, 10), fast.cachedReadingProgress(conversation.value))
        } finally {
            slow.closeAndAwait()
            fast.closeAndAwait()
        }
    }

    @Test fun readingPositionSurvivesSwitchAndControllerRestart() = runTest {
        val saved = mutableMapOf<String, ConversationReadingProgress>()
        fun open() = controller(ConversationReadingProgressStore(
            testScopeIdentity(), { id, _ -> saved[id] }, { id, progress, _ -> progress.also { saved[id] = it } },
            StandardTestDispatcher(testScheduler),
        ))
        val first = open()
        first.openThread("conv_a")
        runCurrent()
        val progress = ConversationReadingProgress(listOf(
            ReplyReadingMark("reply_a", "gen_a", "client_a", 100, FIRST_DIGEST),
        ))
        assertNull(first.loadReadingProgress("conv_a"))
        first.recordReadingProgress("conv_a", progress)
        assertEquals(progress, first.loadReadingProgress("conv_a"))

        first.openThread("conv_b")
        runCurrent()
        assertNull(first.loadReadingProgress("conv_b"))
        first.recordReadingProgress("conv_b", ConversationReadingProgress(emptyList()))
        first.closeAndAwait()

        val restarted = open()
        try {
            restarted.openThread("conv_a")
            runCurrent()
            assertEquals("重启后须从最后实际展示位置恢复", progress, restarted.loadReadingProgress("conv_a"))
            assertEquals(ConversationReadingProgress(emptyList()), restarted.loadReadingProgress("conv_b"))
            assertNull(restarted.loadReadingProgress("conv_new"))
        } finally {
            restarted.closeAndAwait()
        }
    }

    @Test fun sharedSurfacesKeepTheNewestRevisionAndAvoidRegressingWithinIt() = runTest {
        val firstWrite = CompletableDeferred<Unit>()
        val saved = mutableListOf<ConversationReadingProgress>()
        val store = ConversationReadingProgressStore(testScopeIdentity(), { _, _ -> saved.lastOrNull() }, { _, progress, _ ->
            firstWrite.await()
            progress.also { saved.add(it) }
        }, StandardTestDispatcher(testScheduler))
        val workbench = controller(store)
        val assistant = controller(store)
        workbench.openThread("conv_a")
        assistant.openThread("conv_a")
        val first = ReplyReadingMark("reply_a", "gen_a", "client_a", 100, FIRST_DIGEST, revision = 20)
        val corrected = first.copy(offset = 25, prefixDigest = SECOND_DIGEST, revision = 21)
        try {
            workbench.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(first)), flush = true)
            runCurrent()
            assistant.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(first.copy(offset = 25))))
            assertEquals(first, assistant.loadReadingProgress("conv_a")?.marks?.single())

            assistant.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(corrected)))
            workbench.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(first.copy(offset = 150))))
            assertEquals(corrected, workbench.loadReadingProgress("conv_a")?.marks?.single())

            firstWrite.complete(Unit)
            workbench.closeAndAwait()
            assertEquals(listOf(first, corrected), saved.flatMap { it.marks })
        } finally {
            firstWrite.complete(Unit)
            assistant.closeAndAwait()
            workbench.closeAndAwait()
        }
    }

    @Test fun 较早界面退出不会抹掉其他界面看到的后续回答() = runTest {
        val store = ConversationReadingProgressStore(testScopeIdentity(), dispatcher = StandardTestDispatcher(testScheduler))
        val first = controller(store)
        val second = controller(store)
        val one = ReplyReadingMark("a", "gen_a", null, 100, FIRST_DIGEST, historySequence = 1)
        val two = ReplyReadingMark("b", "gen_b", null, 80, SECOND_DIGEST, historySequence = 2)
        try {
            first.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(one, two)))
            second.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(one)), flush = true)
            second.recordReadingProgress("conv_a", ConversationReadingProgress(emptyList()))
            assertEquals(listOf(one, two), first.loadReadingProgress("conv_a")?.marks)
        } finally {
            first.closeAndAwait()
            second.closeAndAwait()
        }
    }

    @Test fun 关闭工作台会等到副窗口在等待期间提交的新阅读位置落盘() = runTest {
        val firstWrite = CompletableDeferred<Unit>()
        val saved = mutableMapOf<String, ConversationReadingProgress>()
        val store = ConversationReadingProgressStore(testScopeIdentity(), { id, _ -> saved[id] }, { id, progress, _ ->
            if (id == "conv_a") firstWrite.await()
            progress.also { saved[id] = it }
        }, StandardTestDispatcher(testScheduler))
        val main = controller(store)
        val assistant = controller(store)
        val first = ConversationReadingProgress(listOf(ReplyReadingMark("a", "g1", null, 40, FIRST_DIGEST)))
        val next = ConversationReadingProgress(listOf(ReplyReadingMark("b", "g2", null, 20, SECOND_DIGEST)))
        try {
            main.recordReadingProgress("conv_a", first)
            val closing = launch { main.closeAndAwait() }
            runCurrent()
            assistant.recordReadingProgress("conv_b", next)
            firstWrite.complete(Unit)
            closing.join()

            assertEquals(mapOf("conv_a" to first, "conv_b" to next), saved)
        } finally {
            firstWrite.complete(Unit)
            main.closeAndAwait()
            assistant.closeAndAwait()
        }
    }

    @Test fun 不相交的窗口缺历史序号时依据到达顺序保留最新轮() = runTest {
        val store = ConversationReadingProgressStore(testScopeIdentity(), dispatcher = StandardTestDispatcher(testScheduler))
        val first = controller(store)
        val second = controller(store)
        val older = ReplyReadingMark("a", "g1", null, 40, FIRST_DIGEST, orderSequence = 5)
        val latest = ReplyReadingMark("b", "g2", null, 20, SECOND_DIGEST, orderSequence = 8)
        try {
            first.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(latest)))
            second.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(older)), flush = true)
            assertEquals(listOf(older, latest), first.loadReadingProgress("conv_a")?.marks)

        } finally {
            first.closeAndAwait()
            second.closeAndAwait()
        }
    }

    @Test fun 旧历史窗口退出后无序号的实时回复仍是阅读边界() = runTest {
        val store = ConversationReadingProgressStore(testScopeIdentity(), dispatcher = StandardTestDispatcher(testScheduler))
        val first = controller(store)
        val second = controller(store)
        val older = ReplyReadingMark("history", "gen_history", null, 40, FIRST_DIGEST, historySequence = 5)
        val latest = ReplyReadingMark("live", "gen_live", null, 100, SECOND_DIGEST)
        try {
            first.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(latest)))
            second.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(older)), flush = true)
            assertEquals(listOf(older, latest), first.loadReadingProgress("conv_a")?.marks)

            val shared = older.copy(key = "shared", historySequence = 2)
            first.recordReadingProgress("conv_b", ConversationReadingProgress(listOf(shared, latest)))
            second.recordReadingProgress("conv_b", ConversationReadingProgress(listOf(shared, older)), flush = true)
            assertEquals(listOf(shared, older, latest), first.loadReadingProgress("conv_b")?.marks)
        } finally {
            first.closeAndAwait()
            second.closeAndAwait()
        }
    }

    @Test fun 旧窗口提交临时轮次时保留同一回复已读到的较新位置() = runTest {
        val store = ConversationReadingProgressStore(testScopeIdentity(), dispatcher = StandardTestDispatcher(testScheduler))
        val main = controller(store)
        val assistant = controller(store)
        val latest = ReplyReadingMark("reply_a", "gen_a", "client_a", 100, FIRST_DIGEST, revision = 8)
        val older = latest.copy(generationId = "request:client_a", offset = 20, prefixDigest = SECOND_DIGEST, revision = 7)
        try {
            main.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(latest)))
            assistant.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(older)), flush = true)
            assertEquals(latest, assistant.cachedReadingProgress("conv_a")?.marks?.single())
        } finally {
            main.closeAndAwait()
            assistant.closeAndAwait()
        }
    }

    @Test fun 思考阅读位置按最近展开顺序保留并保留无回复访问标记() = runTest {
        val store = ConversationReadingProgressStore(testScopeIdentity(), dispatcher = StandardTestDispatcher(testScheduler))
        val main = controller(store)
        val assistant = controller(store)
        val thoughts = (1L..20L).map { seq -> ReplyReadingMark("thought_$seq", "gen_$seq", null, 30, FIRST_DIGEST, seq) }
        val recentlyOpened = thoughts.first().copy(offset = 40, prefixDigest = SECOND_DIGEST)
        val earlierInHistory = thoughts.first().copy(key = "thought_earlier", historySequence = 0)
        val newest = listOf(recentlyOpened, earlierInHistory)
        try {
            main.recordReadingProgress("conv_a", ConversationReadingProgress(emptyList()))
            main.recordReadingProgress("conv_a", ConversationReadingProgress(emptyList(), thoughts))
            assistant.recordReadingProgress("conv_a", ConversationReadingProgress(emptyList(), newest), flush = true)
            val expected = ConversationReadingProgress(emptyList(), thoughts.drop(2) + newest, openedWithoutReply = true)
            assertEquals(expected, main.loadReadingProgress("conv_a"))
        } finally {
            main.closeAndAwait()
            assistant.closeAndAwait()
        }
    }

    @Test fun 阅读位置写入失败在界面可见且不会被其他会话反复重试() = runTest {
        val writes = mutableListOf<String>()
        val store = ConversationReadingProgressStore(testScopeIdentity(), { _, _ -> null }, { id, progress, _ ->
            writes.add(id)
            if (id == "conv_a") throw IOException("TEST_READING_PROGRESS_FAILURE")
            progress
        }, StandardTestDispatcher(testScheduler))
        val controller = controller(store)
        controller.openThread("conv_a")
        runCurrent()
        controller.recordReadingProgress("conv_a", ConversationReadingProgress(emptyList()), flush = true)
        runCurrent()
        assertEquals("READING_PROGRESS_WRITE_FAILED", controller.state.value.notice)

        controller.recordReadingProgress("conv_b", ConversationReadingProgress(emptyList()))

        controller.closeAndAwait()
        controller.flushPendingPersistence()
        assertEquals(listOf("conv_a", "conv_b"), writes)
        assertEquals("READING_PROGRESS_WRITE_FAILED", controller.state.value.notice)
    }

    @Test fun 普通读盘失败时助理仍暂停记录阅读位置() = runTest {
        val store = ConversationReadingProgressStore(testScopeIdentity(), read = {
            throw IOException("TEST_READING_PROGRESS_IO_FAILURE")
        }, dispatcher = StandardTestDispatcher(testScheduler))
        val controller = controller(store)
        try {
            val reading = controller.loadAssistantReadingState(AssistantReadingTarget("assistant", "conv_a", 1))
            assertFalse(reading.available)
            assertEquals("READING_PROGRESS_READ_FAILED", controller.state.value.notice)
        } finally {
            controller.closeAndAwait()
        }
    }

    private fun readPrefix(text: String, offset: Int, revision: Long): ConversationReadingProgress {
        val digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.take(offset).toByteArray()))
        return ConversationReadingProgress(listOf(ReplyReadingMark("reply", "g", null, offset, digest, revision = revision)))
    }

    private fun TestScope.controller(store: ConversationReadingProgressStore, repo: RecordingRepository = RecordingRepository()) = WorkbenchController(
        workbenchTestScope(), repo, catalogRepository(), ::testScopeIdentity,
        readingProgressStore = store,
    )

    private companion object {
        const val FIRST_DIGEST = "ZAuR5sV0z7JRR7B37/Sf/vRovY9nlz2acuzaudTzd0g="
        const val SECOND_DIGEST = "47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="
    }
}
