package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.loadAssistantReadingState
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.EncryptedHistoryMediaCache
import com.openandroidintelligence.mobile.conversations.HotSwappableConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class EncryptedReadingProgressTest : EncryptedSendAtomFixture() {
    @Test fun mainAssistantAndBubbleShareProgressAndReopenTheFullReply() = runBlocking {
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val mirror = EncryptedConversationMirror(context, accountScope, key)
        val main = createController(owner, mirror, primary = true)
        val assistant = createController(owner, mirror, primary = false)
        val bubble = createController(owner, mirror, primary = false)
        val progress = ConversationReadingProgress(listOf(
            ReplyReadingMark("reply_a", "gen_a", null, 100, "ZAuR5sV0z7JRR7B37/Sf/vRovY9nlz2acuzaudTzd0g=", 4, 5, 12, true),
        ))
        val waitingWithThought = ConversationReadingProgress(emptyList(), progress.marks, openedWithoutReply = true)
        val completeText = "字".repeat(500)
        try {
            main.openThread("conv_a")
            assistant.openThread("conv_a")
            mirror.saveThreadsDurably(listOf(ConversationSummary(ConversationId("conv_a"), "会话", 1)))
            main.recordReadingProgress("conv_a", progress)
            main.recordReadingProgress("conv_waiting", waitingWithThought)
            assertEquals(progress, assistant.cachedReadingProgress("conv_a"))
            assertEquals(progress, bubble.cachedReadingProgress("conv_a"))
            mirror.commitTimeline("conv_a", TimelinePage(listOf(row("reply_a", completeText).copy(sender = "assistant")), null), null)
            mirror.saveCursor(accountScope.accountId, "evt_reply_complete")
            assistant.closeAndAwait()
            bubble.closeAndAwait()
        } finally {
            main.closeAndAwait()
            owner.cancel()
        }

        val restartedOwner = CoroutineScope(coroutineContext + SupervisorJob())
        val reopened = EncryptedConversationMirror(context, accountScope, key)
        val restarted = createController(restartedOwner, reopened, primary = true)
        try {
            restarted.openThread("conv_a")
            assertEquals(progress, restarted.loadReadingProgress("conv_a"))
            assertEquals(waitingWithThought, restarted.loadReadingProgress("conv_waiting"))
            assertEquals(completeText, (reopened.loadTimeline("conv_a")?.messages?.single()?.parts?.single() as MessagePart.Text).value)
            assertEquals("evt_reply_complete", reopened.loadCursor(accountScope.accountId))
            assertNull(restarted.loadReadingProgress("conv_other"))
            assertOtherScopesHaveNoProgress(restartedOwner)
        } finally {
            restarted.closeAndAwait()
            restartedOwner.cancel()
        }
    }

    private suspend fun assertOtherScopesHaveNoProgress(owner: CoroutineScope) {
        val otherScopes = listOf(
            accountScope.copy(accountId = "acct_other"),
            accountScope.copy(gatewayId = "other-workspace-endpoint"),
            accountScope.copy(installId = "install_other"),
        )
        otherScopes.forEach { local ->
            val mirror = EncryptedConversationMirror(context, local, key)
            val controller = createController(owner, mirror, primary = true, local = local)
            try {
                assertNull(controller.cachedReadingProgress("conv_a"))
                assertNull(controller.loadReadingProgress("conv_a"))
            } finally {
                controller.closeAndAwait()
            }
        }
    }

    @Test fun deletedConversationRejectsProgressFromAClosingSurface() = runBlocking {
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val mirror = EncryptedConversationMirror(context, accountScope, key)
        val main = createController(owner, mirror, primary = true)
        val assistant = createController(owner, mirror, primary = false)
        val mark = ReplyReadingMark("reply_a", "gen_a", null, 100, "ZAuR5sV0z7JRR7B37/Sf/vRovY9nlz2acuzaudTzd0g=")
        try {
            main.openThread("conv_a")
            assistant.openThread("conv_a")
            val recorded = ConversationReadingProgress(listOf(mark))
            main.recordReadingProgress("conv_a", recorded, flush = true)
            assertEquals(recorded, assistant.loadReadingProgress("conv_a"))

            mirror.deleteConversationDurably("conv_a")
            assistant.recordReadingProgress("conv_a", recorded, flush = true)
            assertNull(main.loadReadingProgress("conv_a"))
            assertNull(assistant.loadReadingProgress("conv_a"))
        } finally {
            assistant.closeAndAwait()
            main.closeAndAwait()
            owner.cancel()
        }

        val reopenedOwner = CoroutineScope(coroutineContext + SupervisorJob())
        val reopened = EncryptedConversationMirror(context, accountScope, key)
        val reader = createController(reopenedOwner, reopened, primary = true)
        try {
            assertNull(reader.loadReadingProgress("conv_a"))
        } finally {
            reader.closeAndAwait()
            reopenedOwner.cancel()
        }
    }

    @Test fun 更换基线会清理已迁出的阅读位置并保留现有会话() = runBlocking {
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val mirror = EncryptedConversationMirror(context, accountScope, key)
        val writer = createController(owner, mirror, primary = false)
        val reader = createController(owner, mirror, primary = false)
        val progress = sampleProgress()
        val retained = ConversationSummary(ConversationId("conv_b"), "保留的会话", 2)
        val retainedPage = TimelinePage(emptyList(), null)
        try {
            mirror.saveTimeline("conv_a", TimelinePage(listOf(row("reply_a", "旧会话正文")), null))
            mirror.saveTimeline("conv_b", retainedPage)
            writer.recordReadingProgress("conv_a", progress)
            writer.recordReadingProgress("conv_b", ConversationReadingProgress(emptyList()))
            writer.closeAndAwait()
            assertEquals(progress, reader.loadReadingProgress("conv_a"))
            reader.recordReadingProgress("conv_a", ConversationReadingProgress(listOf(progress.marks.single().copy(offset = 110))))

            assertTrue(mirror.installBaseline(listOf(retained), mapOf("conv_b" to retainedPage), "evt_baseline"))
            assertNull(reader.loadReadingProgress("conv_a"))
            assertEquals(ConversationReadingProgress(emptyList()), reader.loadReadingProgress("conv_b"))
        } finally {
            writer.closeAndAwait()
            reader.closeAndAwait()
            mirror.closeStore()
            owner.cancel()
        }

        val restartedOwner = CoroutineScope(coroutineContext + SupervisorJob())
        val reopened = EncryptedConversationMirror(context, accountScope, key)
        val restarted = createController(restartedOwner, reopened, primary = true)
        try {
            assertNull(restarted.loadReadingProgress("conv_a"))
            assertEquals(ConversationReadingProgress(emptyList()), restarted.loadReadingProgress("conv_b"))
            assertEquals("evt_baseline", reopened.loadCursor(accountScope.accountId))
        } finally {
            restarted.closeAndAwait()
            restartedOwner.cancel()
        }
    }

    @Test fun 擦除镜像后活跃窗口和重开实例都读不到旧位置() = runBlocking {
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val mirror = EncryptedConversationMirror(context, accountScope, key)
        val reader = createController(owner, mirror, primary = false)
        val progress = sampleProgress()
        try {
            reader.recordReadingProgress("conv_a", progress)
            assertEquals(progress, reader.loadReadingProgress("conv_a"))

            mirror.wipe()
            assertNull(reader.loadReadingProgress("conv_a"))
            reader.recordReadingProgress("conv_a", progress, flush = true)
            assertNull(reader.loadReadingProgress("conv_a"))
        } finally {
            reader.closeAndAwait()
            owner.cancel()
        }

        val restartedOwner = CoroutineScope(coroutineContext + SupervisorJob())
        val reopened = EncryptedConversationMirror(context, accountScope, key)
        val restarted = createController(restartedOwner, reopened, primary = true)
        try {
            assertNull(restarted.loadReadingProgress("conv_a"))
        } finally {
            restarted.closeAndAwait()
            restartedOwner.cancel()
        }
    }

    @Test fun 基线替换清除没有正文记录的历史进度且丢弃旧读取结果() = runTest {
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val dispatcher = StandardTestDispatcher(testScheduler)
        val visit = ConversationReadingProgress(emptyList())
        val saved = EncryptedConversationMirror(context, accountScope, key, dispatcher)
        val writer = createController(owner, saved, primary = false)
        writer.recordReadingProgress("conv_obsolete", visit)
        writer.recordReadingProgress("conv_retained", visit)
        writer.recordReadingProgress("conv_damaged", visit)
        writer.closeAndAwait()
        saved.closeStore()
        damageReadingPosition("conv_damaged")

        val mirror = EncryptedConversationMirror(context, accountScope, key, dispatcher)
        val reader = createController(owner, mirror, primary = false)
        val waitingRead = PausedReadingResume()
        try {
            val loading = async(waitingRead, start = CoroutineStart.UNDISPATCHED) { reader.loadReadingProgress("conv_obsolete") }
            val resume = waitingRead.pending.await()
            try {
                reader.recordReadingProgress("conv_pending", visit)
                assertEquals(visit, reader.cachedReadingProgress("conv_pending"))
                val retained = ConversationSummary(ConversationId("conv_retained"), "保留的会话", 2)
                assertTrue(mirror.installBaseline(listOf(retained), emptyMap(), "evt_baseline"))
            } finally {
                resume.run()
            }
            assertNull(loading.await())
            assertNull(reader.loadReadingProgress("conv_pending"))
            assertEquals(visit, reader.loadReadingProgress("conv_retained"))
        } finally {
            reader.closeAndAwait()
            mirror.closeStore()
            owner.cancel()
        }
        assertReopenedVisits(visit)
    }

    private suspend fun assertReopenedVisits(visit: ConversationReadingProgress) {
        val owner = CoroutineScope(SupervisorJob())
        val reopened = EncryptedConversationMirror(context, accountScope, key)
        val reader = createController(owner, reopened, primary = false)
        try {
            assertNull(reader.loadReadingProgress("conv_obsolete"))
            assertNull(reader.loadReadingProgress("conv_pending"))
            assertNull(reader.loadReadingProgress("conv_damaged"))
            assertEquals(visit, reader.loadReadingProgress("conv_retained"))
            assertNull(reader.state.value.notice)
        } finally {
            reader.closeAndAwait()
            reopened.closeStore()
            owner.cancel()
        }
    }

    private fun damageReadingPosition(id: String) {
        testDatabase().use { database ->
            val statement = "UPDATE records SET payload=? WHERE lookup_key=?"
            database.execSQL(statement, arrayOf(byteArrayOf(1), digest("reading-progress:$id")))
        }
    }

    /** 等到全部读取完成，再在返回界面之前替换基线。 */
    private class PausedReadingResume : CoroutineDispatcher() {
        val pending = CompletableDeferred<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            check(pending.complete(block))
        }
    }

    @Test fun 损坏位置可以独立报错并由新的有效位置修复() = runBlocking {
        EncryptedDocuments(context, documentScope(), key).write("reading-progress:conv_a",
            """{"version":1,"marks":[{"key":"reply_a","offset":100,"prefixDigest":"invalid"}]}""".toByteArray())
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val mirror = EncryptedConversationMirror(context, accountScope, key)
        val writer = createController(owner, mirror, primary = true)
        val progress = sampleProgress()
        val target = AssistantReadingTarget("test_assistant", "conv_a", 1)
        try {
            val recovered = writer.loadAssistantReadingState(target)
            assertTrue(recovered.available)
            assertNull(recovered.progress)
            assertEquals("READING_PROGRESS_READ_FAILED", writer.state.value.notice)
            writer.recordReadingProgress("conv_a", progress)
        } finally {
            writer.closeAndAwait()
            owner.cancel()
        }

        val restartedOwner = CoroutineScope(coroutineContext + SupervisorJob())
        val reopened = EncryptedConversationMirror(context, accountScope, key)
        val restarted = createController(restartedOwner, reopened, primary = true)
        try {
            val repaired = restarted.loadAssistantReadingState(target)
            assertTrue(repaired.available)
            assertEquals(progress, repaired.progress)
        } finally {
            restarted.closeAndAwait()
            restartedOwner.cancel()
        }
    }

    @Test
    fun workspaceFactoryPropagatesAndUpdatesSteeringCapability() = runTest {
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val mirror = EncryptedConversationMirror(context, accountScope, key)
        val offline = OfflineMirrorRepository(mirror)
        val repo = HotSwappableConversationRepository(offline, owner)
        val media = EncryptedHistoryMediaCache(context, accountScope, keyProvider = key)
        val factory = RemoteWorkspaceControllerFactory(context, key, { emptySet() }, { _, _, _, _ -> })
        val noSteer = factory.create(
            owner, repo, HostCatalog, mirror, media, null, accountScope, AtomicReference(),
            primarySurface = false, initialOnline = false, capabilitiesOverride = setOf(SessionCapability.SEND),
        )
        val withSteer = factory.create(
            owner, repo, HostCatalog, mirror, media, null, accountScope, AtomicReference(),
            primarySurface = false, initialOnline = true,
            capabilitiesOverride = setOf(SessionCapability.SEND, SessionCapability.STEER),
        )
        try {
            assertFalse("不含 STEER（如 Antigravity/ACP）时必须禁用引导", noSteer.state.value.steeringSupported)
            assertTrue("含 STEER（如 Codex/DSH）时应允许引导", withSteer.state.value.steeringSupported)
            noSteer.applyOnlineCapabilities(setOf(SessionCapability.SEND, SessionCapability.STEER))
            assertTrue(noSteer.state.value.steeringSupported)
            noSteer.applyOnlineCapabilities(setOf(SessionCapability.SEND))
            assertFalse(noSteer.state.value.steeringSupported)
        } finally {
            noSteer.closeAndAwait()
            withSteer.closeAndAwait()
            owner.cancel()
        }
    }

    private fun sampleProgress() = ConversationReadingProgress(listOf(
        ReplyReadingMark("reply_a", "gen_a", null, 100, "ZAuR5sV0z7JRR7B37/Sf/vRovY9nlz2acuzaudTzd0g="),
    ))

    private fun createController(
        owner: CoroutineScope,
        mirror: EncryptedConversationMirror,
        primary: Boolean,
        local: ConversationScope = accountScope,
    ): WorkbenchController {
        val offline = OfflineMirrorRepository(mirror)
        return RemoteWorkspaceControllerFactory(context, key, { emptySet() }, { _, _, _, _ -> }).create(
            owner, HotSwappableConversationRepository(offline, owner), HostCatalog, mirror,
            EncryptedHistoryMediaCache(context, local, keyProvider = key), null, local, AtomicReference(),
            primarySurface = primary, initialOnline = false,
        )
    }

    private object HostCatalog : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) =
            AgentCommandCatalog(CatalogVersion("test"), emptyList())
    }
}
