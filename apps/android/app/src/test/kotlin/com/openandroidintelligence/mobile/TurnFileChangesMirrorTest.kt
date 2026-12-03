package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamHealthSource
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.SavedComposerDraft
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.conversationId
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.files
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.generationId
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.historyPage
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.legacyDocuments
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.scope
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.step
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.timelineRepository
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.toolStep
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.withMirror
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import com.openandroidintelligence.mobile.plugins.EncryptedDocuments
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TurnFileChangesMirrorTest {
    @Test fun executionStepDiffsRoundTripAfterReopeningEncryptedMirror() = runBlocking {
        withMirror { mirror ->
            val row = TimelineMessage(
                id = "reply",
                sender = "assistant",
                parts = listOf(MessagePart.Text("Changes applied")),
                timestamp = 1,
                conversationId = conversationId,
                executionSteps = listOf(step),
                timelineSteps = listOf(toolStep),
                bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            )
            mirror.saveTimeline(conversationId.value, TimelinePage(listOf(row), null))
        }
        withMirror { reopened ->
            val row = requireNotNull(reopened.loadTimeline(conversationId.value)).messages.single()
            assertEquals(listOf(step), row.executionSteps)
            assertEquals(listOf(toolStep), row.timelineSteps)
        }
    }

    @Test fun legacyEncryptedTimelineDecodesMissingDiffsAndUnknownChangeKinds() = runBlocking {
        val oldStep = mapOf(
            "stepId" to "old_step", "eventId" to "evt_old_step", "toolName" to "edit",
            "arguments" to "{}", "status" to "COMPLETED",
        )
        val futureStep = oldStep + mapOf(
            "stepId" to "future_step",
            "fileChanges" to listOf(mapOf("path" to "example.txt", "kind" to "FUTURE_KIND")),
        )
        val message = mapOf(
            "id" to "legacy_reply", "sender" to "assistant", "state" to "CONFIRMED", "timestamp" to 1,
            "parts" to listOf(mapOf("type" to "text", "text" to "Legacy reply")),
            "bodyOrigin" to "REMOTE_VISIBLE", "executionSteps" to listOf(oldStep, futureStep),
        )
        legacyDocuments().write(
            "timeline:${conversationId.value}",
            Json.canonical(Json.of(mapOf("messages" to listOf(message)))).encodeToByteArray(),
        )

        withMirror { mirror ->
            val row = requireNotNull(mirror.loadTimeline(conversationId.value)).messages.single()
            val steps = row.executionSteps.associateBy { it.stepId }
            assertTrue(steps.getValue("old_step").fileChanges.isEmpty())
            val expected = FileChangeEntry(path = "example.txt", kind = FileChangeKind.UNKNOWN)
            assertEquals(listOf(expected), steps.getValue("future_step").fileChanges)
            assertTrue(mirror.readTurnFileChanges(conversationId.value).isEmpty())
        }
    }

    @Test fun authoritativeTurnDiffsSurviveReopeningAndCanBeClearedByAnEmptySnapshot() = runBlocking {
        val summary = TurnFileChangeSummary(files, totalAddedLines = 2, totalRemovedLines = 1, authoritativeTurnDiff = true)
        val empty = TurnFileChangeSummary(emptyList(), null, null, authoritativeTurnDiff = true)
        val first = turnDiff(conversationId, "turn:first", summary, "evt_first")
        val otherTurn = turnDiff(conversationId, "turn:second", summary, "evt_second")
        withMirror { mirror ->
            withMirror { concurrent ->
                assertTrue(concurrent.readTurnFileChanges(conversationId.value).isEmpty())
                coroutineScope {
                    val secondCommit = async { concurrent.applyAndCommit(otherTurn) }
                    mirror.applyAndCommit(first)
                    secondCommit.await()
                }
                val updated = turnSummary("live-updated.txt")
                concurrent.applyAndCommit(first.copy(eventId = "evt_updated", summary = updated))
                assertEquals(updated, mirror.readTurnFileChanges(conversationId.value)[first.generationId])
                mirror.applyAndCommit(first.copy(eventId = "evt_empty", summary = empty))
                val oldPage = historyPage(summary, turnId = first.generationId)
                assertEquals(empty, concurrent.commitTimeline(conversationId.value, oldPage, null)
                    .turnFileChanges[first.generationId])
                assertEquals("evt_empty", concurrent.loadCursor(scope.accountId))
            }
        }
        withMirror { reopened ->
            val expected = mapOf(first.generationId to empty, otherTurn.generationId to summary)
            assertEquals(expected, reopened.readTurnFileChanges(conversationId.value))
            reopened.apply(first.copy(summary = summary.copy(authoritativeTurnDiff = false)))
            assertEquals(expected, reopened.readTurnFileChanges(conversationId.value))
        }
    }

    @Test fun directHistorySaveCommitAndMergeKeepLiveDiffFromAnotherHandle() = runBlocking {
        val id = conversationId.value
        val history = historyPage(turnSummary("old.txt"), snapshotRevision = 100)
        val live = turnSummary("live.txt")
        val expected = mapOf(generationId to live)
        withMirror { reader ->
            withMirror { writer ->
                reader.saveTimeline(id, history)
                assertEquals(history.turnFileChanges, reader.readTurnFileChanges(id))
                writer.applyAndCommit(turnDiff(conversationId, generationId, live, "evt_live"))

                assertEquals(expected, reader.mergeTimeline(id, history).turnFileChanges)
                reader.saveTimeline(id, history)
                assertEquals(expected, reader.readTurnFileChanges(id))
                val readVersion = reader.beginTurnFileChangeRead()
                assertEquals(expected, reader.commitTimeline(id, history, null, readVersion).turnFileChanges)
            }
        }
        withMirror { reopened ->
            assertEquals(expected, reopened.readTurnFileChanges(id))
            assertEquals(expected, requireNotNull(reopened.loadTimeline(id)).turnFileChanges)
        }
    }

    @Test fun remoteHistoryInFlightCannotOverwriteLiveDiffCommittedByAnotherHandle() = runBlocking {
        val id = conversationId.value
        val history = historyPage(turnSummary("old.txt"))
        val live = TurnFileChangeSummary(files, totalAddedLines = 2, totalRemovedLines = 1, authoritativeTurnDiff = true)
        val expected = mapOf(generationId to live)
        val historyCaptured = CompletableDeferred<Unit>()
        val returnHistory = CompletableDeferred<Unit>()
        withMirror { reader ->
            withMirror { writer ->
                val repo = MirroredConversationRepository(timelineRepository { _, _ ->
                    historyCaptured.complete(Unit)
                    returnHistory.await()
                    history
                }, reader)
                withTimeout(5_000L) {
                    val pending = async { repo.timeline(id, PageRequest()) }
                    historyCaptured.await()
                    writer.applyAndCommit(turnDiff(conversationId, generationId, live, "evt_live"))
                    returnHistory.complete(Unit)

                    assertEquals(expected, pending.await().turnFileChanges)
                }
            }
        }
        withMirror { reopened ->
            assertEquals(expected, requireNotNull(reopened.loadTimeline(id)).turnFileChanges)
        }
    }

    @Test fun lateHistoryCannotOverwriteNewerHistoryFromAnotherHandleWithSameSnapshotRevision() = runBlocking {
        val id = conversationId.value
        val extra = turnSummary("another-turn.txt")
        val older = historyPage(turnSummary("older.txt"), snapshotRevision = 42).let {
            it.copy(turnFileChanges = it.turnFileChanges + ("turn:2" to extra))
        }
        val newer = historyPage(turnSummary("newer.txt"), snapshotRevision = 42)
        val expected = newer.turnFileChanges + ("turn:2" to extra)
        val olderCaptured = CompletableDeferred<Unit>()
        val returnOlder = CompletableDeferred<Unit>()
        withMirror { olderHandle ->
            withMirror { newerHandle ->
                val olderRepo = MirroredConversationRepository(timelineRepository { _, _ ->
                    olderCaptured.complete(Unit)
                    returnOlder.await()
                    older
                }, olderHandle)
                val newerRepo = MirroredConversationRepository(timelineRepository { _, _ -> newer }, newerHandle)
                withTimeout(5_000L) {
                    val pending = async { olderRepo.timeline(id, PageRequest()) }
                    olderCaptured.await()
                    assertEquals(newer.turnFileChanges, newerRepo.timeline(id, PageRequest()).turnFileChanges)
                    returnOlder.complete(Unit)

                    assertEquals(expected, pending.await().turnFileChanges)
                    assertEquals(expected, newerHandle.mergeTimeline(id, older).turnFileChanges)
                }
            }
        }
        withMirror { reopened ->
            assertEquals(expected, reopened.readTurnFileChanges(id))
        }
    }

    @Test fun reservedReadVersionsSurviveReopenAndOrderHistoryEvenWhenHostRevisionDecreases() = runBlocking {
        val id = conversationId.value
        val older = historyPage(turnSummary("older.txt"), snapshotRevision = 100)
        val newer = historyPage(turnSummary("newer.txt"), snapshotRevision = 1)
        val olderRead = withMirror { it.beginTurnFileChangeRead() }
        val newerRead = withMirror { it.beginTurnFileChangeRead() }
        assertTrue(newerRead > olderRead)
        withMirror { mirror ->
            assertEquals(older.turnFileChanges, mirror.commitTimeline(id, older, null, olderRead).turnFileChanges)
            assertEquals(newer.turnFileChanges, mirror.commitTimeline(id, newer, null, newerRead).turnFileChanges)
        }
        withMirror { reopened ->
            assertEquals(newer.turnFileChanges, reopened.commitTimeline(id, older, null, olderRead).turnFileChanges)
            assertTrue(reopened.beginTurnFileChangeRead() > newerRead)
        }
    }

    @Test fun legacyTurnDiffWithoutSourceOrVersionRemainsReadableAndCanBeRefreshed() = runBlocking {
        val id = conversationId.value
        val old = turnSummary("legacy.txt")
        val newPage = historyPage(turnSummary("refreshed.txt"))
        val legacy = legacyDocuments()
        legacy.write("turn-file-change-index:$id", Json.canonical(Json.of(mapOf(
            "generationIds" to listOf(generationId),
        ))).encodeToByteArray())
        legacy.write("turn-file-change:$id:$generationId", Json.canonical(Json.of(mapOf(
            "files" to listOf(mapOf("path" to "legacy.txt", "kind" to "CREATE", "addedLines" to 1)),
            "totalAddedLines" to 1,
        ))).encodeToByteArray())

        withMirror { mirror ->
            assertEquals(mapOf(generationId to old), requireNotNull(mirror.loadTimeline(id)).turnFileChanges)
            val readVersion = mirror.beginTurnFileChangeRead()
            assertEquals(newPage.turnFileChanges, mirror.commitTimeline(id, newPage, null, readVersion).turnFileChanges)
        }
        withMirror { reopened ->
            assertEquals(newPage.turnFileChanges, reopened.readTurnFileChanges(id))
        }
    }

    @Test fun failedLiveCommitRollsBackDiffIndexAndVersionAcrossHandles() = runBlocking {
        val id = conversationId.value
        val history = historyPage(turnSummary("old.txt"))
        withMirror { reader ->
            withMirror { writer ->
                reader.saveTimeline(id, history)
                val readVersion = reader.beginTurnFileChangeRead()
                val live = turnDiff(conversationId, "turn:uncommitted", turnSummary("live.txt"), "invalid\u0000cursor")

                val failure = runCatching { writer.applyAndCommit(live) }.exceptionOrNull()

                assertEquals("SNAPSHOT_BASELINE_INVALID", failure?.message)
                assertEquals(history.turnFileChanges, reader.readTurnFileChanges(id))
                assertEquals(readVersion + 1L, reader.beginTurnFileChangeRead())
            }
        }
        withMirror { reopened ->
            assertEquals(history.turnFileChanges, reopened.readTurnFileChanges(id))
        }
    }

    @Test fun deletingConversationRemovesItsDiffsAndDiscardsLateEventsAcrossMirrorHandles() = runBlocking {
        val otherConversation = ConversationId("conv_ab")
        val summary = TurnFileChangeSummary(files, totalAddedLines = 2, totalRemovedLines = null, authoritativeTurnDiff = true)
        val diff = turnDiff(conversationId, "same_turn", summary, "evt_a")
        val otherDiff = turnDiff(otherConversation, diff.generationId, summary, "evt_b")
        withMirror { writer ->
            writer.applyAndCommit(diff)
            writer.applyAndCommit(otherDiff)
            withMirror { remover ->
                assertEquals(mapOf(diff.generationId to summary), writer.readTurnFileChanges(conversationId.value))
                remover.deleteConversation(conversationId.value)
                val late = diff.copy(eventId = "evt_late")
                writer.applyAndCommit(late)
                assertNull(writer.projectEvent(late))
                assertTrue(writer.readTurnFileChanges(conversationId.value).isEmpty())
            }
        }
        withMirror { reopened ->
            assertTrue(reopened.readTurnFileChanges(conversationId.value).isEmpty())
            assertEquals(mapOf(otherDiff.generationId to summary), reopened.readTurnFileChanges(otherConversation.value))
        }
    }

    @Test fun checkpointOrganizationUpdatePreservesDraftAndRejectsOlderRevisions() = runBlocking {
        val initial = ConversationOrganization(
            revision = 1,
            sortMode = ConversationSortMode.CUSTOM,
            customOrder = listOf(conversationId.value, "conv_b"),
        )
        val latest = initial.copy(revision = 2, customOrder = initial.customOrder.reversed())
        val original = WorkbenchCheckpoint(
            threads = listOf(ConversationSummary(conversationId, "Work", 1), ConversationSummary(ConversationId("conv_b"), "Other", 2)),
            threadId = conversationId.value,
            title = "Work",
            messages = emptyList(),
            revisions = emptyMap(),
            draft = "Keep my draft",
            draftRevision = 4,
            attachments = emptyList(),
            submission = null,
            renamedThreads = emptySet(),
            eventIds = emptySet(),
            organization = initial,
            draftExplicit = true,
            composerDrafts = listOf(SavedComposerDraft("conv_b", "Keep other draft", 1, emptyList())),
        )

        withMirror { mirror ->
            mirror.updateCheckpointOrganization(latest)
            assertNull(mirror.load())
            mirror.save(original)
            val before = requireNotNull(mirror.load())
            withMirror { otherHandle ->
                otherHandle.updateCheckpointOrganization(latest)
                assertEquals(before.copy(organization = latest), mirror.load())
                assertEquals(latest, OfflineMirrorRepository(mirror).readOrganization())
            }
            mirror.updateCheckpointOrganization(initial)
            mirror.save(original.copy(draft = "New draft", draftRevision = 5, draftVersion = 5))
        }
        withMirror { reopened ->
            val checkpoint = requireNotNull(reopened.load())
            assertEquals("New draft", checkpoint.draft)
            assertEquals(original.composerDrafts, checkpoint.composerDrafts)
            assertEquals(latest, checkpoint.organization)
        }
    }

    private fun turnDiff(
        id: ConversationId,
        generationId: String,
        summary: TurnFileChangeSummary,
        eventId: String,
    ) = VerifiedConversationEvent.TurnFileChangesUpdated(eventId, 1, id, generationId, summary)

    private fun turnSummary(path: String) = TurnFileChangeSummary(
        files = listOf(FileChangeEntry(path = path, kind = FileChangeKind.CREATE, addedLines = 1)),
        totalAddedLines = 1,
        totalRemovedLines = null,
        authoritativeTurnDiff = true,
    )
}

