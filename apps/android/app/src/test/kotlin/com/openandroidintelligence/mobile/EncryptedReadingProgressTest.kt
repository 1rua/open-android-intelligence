package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.EncryptedHistoryMediaCache
import com.openandroidintelligence.mobile.conversations.HotSwappableConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        val completeText = "字".repeat(500)
        try {
            main.openThread("conv_a")
            assistant.openThread("conv_a")
            mirror.saveThreadsDurably(listOf(ConversationSummary(ConversationId("conv_a"), "会话", 1)))
            main.recordReadingProgress("conv_a", progress)
            assertEquals(progress, assistant.loadReadingProgress("conv_a"))
            assertEquals(progress, bubble.loadReadingProgress("conv_a"))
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
