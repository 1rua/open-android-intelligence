package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.assistant.decodeTurnFileChanges
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkbenchControllerTurnDiffTest {
    @Test
    fun livePureDiffKeepsItsBodyAfterOlderHistoryBackfill() = runTest {
        val host = HistoryHost(history())
        val controller = openController(host)
        try {
            val live = diff("live-patch")
            host.events.emit(update(TURN, live))
            runCurrent()
            assertEquals(listOf(TURN), controller.state.value.turnFileChangesByGeneration.keys.toList())

            // 六份各 8 KiB 的旧补丁会用完共享正文额度。
            val patchPrefixLength = requireNotNull(diff("").files.single().unifiedDiff).length
            val largePatch = diff("x".repeat(8 * 1024 - patchPrefixLength))
            val older = List(6) { "earlier-$it" to largePatch }
            host.readHistory = { history(*older.toTypedArray()) }
            controller.retryTimeline()
            runCurrent()

            val state = controller.state.value
            assertNull(state.generationId)
            assertEquals(listOf(TURN), state.recentLiveTurnFileChangeGenerationIds)
            val displayOrder = older.map { it.first } + TURN
            assertEquals(displayOrder, state.turnFileChangesByGeneration.keys.toList())

            val decoded = readAssistantFileChanges(state)
            assertEquals(displayOrder, decoded.keys.toList())
            assertEquals(live.files.single().unifiedDiff, decoded.getValue(TURN).files.single().unifiedDiff)
        } finally {
            controller.close()
        }
    }

    @Test
    fun laterPatchRevisionsDoNotPromoteEarlierTurns() = runTest {
        val historical = "historical-turn"
        val host = HistoryHost(history(historical to diff("history")))
        val controller = openController(host)
        try {
            host.events.emit(update(OLDER_TURN, diff("earlier-live")))
            host.events.emit(update(TURN, diff("later-live")))
            runCurrent()

            val updated = diff("earlier-live-revised")
            val updatedHistory = diff("history-revised")
            host.events.emit(update(OLDER_TURN, updated).copy(eventId = "late-update", occurredAt = 400))
            host.events.emit(update(historical, updatedHistory).copy(occurredAt = 500))
            runCurrent()

            val state = controller.state.value
            assertEquals(listOf(TURN, OLDER_TURN), state.recentLiveTurnFileChangeGenerationIds)
            assertEquals(listOf(historical, OLDER_TURN, TURN), state.turnFileChangesByGeneration.keys.toList())
            assertEquals(updated, state.turnFileChangesByGeneration.getValue(OLDER_TURN))
            assertEquals(updatedHistory, state.turnFileChangesByGeneration.getValue(historical))
        } finally {
            controller.close()
        }
    }

    @Test
    fun reloadKeepsLivePatchAcrossGenerationAlias() = runTest {
        val host = HistoryHost(history())
        val controller = openController(host)
        try {
            host.events.emit(update(TURN, diff("before-alias")))
            host.events.emit(update(OLDER_TURN, diff("before-reload")))
            runCurrent()
            val earlier = diff("earlier-history")
            val stalePage = history(
                TURN to diff("stale"), PROVISIONAL_TURN to diff("stale-alias"), OLDER_TURN to earlier,
            )
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            host.readHistory = {
                readStarted.complete(Unit)
                releaseRead.await()
                stalePage
            }
            controller.retryTimeline()
            runCurrent()
            assertTrue(readStarted.isCompleted)

            val live = diff("live-patch", STEP)
            host.events.emit(execution(PROVISIONAL_TURN))
            host.events.emit(update(PROVISIONAL_TURN, live))
            runCurrent()
            assertEquals(live, controller.state.value.turnFileChangesByGeneration[PROVISIONAL_TURN])
            host.events.emit(execution(TURN))
            runCurrent()
            assertEquals(live, controller.state.value.turnFileChangesByGeneration[TURN])

            releaseRead.complete(Unit)
            runCurrent()
            val summaries = controller.state.value.turnFileChangesByGeneration
            assertEquals(live, summaries[TURN])
            assertEquals(earlier, summaries[OLDER_TURN])
            assertFalse(PROVISIONAL_TURN in summaries)
            assertEquals(listOf(OLDER_TURN, TURN), controller.state.value.recentLiveTurnFileChangeGenerationIds)
        } finally {
            controller.close()
        }
    }

    @Test
    fun reloadKeepsAuthoritativeClearWhilePersistingDeletions() = runTest {
        val persistence = DeletionPersistence()
        val initial = diff("initial")
        val host = HistoryHost(history(TURN to initial))
        val controller = openController(host, persistence)
        try {
            assertEquals(initial, controller.state.value.turnFileChangesByGeneration[TURN])
            host.events.emit(update(PROVISIONAL_TURN, diff("older-alias", STEP)))
            runCurrent()
            val earlier = diff("earlier-history")
            val stalePage = history(TURN to diff("stale", STEP), OLDER_TURN to earlier)
                .copy(deletedMessageIds = setOf(DELETED_MESSAGE))
            host.readHistory = { stalePage }
            controller.retryTimeline()
            runCurrent()
            assertTrue(persistence.deletionStarted.isCompleted)
            assertFalse(OLDER_TURN in controller.state.value.turnFileChangesByGeneration)

            val clear = TurnFileChangeSummary(emptyList(), null, null, authoritativeTurnDiff = true)
            host.events.emit(update(TURN, clear))
            runCurrent()
            assertEquals(clear, controller.state.value.turnFileChangesByGeneration[TURN])

            persistence.releaseDeletion.complete(Unit)
            runCurrent()
            assertTrue(persistence.loadSendAtoms(thread.value).single().isDeleted)
            val summaries = controller.state.value.turnFileChangesByGeneration
            assertEquals(clear, summaries[TURN])
            assertEquals(earlier, summaries[OLDER_TURN])
            assertFalse(PROVISIONAL_TURN in summaries)
        } finally {
            controller.close()
        }
    }

    @Test
    fun fullHistoryReloadRetainsLiveDiffAndSkipsSameTurnStalePatch() = runTest {
        val host = HistoryHost(history())
        val controller = openController(host)
        try {
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val older = (1..512).map { "old-$it" to diff("earlier-$it") }
            host.readHistory = {
                readStarted.complete(Unit)
                releaseRead.await()
                history(*(older + (TURN to diff("stale"))).toTypedArray())
            }
            controller.retryTimeline()
            runCurrent()
            assertTrue(readStarted.isCompleted)

            val live = diff("latest-revision")
            host.events.emit(update(TURN, live))
            runCurrent()
            assertEquals(live, controller.state.value.turnFileChangesByGeneration[TURN])

            releaseRead.complete(Unit)
            runCurrent()
            val summaries = controller.state.value.turnFileChangesByGeneration
            assertEquals(512, summaries.size)
            assertEquals(live, summaries[TURN])
            assertEquals(older.last().second, summaries[older.last().first])
            assertFalse(older.first().first in summaries)
        } finally {
            controller.close()
        }
    }

    @Test
    fun fullHistoryReloadRetainsDiffReceivedBeforeReadingStarted() = runTest {
        val host = HistoryHost(history())
        val controller = openController(host)
        try {
            val live = diff("arrived-before-history")
            host.events.emit(update(TURN, live))
            runCurrent()
            assertEquals(live, controller.state.value.turnFileChangesByGeneration[TURN])

            val older = (1..512).map { "old-$it" to diff("earlier-$it") }
            host.readHistory = { history(*(listOf(TURN to live) + older).toTypedArray()) }
            controller.retryTimeline()
            runCurrent()

            val summaries = controller.state.value.turnFileChangesByGeneration
            assertEquals(512, summaries.size)
            assertEquals(live, summaries[TURN])
            assertEquals(TURN, summaries.keys.last())
            assertFalse(older.first().first in summaries)
        } finally {
            controller.close()
        }
    }

    private fun TestScope.openController(
        host: HistoryHost,
        persistence: WorkbenchPersistence? = null,
    ): WorkbenchController {
        val controller = WorkbenchController(
            workbenchTestScope(), host, object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("test"), emptyList())
            }, { ConversationScope("profile", "gateway", "account", "install") },
            persistence = persistence,
            persistenceDispatcher = StandardTestDispatcher(testScheduler),
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
        runCurrent()
        controller.openThread(thread.value)
        runCurrent()
        return controller
    }

    private fun update(turn: String, summary: TurnFileChangeSummary) =
        VerifiedConversationEvent.TurnFileChangesUpdated("diff-$turn", 300, thread, turn, summary)

    private fun execution(turn: String) = VerifiedConversationEvent.ExecutionStepsUpdated(
        "execution-$turn", 200, thread, turn, 1,
        listOf(NativeExecutionStep(STEP, "step-$turn", "apply_patch", "{}")),
    )

    private fun diff(revision: String, stepId: String? = null): TurnFileChangeSummary {
        val file = FileChangeEntry(
            "source.kt", kind = FileChangeKind.MODIFY, addedLines = 1, removedLines = 1,
            unifiedDiff = "diff --git a/source.kt b/source.kt\n--- a/source.kt\n+++ b/source.kt\n" +
                "@@ -1 +1 @@\n-old\n+$revision\n",
            sourceStepId = stepId,
        )
        return TurnFileChangeSummary(listOf(file), 1, 1, authoritativeTurnDiff = true)
    }

    private fun history(vararg summaries: Pair<String, TurnFileChangeSummary>) = TimelinePage(
        messages = emptyList(), nextCursor = null, turnFileChanges = mapOf(*summaries),
    )

    private fun readAssistantFileChanges(state: WorkbenchUiState): Map<String, TurnFileChangeSummary> {
        val entries = (state.displayedTimeline as? Loadable.Ready)?.value.orEmpty()
        assertTrue(entries.isEmpty())
        val dto = AssistantStateDto(
            generationId = state.generationId,
            turnFileChangesByGeneration = state.turnFileChangesByGeneration.mapValues { (_, summary) -> summary.toAssistantDto() },
            recentLiveTurnFileChangeGenerationIds = state.recentLiveTurnFileChangeGenerationIds,
        )
        val frame = requireNotNull(AssistantStateFrames.build("test-session", dto, entries, protectedMessageId = null))
        return try {
            val payload = requireNotNull(frame.data.getString("state"))
            decodeTurnFileChanges(requireNotNull(decodeState(payload)))
        } finally {
            frame.recycle()
        }
    }

    private class HistoryHost(initialHistory: TimelinePage) : ConversationRepository {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        var readHistory: suspend () -> TimelinePage = { initialHistory }

        override fun observeEvents(scope: ConversationScope) = events
        override suspend fun timeline(conversationId: String, page: PageRequest) = readHistory()
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
            ConversationPage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            error("UNEXPECTED_CREATE")
        override suspend fun submitMessage(message: OutgoingMessage) = error("UNEXPECTED_SUBMIT")
        override suspend fun submitBatch(batch: MessageBatch) = error("UNEXPECTED_SUBMIT")
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }

    private class DeletionPersistence : AwaitableWorkbenchPersistence {
        val deletionStarted = CompletableDeferred<Unit>()
        val releaseDeletion = CompletableDeferred<Unit>()
        private var storedCheckpoint: WorkbenchCheckpoint? = null
        private var storedAtoms = listOf(
            LocalSendAtom(thread, ClientMessageId("client"), listOf(MessagePart.Text("original")), 100)
                .accepted(DELETED_MESSAGE),
        )

        override fun load() = storedCheckpoint
        override fun save(checkpoint: WorkbenchCheckpoint) {
            storedCheckpoint = checkpoint
        }

        override fun loadSendAtoms(conversationId: String) = storedAtoms
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) {
            storedAtoms = atoms
        }

        override suspend fun saveSendAtomsDurably(conversationId: String, atoms: List<LocalSendAtom>) {
            deletionStarted.complete(Unit)
            releaseDeletion.await()
            saveSendAtoms(conversationId, atoms)
        }

        override suspend fun loadTimeline(conversationId: String): TimelinePage? = null
        override suspend fun loadKnownMediaMessages(): List<TimelineMessage> = emptyList()
        override suspend fun saveCheckpoint(checkpoint: WorkbenchCheckpoint) = save(checkpoint)
        override suspend fun flush() = Unit
        override suspend fun closeStore() = Unit
    }

    private companion object {
        val thread = ConversationId("thread")
        const val TURN = "current-turn"
        const val PROVISIONAL_TURN = "request:current-turn"
        const val OLDER_TURN = "older-turn"
        const val STEP = "edit-step"
        const val DELETED_MESSAGE = "deleted-message"
    }
}