internal object TurnFileChangesMirrorFixture {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    val scope = ConversationScope("file_changes", "https://mirror.example", "account_a", "install_a")
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 19 }, "AES")
        override fun delete() = Unit
    }
    val conversationId = ConversationId("conv_a")
    val generationId = "turn:1"
    val files = listOf(
        FileChangeEntry(
            path = "src/new.json",
            oldPath = "src/old.json",
            kind = FileChangeKind.RENAME,
            addedLines = 2,
            removedLines = 1,
            unifiedDiff = "@@ -1 +1,2 @@\n-null\n+{\n+}\n",
            oldText = "null",
            newText = "{\n}\n",
            sourceStepId = "patch_1",
        ),
        FileChangeEntry(path = "README.md", kind = FileChangeKind.MODIFY, addedLines = 0, newText = ""),
    )
    val step = NativeExecutionStep(
        stepId = "patch_1",
        eventId = "evt_patch_1",
        toolName = "apply_patch",
        arguments = "{}",
        status = NativeExecutionStatus.COMPLETED,
        fileChanges = files,
    )
    val toolStep = ExecutionTimelineStep.ToolCallStep(step = step, bodyOffset = 0, orderIndex = 0)

    fun historyPage(summary: TurnFileChangeSummary, snapshotRevision: Long? = null, turnId: String = generationId) =
        TimelinePage(emptyList(), null, snapshotRevision, turnFileChanges = mapOf(turnId to summary))

    fun timelineRepository(read: suspend (String, PageRequest) -> TimelinePage): ConversationRepository =
        object : ConversationRepository, GenerationTracker, StreamHealthSource {
            override val generationId = MutableStateFlow<String?>(null)
            override val generationState = MutableStateFlow(GenerationState.IDLE)
            override val streamHealth = flowOf(StreamHealth.LIVE)
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
                ConversationPage(listOf(ConversationSummary(conversationId, "Diff Thread", 10)), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation =
                error("unused")
            override suspend fun timeline(conversationId: String, page: PageRequest) = read(conversationId, page)
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("unused")
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = error("unused")
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }

    fun legacyDocuments(): EncryptedDocuments {
        val documentScope = "conversation-mirror-v1:" + Json.canonical(Json.of(
            listOf(scope.profileId, scope.gatewayId, scope.accountId, scope.installId),
        ))
        return EncryptedDocuments(context, documentScope, key)
    }

    suspend fun <T> withMirror(block: suspend (EncryptedConversationMirror) -> T): T {
        val mirror = EncryptedConversationMirror(context, scope, key)
        return try {
            block(mirror)
        } finally {
            mirror.closeStore()
        }
    }
}
