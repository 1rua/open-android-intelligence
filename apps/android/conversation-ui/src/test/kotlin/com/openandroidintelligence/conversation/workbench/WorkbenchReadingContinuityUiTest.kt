package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.ConversationReadingProgressStore
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkbenchReadingContinuityUiTest : WorkbenchHistoryUiFixture() {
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
