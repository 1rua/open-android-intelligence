package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.assistant.AssistantFileChangeDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.assistant.decodeTimeline
import com.openandroidintelligence.conversation.assistant.encodeState
import com.openandroidintelligence.conversation.assistant.toDto
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.conversationId
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.files
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.generationId
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.historyPage
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.scope
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.step
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.timelineRepository
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.toolStep
import com.openandroidintelligence.mobile.TurnFileChangesMirrorFixture.withMirror
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TurnFileChangesProjectionTest {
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
                sourceStepId = "patch_1",
            ),
            AssistantFileChangeDto(path = "README.md", kind = "MODIFY", addedLines = 0, newText = ""),
        )
        val encoded = encodeState(AssistantStateDto(timeline = listOf(dto)))
        val wireEntry = JSONObject(encoded).getJSONArray("timeline").getJSONObject(0)
        val wireExecution = wireEntry.getJSONArray("executionSteps").getJSONObject(0)
        val wireTool = wireEntry.getJSONArray("timelineSteps").getJSONObject(0).getJSONObject("tool")
        listOf(wireExecution, wireTool).forEach { wireStep ->
            val patch = wireStep.getJSONArray("fileChanges").getJSONObject(0)
            assertEquals(expected.first().unifiedDiff, patch.getString("unifiedDiff"))
            assertTrue(patch.isNull("oldText"))
            assertTrue(patch.isNull("newText"))
        }
        val decoded = requireNotNull(decodeState(encoded))
        val timelineStep = dto.timelineSteps.single()
        val expectedDto = dto.copy(
            executionSteps = listOf(dto.executionSteps.single().copy(fileChanges = expected)),
            timelineSteps = listOf(timelineStep.copy(tool = requireNotNull(timelineStep.tool).copy(fileChanges = expected))),
        )
        assertEquals(listOf(expectedDto), decoded.timeline)
        val expectedFiles = listOf(files.first().copy(oldText = null, newText = null), files.last())
        val row = decodeTimeline(decoded).single()
        assertEquals(expectedFiles, row.executionSteps.single().fileChanges)
        assertEquals(expectedFiles, (row.timelineSteps.single() as ExecutionTimelineStep.ToolCallStep).step.fileChanges)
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
            generationId = generationId,
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        )
        // 在线读取远端历史，验证文件变动落盘并投影到工作台。
        withMirror { mirror ->
            val remote = timelineRepository { _, _ -> historyPage(summary).copy(messages = listOf(reply)) }
            val repository = MirroredConversationRepository(remote, mirror)
            assertWorkbenchTurnFileChanges(repository, mirror, initialOnline = true, expected = expectedProjected)
        }

        // 离线重开镜像，由新的工作台控制器恢复同一轮文件变动。
        withMirror { reopened ->
            assertEquals(mapOf(generationId to summary), reopened.readTurnFileChanges(conversationId.value))
            val repository = OfflineMirrorRepository(reopened)
            assertWorkbenchTurnFileChanges(repository, reopened, initialOnline = false, expected = expectedProjected)
        }
    }

    private suspend fun assertWorkbenchTurnFileChanges(
        repository: ConversationRepository,
        mirror: EncryptedConversationMirror,
        initialOnline: Boolean,
        expected: TurnFileChangeSummary,
    ) {
        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = WorkbenchController(
            scope = controllerScope,
            repository = repository,
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            scopeFactory = { scope },
            persistence = mirror,
            persistenceDispatcher = Dispatchers.Unconfined,
            mediaDispatcher = Dispatchers.Unconfined,
            initialOnline = initialOnline,
        )
        try {
            controller.openThread(conversationId.value)
            val state = withTimeout(5_000L) {
                controller.state.first { generationId in it.turnFileChangesByGeneration }
            }
            assertEquals(expected, state.turnFileChangesByGeneration[generationId])
        } finally {
            controller.close()
            controllerScope.cancel()
        }
    }
}
