package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.ConversationReadingProgressStore
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkbenchReadingContinuityUiTest : WorkbenchHistoryUiFixture() {
    @Test fun `跟尾动画进行时输入栏增高不能用首次显示的行数定位`() {
        val count = mutableIntStateOf(2)
        val dock = mutableIntStateOf(100)
        val snackbar = SnackbarHostState()
        compose.setContent {
            val size = count.intValue
            val rows = List(size) { i ->
                val user = i % 2 == 0
                TimelineEntry("key-$i", if (user) "user" else "assistant", "正文 $i", user, i.toLong(),
                    pendingAcceptance = i == 20, batchGroupId = null)
            }
            val state = WorkbenchUiState(timeline = Loadable.Ready(rows),
                generation = if (size == 21) GenerationState.QUEUED else GenerationState.IDLE)
            val handles = rememberWorkbenchTimelineHandles(controller, state, settingsOpen = false)
            ObserveWorkbenchTimelineEffects(controller, state, handles, snackbar, dock, reduceMotion = false)
            LazyColumn(Modifier.height(260.dp), state = handles.listState) {
                items(handles.itemCount) { index -> Text("位置 $index", Modifier.height(80.dp)) }
            }
        }
        compose.runOnIdle { count.intValue = 20 }
        compose.onNodeWithText("位置 20").assertIsDisplayed()
        // 新提问和排队状态出现后，在动画进行中通知输入栏高度变化。
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { count.intValue = 21 }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { dock.intValue += 50 }
        compose.mainClock.advanceTimeBy(480)
        compose.onNodeWithText("位置 21").assertIsDisplayed()
        compose.onNodeWithText("位置 1").assertDoesNotExist()
    }

    @Test fun `重开一轮后继续多轮再发送时输入栏增高仍跟随最新提问`() {
        val submit = CompletableDeferred<Unit>()
        val gateway = object : ConversationRepository by repo {
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
                submit.await()
                return MessageAcceptance("submitted", message.clientMessageId.value)
            }
        }
        val active = WorkbenchController(scope, gateway, catalog,
            { ConversationScope("profile", "host", "account", "device") }, restoreLastThread = false)
        try {
            repo.recent = TimelinePage(listOf(row("a-user", 1, "第一问"), row("a-answer", 2, "第一答")), null)
            // 复用已有阅读进度，模拟从历史重开时第一帧就能直接展示上一轮。
            compose.runOnUiThread {
                active.recordReadingProgress(thread.value, ConversationReadingProgress(emptyList()), true)
                active.openThread(thread.value)
            }
            showWorkbench(workbench = active)
            compose.onNodeWithText("第一答").assertIsDisplayed()
            for (i in 3L..20L) {
                val suffix = if (i % 2L == 1L) "user" else "answer"
                val next = row("$i-$suffix", i, "消息第 $i 条")
                compose.runOnIdle {
                    assertTrue(repo.events.tryEmit(VerifiedConversationEvent.TimelineUpsert(next.id, i, i, next)))
                }
            }
            compose.onNodeWithText("消息第 20 条").assertIsDisplayed()
            compose.runOnIdle { active.editDraft("刚刚发出的提问") }
            compose.waitForIdle()
            // 发送引起输入栏增高。在回执和新回复到达前就要保持末轮可见。
            compose.runOnIdle { active.sendDraft() }
            compose.mainClock.advanceTimeBy(640)
            assertTrue("断言必须发生在提交仍待受理时", (active.state.value.timeline as Loadable.Ready).value.last().pendingAcceptance)
            compose.onNodeWithText("刚刚发出的提问").assertIsDisplayed()
            compose.onNodeWithText("第一问").assertDoesNotExist()
        } finally {
            active.close()
        }
    }

    @Test fun `重开补读只增长末行文字时仍保存完整阅读位置`() {
        val known = "首".repeat(45) + "\n\n末"
        val complete = known + "行仍有新字"
        fun current(text: String, revision: Long) = TimelinePage(
            listOf(row("recent-user", 1, "问题"), row("recent-answer", 2, text).copy(contentRevision = revision)), null,
        )
        repo.recent = current(known, 1)
        showWorkbench()
        compose.onNodeWithText("末").assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        repo.recent = current(complete, 2)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.waitUntil(3_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("末行仍有新字").isDisplayed()
        }

        val progress = kotlinx.coroutines.runBlocking { controller.loadReadingProgress(thread.value) }
        assertEquals(complete.length, progress?.marks?.singleOrNull()?.offset)
    }

    @Test fun `历史可用但阅读位置未就绪时保留等待状态并保留已有流式正文`() {
        val identity = ConversationScope("profile", "host", "account", "device")
        val gate = CompletableDeferred<ConversationReadingProgress?>()
        val workbench = WorkbenchController(scope, repo, catalog, { identity }, restoreLastThread = false,
            readingProgressStore = ConversationReadingProgressStore(identity, read = { gate.await() }))
        val liveText = "已收到的实时正文".repeat(14)
        val live = row("live-answer", 2, liveText).copy(state = "STREAMING", generationId = "g")
        repo.recent = TimelinePage(listOf(row("recent-user", 1, "问题")), null)
        try {
            showWorkbench(workbench = workbench)
            compose.waitUntil(3_000) { workbench.state.value.timeline is Loadable.Ready }
            compose.runOnIdle {
                repo.events.tryEmit(VerifiedConversationEvent.TimelineUpsert("live-event", 2, 2, live, StreamPresentationOrigin.LIVE))
            }
            compose.waitUntil(3_000) {
                (workbench.state.value.timeline as? Loadable.Ready)?.value.orEmpty().any { it.text == liveText }
            }
            timeline().assertDoesNotExist()
            compose.mainClock.autoAdvance = false
            gate.complete(null)
            compose.waitUntil(3_000) {
                compose.mainClock.advanceTimeByFrame()
                timeline().isDisplayed()
            }
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithText(liveText).assertExists()
        } finally {
            gate.complete(null)
            workbench.close()
        }
    }

    @Test fun `新轮运行时旧轮续读跳过已归入过程卡的原文`() {
        val question = row("a-user", 1, "旧问题")
        val seen = "此前看到的开场"
        val old = row("earlier-answer", 2, seen).copy(contentRevision = 1, generationId = "earlier")
        repo.recent = TimelinePage(listOf(question, old), null)
        showWorkbench(height = 860.dp)
        compose.onNodeWithText(seen).assertIsDisplayed()
        compose.runOnIdle { controller.openThread("other") }
        compose.waitForIdle()
        val finalAnswer = "执行完成后的可见回答"
        val full = "$seen\n\n<think>${"推".repeat(4_000)}</think>\n\n$finalAnswer"
        repo.recent = TimelinePage(listOf(question, old.copy(parts = listOf(MessagePart.Text(full)), contentRevision = 2),
            row("b-user", 3, "新的问题"), row("b-answer", 4, "正在继续").copy(state = "STREAMING", generationId = "next")), null)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { controller.openThread(thread.value) }
        compose.mainClock.advanceTimeBy(640)

        compose.onNodeWithText("正在继续").assertExists()
        compose.onNodeWithText(finalAnswer).assertIsDisplayed()
    }

    @Test fun `恢复工作台时采用其他窗口已看到的正文位置`() {
        val known = "主窗口已见"
        val complete = known + "别".repeat(105)
        val answer = row("recent-answer", 2, known).copy(contentRevision = 1)
        repo.recent = TimelinePage(listOf(row("recent-user", 1, "问题"), answer), null)
        val hidden = mutableStateOf(false)
        showWorkbench(settingsOpen = { hidden.value })
        compose.onNodeWithText(known).assertIsDisplayed()
        compose.runOnIdle { hidden.value = true }
        compose.waitForIdle()
        val upgraded = answer.copy(parts = listOf(MessagePart.Text(complete)), contentRevision = 2)
        compose.runOnIdle {
            repo.events.tryEmit(VerifiedConversationEvent.TimelineUpsert("append", 2, 2, upgraded, StreamPresentationOrigin.LIVE))
        }
        compose.waitUntil(3_000) {
            (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().any { it.text == complete }
        }
        compose.runOnIdle {
            // 另一个窗口通过共享入口记录已经显示的完整正文。
            val entries = (controller.state.value.timeline as Loadable.Ready).value
            val other = TimelineReadingPlayback(null) { progress, flush ->
                controller.recordReadingProgress(thread.value, progress, flush)
            }
            other.prepare(entries)
            other.drawn(entries.single { it.key == answer.id }, complete.length)
        }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { hidden.value = false }
        compose.mainClock.advanceTimeBy(160)
        compose.onNodeWithText(complete).assertIsDisplayed()
    }
}
