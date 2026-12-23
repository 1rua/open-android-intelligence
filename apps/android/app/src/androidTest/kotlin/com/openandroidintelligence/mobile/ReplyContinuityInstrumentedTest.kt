package com.openandroidintelligence.mobile

import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.MessageTimeline
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 在独立安装的真实 Android 时间线验证可见正文，分片和离线时间均来自本地合成样本。 */
@RunWith(AndroidJUnit4::class)
class ReplyContinuityInstrumentedTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val prompt = TimelineEntry("user", "user", "雨刚停，想用手机拍一组街景。怎么拍比较好看？", true, 1, false, null)
    private var reply by mutableStateOf(TimelineEntry("reply", "assistant", "", false, 2, false, null,
        isStreaming = true, presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 0)))

    @Test fun showLiveThenRecover() {
        assumeTrue(runner.targetContext.packageName.endsWith(".streamingacceptance"))
        StreamingReplyTestActivity.installContent = { activity ->
            activity.setContent {
                OpenAndroidIntelligenceTheme(dynamicColor = false, darkTheme = false) {
                    val scroll = rememberScrollState()
                    LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
                    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 18.dp, vertical = 44.dp).verticalScroll(scroll)) {
                        MessageTimeline(listOf(prompt, reply))
                    }
                }
            }
        }
        try {
            ActivityScenario.launch(StreamingReplyTestActivity::class.java).use { play() }
        } finally {
            StreamingReplyTestActivity.installContent = null
        }
    }

    @Test fun reopenWorkbenchAfterPrefetch() {
        assumeTrue(runner.targetContext.packageName.endsWith(".streamingacceptance"))
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        val history = BubbleAccessibilityHistory()
        val initial = ANSWER.substringBefore("###").trimEnd() + "别急着按快门。"
        val body = initial + "\n\n###" + ANSWER.substringAfter("###").substringBefore("> 回家").trimEnd() + "\n\n雨后摄影结束。"
        var prefetched = false
        val host = object : ConversationRepository by history {
            override suspend fun readRecentHistory(conversationId: String): TimelinePage = timeline(conversationId, PageRequest())
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
                val id = ConversationId(conversationId)
                fun row(key: String, sender: String, text: String, time: Long) = TimelineMessage(
                    key, sender, listOf(MessagePart.Text(text)), time, conversationId = id, contentRevision = if (prefetched) 2 else 1,
                )
                if (conversationId != "photo") return TimelinePage(listOf(row("notes", "assistant", "明早八点，记得带上相机。", 1)), null)
                return TimelinePage(listOf(row("p", "user", prompt.text, 1), row("r", "assistant", if (prefetched) body else initial, 2)), null)
            }
        }
        val controller = WorkbenchController(scope, host, history, { ConversationScope("fixture", "local", "test", "isolated") },
            restoreLastThread = false, supportsApprovalCards = true)
        StreamingReplyTestActivity.installContent = { activity ->
            activity.setContent {
                OpenAndroidIntelligenceTheme(dynamicColor = false, darkTheme = false) {
                    WorkbenchScreen(controller, "本地演示", {}, {}, {}, {}, null, isDarkTheme = false,
                        showConnectionStatus = false, onLogout = {})
                }
            }
        }
        try {
            ActivityScenario.launch(StreamingReplyTestActivity::class.java).use {
                runner.runOnMainSync { controller.openThread("photo") }
                awaitText("一路慢慢走到河边")
                SystemClock.sleep(800)
                runner.runOnMainSync { controller.openThread("notes") }
                awaitText("记得带上相机")
                SystemClock.sleep(800)
                val start = SystemClock.elapsedRealtime()
                runner.runOnMainSync { prefetched = true; controller.openThread("photo") }
                awaitText("一路慢慢走到河边")
                awaitText("先把镜头擦干净")
                assertTrue("新后缀不能一帧出现", !visible("雨后摄影结束"))
                awaitText("雨后摄影结束")
                Log.i(TAG, "工作台重开，新增 ${body.length - initial.length} 字，耗时 ${SystemClock.elapsedRealtime() - start} 毫秒")
                SystemClock.sleep(900)
            }
        } finally {
            StreamingReplyTestActivity.installContent = null
            runner.runOnMainSync { controller.close(); scope.cancel() }
        }
    }

    private fun play() {
        awaitText("雨刚停")
        SystemClock.sleep(600)
        val start = SystemClock.elapsedRealtime()
        Log.i(TAG, "开始接收")
        val prefix = ANSWER.length - 500
        for (n in 10 until prefix step 10) {
            update(ANSWER.take(n), true)
            SystemClock.sleep(165)
        }
        update(ANSWER.take(prefix), true)
        awaitText("一路慢慢走到河边")
        val live = SystemClock.elapsedRealtime()
        Log.i(TAG, "暂停接收，已显示首段，耗时 ${live - start}")
        SystemClock.sleep(1_200)
        val resume = SystemClock.elapsedRealtime()
        update(ANSWER, false)
        awaitText("人行道上的倒影")
        val halfway = SystemClock.elapsedRealtime()
        assertTrue("不能把中段和末尾一次性提交", !visible("那种声音就很好"))
        awaitText("那种声音就很好")
        val end = SystemClock.elapsedRealtime()
        Log.i(TAG, "补回结束，中段 ${halfway - resume} 毫秒，全文 ${end - resume} 毫秒")
        assertTrue("补文应连续推进", halfway - resume > 400L && end - halfway > 500L)
        SystemClock.sleep(900)
    }

    private fun update(text: String, live: Boolean) = runner.runOnMainSync {
        val origin = if (live) StreamPresentationOrigin.LIVE else StreamPresentationOrigin.SNAPSHOT
        reply = reply.copy(text = text, isStreaming = live, presentation = StreamPresentationMetadata(origin, text.length.toLong()))
    }

    private fun awaitText(marker: String) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (visible(marker)) return
            SystemClock.sleep(35)
        }
        error("未在窗口内显示合成样本的指定片段 $marker")
    }

    private fun visible(marker: String): Boolean {
        val root = runner.uiAutomation.rootInActiveWindow ?: return false
        if (root.packageName != runner.targetContext.packageName) return false
        return root.hasVisibleText(marker)
    }

    private fun AccessibilityNodeInfo.hasVisibleText(marker: String): Boolean =
        isVisibleToUser && text?.contains(marker) == true || (0 until childCount).any { getChild(it)?.hasVisibleText(marker) == true }

    private companion object {
        const val TAG = "OaiContinuity"
        val ANSWER = listOf(
            "完全可以。雨刚停的时候，手机特别适合拍街景。路面的水还没干，橱窗和车灯都在地上多了一份倒影，随手走一小段就有很多题材。",
            "我会带你从一家街边小店出发，沿着有雨棚的街道，一路慢慢走到河边。",
            "### 第一站，橱窗前的暖光",
            "先把镜头擦干净，站在店门侧面，找一块同时映着天空和室内灯光的玻璃。让画面一边是冷蓝色的街道，另一边是店里偏暖的灯。",
            "这时可以试试**把曝光稍微往下拉**。你会发现亮处的颜色慢慢回来，玻璃上的小水珠也变得清楚了。",
            "### 第二站，人行道上的倒影",
            "找一处远离车流的浅水洼，把手机放低一点，镜头靠近水面。先观察几秒，等一个撑伞的人从画面里经过。",
            "* 想让画面安静，就只留下伞和倒影。",
            "* 想拍出雨后的热闹，可以把远处亮起来的招牌也收进来。",
            "* 试着把照片上下翻转一次，看看水中的城市会变成什么样。",
            "### 第三站，天色将暗的河边",
            "到河边时，先收起手机看一会儿。天上还剩一点蓝，沿岸的路灯刚刚亮起，这是整段路上我最喜欢的几分钟。",
            "选一盏灯作为画面里的主角，等水面出现细小的涟漪时再拍。光会被拉成一条很长的线，像有人在河面上轻轻划了一笔。",
            "> 回家挑照片时，每个地方只留一张。把窗上的水珠、街上的行人和河面的灯光放在一起，就是一组有起点、有经过、也有结尾的雨后小故事。",
            "### 最后，给照片排个顺序",
            "把三张照片按照由近到远的顺序排好，第一张交代天气，第二张放进人物，第三张让视线走远。只用同一种色调轻轻调整，保留雨后街道本来的颜色。如果要加一句图注，写下当时听见的那种声音就很好。",
        ).joinToString("\n\n")
    }
}
