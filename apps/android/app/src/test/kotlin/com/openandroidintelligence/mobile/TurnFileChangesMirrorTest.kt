package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.assistant.AssistantFileChangeDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.assistant.decodeTimeline
import com.openandroidintelligence.conversation.assistant.encodeState
import com.openandroidintelligence.conversation.assistant.toDto
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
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
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamHealthSource
import com.openandroidintelligence.conversation.state.SavedComposerDraft
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import com.openandroidintelligence.mobile.plugins.EncryptedDocuments
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val scope = ConversationScope("file_changes", "https://mirror.example", "account_a", "install_a")
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 19 }, "AES")
        override fun delete() = Unit
    }
    private val conversationId = ConversationId("conv_a")
    private val files = listOf(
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
    private val step = NativeExecutionStep(
        stepId = "patch_1",
        eventId = "evt_patch_1",
        toolName = "apply_patch",
        arguments = "{}",
        status = NativeExecutionStatus.COMPLETED,
        fileChanges = files,
    )
    private val toolStep = ExecutionTimelineStep.ToolCallStep(step = step, bodyOffset = 0, orderIndex = 0)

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
        val documentScope = "conversation-mirror-v1:" + Json.canonical(Json.of(
            listOf(scope.profileId, scope.gatewayId, scope.accountId, scope.installId),
        ))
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
        EncryptedDocuments(context, documentScope, key).write(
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
                mirror.applyAndCommit(first.copy(eventId = "evt_empty", summary = empty))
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

    @Test fun assistantStateRoundTripsFileChangesInBothStepRepresentations() {
        val dto = TimelineEntry(
            key = "assistant_reply",
            sender = "assistant",
            text = "Changes applied",
            isUser = false,
            timestamp = 1,
            pendingAcceptance = false,
            batchGroupId = null,
            executionSteps = listOf(step),
            timelineSteps = listOf(toolStep),
        ).toDto()
        val expected = listOf(
            AssistantFileChangeDto(
                path = "src/new.json",
                oldPath = "src/old.json",
                kind = "RENAME",
                addedLines = 2,
                removedLines = 1,
                unifiedDiff = "@@ -1 +1,2 @@\n-null\n+{\n+}\n",
                oldText = "null",
                newText = "{\n}\n",
                sourceStepId = "patch_1",
            ),
            AssistantFileChangeDto(path = "README.md", kind = "MODIFY", addedLines = 0, newText = ""),
        )
        assertEquals(expected, dto.executionSteps.single().fileChanges)
        assertEquals(expected, requireNotNull(dto.timelineSteps.single().tool).fileChanges)

        val encoded = encodeState(AssistantStateDto(timeline = listOf(dto)))
        val decoded = requireNotNull(decodeState(encoded))
        assertEquals(listOf(dto), decoded.timeline)
        val row = decodeTimeline(decoded).single()
        assertEquals(files, row.executionSteps.single().fileChanges)
        assertEquals(files, (row.timelineSteps.single() as ExecutionTimelineStep.ToolCallStep).step.fileChanges)
    }

    @Test fun oldAssistantJsonWithoutFileChangesStillDecodes() {
        val decoded = requireNotNull(decodeState("""
            {
              "version": 2,
              "timeline": [{
                "id": "old_reply", "sender": "assistant", "text": "Legacy reply",
                "executionSteps": [{"stepId": "old_step", "toolName": "edit", "status": "COMPLETED"}],
                "timelineSteps": [{
                  "kind": "tool_call", "stepId": "old_step", "bodyOffset": 0,
                  "tool": {"stepId": "old_step", "toolName": "edit", "status": "COMPLETED"}
                }]
              }]
            }
        """.trimIndent()))
        val row = decodeTimeline(decoded).single()
        assertEquals("Legacy reply", row.text)
        assertEquals("old_step", row.executionSteps.single().stepId)
        assertTrue(row.executionSteps.single().fileChanges.isEmpty())
        assertTrue((row.timelineSteps.single() as ExecutionTimelineStep.ToolCallStep).step.fileChanges.isEmpty())
    }

    @Test fun offlineColdStartAndRemoteHistoryHydrateWorkbenchTurnFileChanges() = runBlocking {
        val summary = TurnFileChangeSummary(files, totalAddedLines = 2, totalRemovedLines = 1, authoritativeTurnDiff = true)
        val expectedProjected = requireNotNull(
            TurnFileChangeAggregator.aggregateEntries(files, authoritativeTurnDiff = true),
        )
        val reply = TimelineMessage(
            id = "reply_turn_1",
            sender = "assistant",
            parts = listOf(MessagePart.Text("Applied diff")),
            timestamp = 10,
            conversationId = conversationId,
            generationId = "turn:1",
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        )
        // 1) 在线拉历史时，远端 TimelinePage.turnFileChanges 经由 MirroredConversationRepository 落盘并投影到 WorkbenchController。
        withMirror { mirror ->
            val remoteDelegate = object : ConversationRepository, GenerationTracker, StreamHealthSource {
                override val generationId = MutableStateFlow<String?>(null)
                override val generationState = MutableStateFlow(GenerationState.IDLE)
                override val streamHealth = flowOf(StreamHealth.LIVE)
                override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
                    ConversationPage(listOf(ConversationSummary(conversationId, "Diff Thread", 10)), null)
                override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation =
                    error("unused")
                override suspend fun timeline(conversationId: String, page: PageRequest) =
                    TimelinePage(
                        messages = listOf(reply),
                        nextCursor = null,
                        turnFileChanges = mapOf("turn:1" to summary),
                    )
                override suspend fun submitBatch(batch: com.openandroidintelligence.conversation.ports.MessageBatch): BatchAcceptance =
                    error("unused")
                override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = error("unused")
                override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
                override suspend fun cancelGeneration(generationId: String, requestId: String) =
                    CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
            }
            val mirroredRepo = MirroredConversationRepository(remoteDelegate, mirror)
            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val controller = WorkbenchController(
                scope = controllerScope,
                repository = mirroredRepo,
                catalogRepository = object : AgentCommandCatalogRepository {
                    override suspend fun get(gatewayId: String, languageCode: String) =
                        AgentCommandCatalog(CatalogVersion("v1"), emptyList())
                },
                scopeFactory = { scope },
                persistence = mirror,
                persistenceDispatcher = Dispatchers.Unconfined,
                mediaDispatcher = Dispatchers.Unconfined,
                initialOnline = true,
            )
            try {
                controller.openThread(conversationId.value)
                val hydrated = withTimeout(5_000L) {
                    controller.state.first { it.turnFileChangesByGeneration.containsKey("turn:1") }
                }
                assertEquals(expectedProjected, hydrated.turnFileChangesByGeneration["turn:1"])
            } finally {
                controller.close()
                controllerScope.cancel()
            }
        }

        // 2) 冷启动离线重开时，加密镜像的 readTurnFileChanges 自动回填至新 WorkbenchController.turnFileChangesByGeneration。
        withMirror { reopened ->
            assertEquals(mapOf("turn:1" to summary), reopened.readTurnFileChanges(conversationId.value))
            val offlineControllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val offlineController = WorkbenchController(
                scope = offlineControllerScope,
                repository = OfflineMirrorRepository(reopened),
                catalogRepository = object : AgentCommandCatalogRepository {
                    override suspend fun get(gatewayId: String, languageCode: String) =
                        AgentCommandCatalog(CatalogVersion("v1"), emptyList())
                },
                scopeFactory = { scope },
                persistence = reopened,
                persistenceDispatcher = Dispatchers.Unconfined,
                mediaDispatcher = Dispatchers.Unconfined,
                initialOnline = false,
            )
            try {
                offlineController.openThread(conversationId.value)
                val restored = withTimeout(5_000L) {
                    offlineController.state.first { it.turnFileChangesByGeneration.containsKey("turn:1") }
                }
                assertEquals(expectedProjected, restored.turnFileChangesByGeneration["turn:1"])
            } finally {
                offlineController.close()
                offlineControllerScope.cancel()
            }
        }
    }

    private fun turnDiff(
        id: ConversationId,
        generationId: String,
        summary: TurnFileChangeSummary,
        eventId: String,
    ) = VerifiedConversationEvent.TurnFileChangesUpdated(eventId, 1, id, generationId, summary)

    private suspend fun withMirror(block: suspend (EncryptedConversationMirror) -> Unit) {
        val mirror = EncryptedConversationMirror(context, scope, key)
        try {
            block(mirror)
        } finally {
            mirror.closeStore()
        }
    }
}
