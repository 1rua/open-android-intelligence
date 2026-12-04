package com.openandroidintelligence.assistant

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.workbench.FileDiffSheetTags
import com.openandroidintelligence.conversation.workbench.TurnFileChangesCardTags
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import com.openandroidintelligence.conversation.workbench.AgentQuestionActionHandler
import org.robolectric.RuntimeEnvironment

internal fun assistantUserEntry(id: String, text: String) = TimelineEntry(
    key = id,
    sender = "user",
    text = text,
    isUser = true,
    timestamp = 1L,
    pendingAcceptance = false,
    batchGroupId = null,
)

internal fun assistantApprovalEntry(): TimelineEntry = TimelineEntry(
    key = "approval_row",
    sender = "assistant",
    text = "",
    isUser = false,
    timestamp = 3L,
    pendingAcceptance = false,
    batchGroupId = null,
    approval = ApprovalCardState.Waiting(
        ApprovalRequest(
            approvalId = ApprovalId("apr_9"),
            conversationId = null,
            command = "reboot",
            reason = "需要重启设备",
            severity = null,
            options = listOf(
                ApprovalOption(ApprovalChoice.ONCE, "允许一次", ApprovalOptionStyle.PRIMARY),
                ApprovalOption(ApprovalChoice.DENY, "拒绝", ApprovalOptionStyle.DANGER),
            ),
            timeoutSeconds = 60L,
            requestedAt = System.currentTimeMillis(),
        ),
    ),
)

internal fun renderAssistantRootFixture(
    compose: ComposeContentTestRule,
    draft: String = "",
    onSend: () -> Boolean = { true },
    controller: AssistantSessionUiController = AssistantSessionUiController(),
    timeline: List<TimelineEntry> = emptyList(),
    heights: MutableList<Int> = mutableListOf(),
    attachments: List<AssistantCompactAttachment> = emptyList(),
    onRemoveAttachment: (String) -> Unit = {},
    onDecide: (String, ApprovalChoice) -> Unit = { _, _ -> },
    agentQuestions: List<AgentQuestionCard> = emptyList(),
    onQuestionAction: AgentQuestionActionHandler? = null,
): AssistantSessionUiController {
    compose.setContent {
        CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
            MaterialTheme {
                Box(Modifier.size(360.dp, 640.dp)) {
                    AssistantSessionRoot(
                        draft = draft,
                        onDraftChange = {},
                        enabled = true,
                        isGenerating = false,
                        isStopping = false,
                        hasUnknownOutcome = false,
                        onSend = onSend,
                        onStop = {},
                        onExit = {},
                        controller = controller,
                        timeline = timeline,
                        threadId = "thread_1",
                        onContentHeightChanged = { heights += it },
                        attachments = attachments,
                        onRemoveAttachment = onRemoveAttachment,
                        onDecide = onDecide,
                        agentQuestions = agentQuestions,
                        onQuestionAction = onQuestionAction,
                    )
                }
            }
        }
    }
    return controller
}

/** 通过正式内部状态组合入口渲染助理会话内容，不依赖私有字段反射。 */
internal fun withRenderedAssistantSessionContent(
    compose: ComposeContentTestRule,
    state: AssistantState,
    viewportHeight: Dp = 640.dp,
    block: () -> Unit,
) {
    val client = AssistantBridgeClient(RuntimeEnvironment.getApplication())
    val controller = AssistantSessionUiController(
        initial = AssistantUiState.Visible(surface = AssistantSurfaceState.EXPANDED_CONVERSATION),
    )
    val previews = AssistantLocalPreviews()
    compose.setContent {
        Box(Modifier.size(360.dp, viewportHeight)) {
            AssistantSessionContentWithState(
                state = state,
                client = client,
                controller = controller,
                previews = previews,
                resetOnEntry = false,
            )
        }
    }
    compose.waitForIdle()
    try {
        block()
    } finally {
        client.dispose()
        previews.close()
    }
}

internal fun assistantSampleFileChange(path: String) = FileChangeEntry(
    path = path,
    kind = FileChangeKind.MODIFY,
    addedLines = 2,
    removedLines = 1,
    unifiedDiff = "--- a/$path\n+++ b/$path\n@@ -1 +1,2 @@\n-old\n+new1\n+new2",
)

internal fun assistantAuthoritativeTurnSummary(path: String) = TurnFileChangeSummary(
    files = listOf(assistantSampleFileChange(path)),
    totalAddedLines = 2,
    totalRemovedLines = 1,
    authoritativeTurnDiff = true,
)

internal fun assistantTurnEntryWithoutStepFiles(generationId: String, text: String) = TimelineEntry(
    key = "assistant-auth-$generationId",
    sender = "assistant",
    text = text,
    isUser = false,
    timestamp = 11L,
    pendingAcceptance = false,
    batchGroupId = null,
    generationId = generationId,
    executionGenerationState = GenerationState.COMPLETED,
)

internal fun assistantTurnEntryWithStepFileChange(generationId: String, path: String) = TimelineEntry(
    key = "assistant-diff-$generationId",
    sender = "assistant",
    text = "已修改 $path。",
    isUser = false,
    timestamp = 10L,
    pendingAcceptance = false,
    batchGroupId = null,
    generationId = generationId,
    executionGenerationState = GenerationState.COMPLETED,
    executionSteps = listOf(
        NativeExecutionStep(
            stepId = "step-edit-$generationId",
            eventId = "evt-edit-$generationId",
            toolName = "edit_file",
            arguments = """{"path":"$path"}""",
            output = "ok",
            status = NativeExecutionStatus.COMPLETED,
            fileChanges = listOf(assistantSampleFileChange(path)),
        ),
    ),
)

internal fun assertAssistantPureDiffTurnOpensOverlayWithoutEmptyBubble(
    compose: ComposeContentTestRule,
    generationId: String,
    path: String,
) {
    val state = AssistantState(
        connected = true,
        sessionId = "session-pure-diff",
        activeThread = "thread-pure-diff",
        generation = AssistantGeneration.IDLE,
        timeline = listOf(assistantUserEntry("u-pure-diff", "只输出文件改动").copy(generationId = generationId)),
        turnFileChangesByGeneration = mapOf(generationId to assistantAuthoritativeTurnSummary(path)),
    )
    withRenderedAssistantSessionContent(compose, state) {
        compose.onNodeWithTag("message-bubble:turn-file-changes:$generationId").assertDoesNotExist()
        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.OVERLAY_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains(path)
    }
}
