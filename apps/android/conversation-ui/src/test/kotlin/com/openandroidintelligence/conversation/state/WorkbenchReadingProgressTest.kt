package com.openandroidintelligence.conversation.state

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchReadingProgressTest : WorkbenchSendFixture() {
    @Test fun readingPositionSurvivesSwitchAndControllerRestart() = runTest {
        val saved = mutableMapOf<String, ConversationReadingProgress>()
        fun open() = controller(ConversationReadingProgressStore(
            testScopeIdentity(), { saved[it] }, { id, progress -> progress.also { saved[id] = it } },
            StandardTestDispatcher(testScheduler),
        ))
        val first = open()
        first.openThread("conv_a")
        runCurrent()
        val progress = ConversationReadingProgress(listOf(
            ReplyReadingMark("reply_a", "gen_a", "client_a", 100, "a".repeat(64)),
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
        val store = ConversationReadingProgressStore(testScopeIdentity(), { saved.lastOrNull() }, { _, progress ->
            firstWrite.await()
            progress.also { saved.add(it) }
        }, StandardTestDispatcher(testScheduler))
        val workbench = controller(store)
        val assistant = controller(store)
        workbench.openThread("conv_a")
        assistant.openThread("conv_a")
        val first = ReplyReadingMark("reply_a", "gen_a", "client_a", 100, "a".repeat(64), revision = 20)
        val corrected = first.copy(offset = 25, prefixDigest = "b".repeat(64), revision = 21)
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
        val one = ReplyReadingMark("a", "gen_a", null, 100, "a".repeat(64), historySequence = 1)
        val two = ReplyReadingMark("b", "gen_b", null, 80, "b".repeat(64), historySequence = 2)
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

    @Test fun 不相交的窗口缺历史序号时依据到达顺序保留最新轮() = runTest {
        val store = ConversationReadingProgressStore(testScopeIdentity(), dispatcher = StandardTestDispatcher(testScheduler))
        val first = controller(store)
        val second = controller(store)
        val older = ReplyReadingMark("a", "g1", null, 40, "a".repeat(64), orderSequence = 5)
        val latest = ReplyReadingMark("b", "g2", null, 20, "b".repeat(64), orderSequence = 8)
        try {
            first.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(latest)))
            second.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(older)), flush = true)
            assertEquals(listOf(older, latest), first.loadReadingProgress("conv_a")?.marks)
        } finally {
            first.closeAndAwait()
            second.closeAndAwait()
        }
    }

    @Test fun readingProgressFailureIsVisibleWithoutBreakingConversationRetirement() = runTest {
        val store = ConversationReadingProgressStore(testScopeIdentity(), { null }, { _, _ ->
            throw IOException("TEST_READING_PROGRESS_FAILURE")
        }, StandardTestDispatcher(testScheduler))
        val controller = controller(store)
        controller.openThread("conv_a")
        runCurrent()
        controller.recordReadingProgress("conv_a", ConversationReadingProgress(emptyList()), flush = true)
        runCurrent()
        assertEquals("LOCAL_SAVE_FAILED:READING_PROGRESS", controller.state.value.notice)

        controller.closeAndAwait()
        controller.flushPendingPersistence()
        assertEquals("LOCAL_SAVE_FAILED:READING_PROGRESS", controller.state.value.notice)
    }

    private fun TestScope.controller(store: ConversationReadingProgressStore) = WorkbenchController(
        workbenchTestScope(), RecordingRepository(), catalogRepository(), ::testScopeIdentity,
        readingProgressStore = store,
    )
}
