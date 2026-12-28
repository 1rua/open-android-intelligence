package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class ComposerBarSendStopTest {
    @get:Rule val compose = createComposeRule()

    @Test fun idleComposerWithoutInputShowsVoiceActionAndRespectsVoiceEnabled() {
        render(generation = GenerationState.IDLE)

        compose.onNodeWithContentDescription("语音输入").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithContentDescription("发送").assertDoesNotExist()
    }

    @Test fun idleComposerSwitchesSinglePrimaryActionBetweenVoiceAndSend() {
        var draft by mutableStateOf("")
        var voices = 0
        var sends = 0
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = draft,
                    onDraftChange = { draft = it },
                    generation = GenerationState.IDLE,
                    canSend = draft.isNotBlank(),
                    onSend = { sends++ },
                    onStop = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = { voices++ },
                    voiceInputEnabled = true,
                )
            }
        }

        compose.onNodeWithContentDescription("语音输入").assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("发送").assertDoesNotExist()
        assertEquals(1, voices)

        compose.runOnIdle { draft = "新消息" }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("语音输入").assertDoesNotExist()
        compose.onNodeWithContentDescription("发送").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, sends)
    }

    @Test fun runningWithoutInputShowsStopAndCallsOnlyStop() {
        var sends = 0
        var stops = 0
        render(
            generation = GenerationState.RUNNING,
            onSend = { sends++ },
            onStop = { stops++ },
        )

        compose.onNodeWithContentDescription("停止生成").assertIsEnabled().performClick()

        assertEquals(0, sends)
        assertEquals(1, stops)
    }

    @Test fun choosingQueuePreservesTheDraftAndWaitsForTheSendAction() {
        val original = " /host-command 'a b'\n 保留末尾空白  "
        var draft by mutableStateOf(original)
        var queued = 0
        var steered = 0
        var ordinary = 0
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = draft,
                    onDraftChange = { draft = it },
                    generation = GenerationState.RUNNING,
                    canSend = true,
                    onSend = { ordinary++ },
                    onQueue = { queued++; draft = "" },
                    onSteer = { steered++; draft = "" },
                    onStop = {}, onPickCamera = {}, onPickGallery = {}, onPickDocument = {}, onVoiceInput = {},
                )
            }
        }

        val choice = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        compose.onNodeWithContentDescription("引导当前任务").assert(choice).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithContentDescription("排队等待当前任务完成").assert(choice).assertHeightIsAtLeast(48.dp).performClick()
        assertEquals("选择模式不得提交消息", 0, queued + steered + ordinary)
        assertEquals(original, draft)
        compose.onNode(hasSetTextAction()).assertTextEquals(original)
        compose.onNodeWithContentDescription("排队等待当前任务完成").assertIsSelected()
        compose.onNodeWithContentDescription("发送").assertIsEnabled().performClick()
        assertEquals(1, queued)
        assertEquals(0, steered + ordinary)
    }

    @Test fun queuedGenerationCanSelectSteeringWithoutAnAdvertisedCapability() {
        var queued = 0
        var steered = 0
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = "继续处理当前任务",
                    onDraftChange = {},
                    generation = GenerationState.QUEUED,
                    canSend = true,
                    onSend = {},
                    onQueue = { queued++ },
                    onSteer = { steered++ },
                    onStop = {}, onPickCamera = {}, onPickGallery = {}, onPickDocument = {}, onVoiceInput = {},
                )
            }
        }

        compose.onNodeWithContentDescription("引导当前任务").assertIsEnabled().assertIsSelected()
        compose.onNodeWithContentDescription("排队等待当前任务完成").performClick()
        compose.onNodeWithContentDescription("引导当前任务").performClick().assertIsSelected()
        assertEquals(0, queued + steered)
        compose.onNodeWithContentDescription("发送").assertIsEnabled().performClick()
        assertEquals(1, steered)
        assertEquals(0, queued)
    }

    @Test fun queuedWithoutInputAlsoShowsStop() {
        var stops = 0
        render(
            generation = GenerationState.QUEUED,
            onStop = { stops++ },
        )

        compose.onNodeWithContentDescription("停止生成").assertIsEnabled().performClick()

        assertEquals(1, stops)
    }

    @Test fun runningWithTextCanSelectQueueAndSendWithoutCancellingCurrentGeneration() {
        var sends = 0
        var stops = 0
        render(
            draft = "继续补充",
            generation = GenerationState.RUNNING,
            canSend = true,
            onSend = { sends++ },
            onStop = { stops++ },
        )

        compose.onNodeWithContentDescription("发送").assertIsEnabled()
        compose.onNodeWithContentDescription("排队等待当前任务完成").assertIsEnabled().performClick()
        assertEquals(0, sends)
        compose.onNodeWithContentDescription("发送").performClick()

        assertEquals(1, sends)
        assertEquals(0, stops)
    }

    @Test fun queuedGenerationWithTextWaitsForSendAfterChoosingQueue() {
        var sends = 0
        var stops = 0
        render(
            draft = "补充说明",
            generation = GenerationState.QUEUED,
            canSend = true,
            onSend = { sends++ },
            onStop = { stops++ },
        )

        compose.onNodeWithContentDescription("发送").assertIsEnabled()
        compose.onNodeWithContentDescription("排队等待当前任务完成").assertIsEnabled().performClick()
        assertEquals(0, sends)
        compose.onNodeWithContentDescription("发送").performClick()

        assertEquals(1, sends)
        assertEquals(0, stops)
    }

    @Test fun queuedGenerationWithAttachmentKeepsOnlyQueueSelectableAndWaitsForSend() {
        var sends = 0
        var stops = 0
        render(
            generation = GenerationState.QUEUED,
            canSend = true,
            attachments = listOf(verifiedAttachment()),
            onSend = { sends++ },
            onStop = { stops++ },
        )

        compose.onNodeWithContentDescription("发送").assertIsEnabled()
        // 带附件时不可引导，仅展示并选中排队选项。
        compose.onNodeWithContentDescription("引导当前任务").assertDoesNotExist()
        compose.onNodeWithContentDescription("排队等待当前任务完成").assertIsEnabled().assertIsSelected().performClick()
        assertEquals(0, sends)
        compose.onNodeWithContentDescription("发送").performClick()

        assertEquals(1, sends)
        assertEquals(0, stops)
    }

    @Test fun submittedAttachmentDoesNotCountAsPendingInputDuringActiveGeneration() {
        var sends = 0
        var stops = 0
        var removals = 0
        val attachment = verifiedAttachment()
        render(
            generation = GenerationState.RUNNING,
            canSend = false,
            attachments = WorkbenchUiState(attachments = listOf(attachment),
                inFlightAttachmentIds = setOf(attachment.id.value)).composerAttachments,
            onSend = { sends++ },
            onStop = { stops++ },
            onRemoveAttachment = { removals++ },
        )

        compose.onNodeWithContentDescription("停止生成").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("移除附件").assertDoesNotExist()

        assertEquals(0, sends)
        assertEquals(1, stops)
        assertEquals(0, removals)
    }

    @Test fun unknownOutcomeAllowsNewSendButCancelAndSubmittingStillBlockIt() {
        var sends = 0
        var draft by mutableStateOf("待发送的新消息")
        var generation by mutableStateOf(GenerationState.CANCEL_REQUESTED)
        var canSend by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = draft,
                    onDraftChange = {},
                    generation = generation,
                    canSend = canSend,
                    onSend = { sends++ },
                    onStop = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    voiceInputEnabled = false,
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("等待取消确认").assertIsNotEnabled()

        compose.runOnIdle {
            generation = GenerationState.OUTCOME_UNKNOWN
        }
        compose.waitForIdle()
        compose.onNodeWithText("结果未确认，请刷新会话，暂勿重复发送").assertDoesNotExist()
        compose.onNodeWithContentDescription("发送").assertIsEnabled().performClick()
        assertEquals(1, sends)

        compose.runOnIdle {
            draft = "正在提交"
            generation = GenerationState.RUNNING
            canSend = false
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("发送").assertIsNotEnabled()
        assertEquals(1, sends)
    }

    @Test fun aBusyComposerSubmitsTheSelectedModeOnlyFromTheSendAction() {
        var queued = 0
        var steered = 0
        var sends = 0
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = "补充约束",
                    onDraftChange = {},
                    generation = GenerationState.RUNNING,
                    canSend = true,
                    onSend = { sends++ },
                    onQueue = { queued++ },
                    onSteer = { steered++ },
                    onStop = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    voiceInputEnabled = false,
                )
            }
        }

        compose.onNodeWithContentDescription("发送").assertIsEnabled()
        compose.onNodeWithContentDescription("排队等待当前任务完成").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("引导当前任务").assertIsEnabled().performClick()
        assertEquals(0, queued + steered + sends)
        compose.onNodeWithContentDescription("发送").performClick()
        assertEquals(0, queued)
        assertEquals(1, steered)
        assertEquals(0, sends)

        compose.onNodeWithContentDescription("排队等待当前任务完成").performClick().assertIsSelected()
        assertEquals(0, queued)
        compose.onNodeWithContentDescription("发送").performClick()
        assertEquals(1, queued)
        assertEquals(1, steered)
        assertEquals(0, sends)
    }

    @Test fun slashCommandsUseTheSameUserSelectedDeliveryControls() {
        var sends = 0
        render(
            draft = "/approve once",
            generation = GenerationState.RUNNING,
            canSend = true,
            onSend = { sends++ },
        )

        compose.onNodeWithContentDescription("引导当前任务").assertIsEnabled().assertIsSelected()
        compose.onNodeWithContentDescription("排队等待当前任务完成").performClick().assertIsSelected()
        assertEquals(0, sends)
        compose.onNodeWithContentDescription("发送").assertIsEnabled().performClick()
        assertEquals(1, sends)
    }

    private fun render(
        draft: String = "",
        generation: GenerationState,
        canSend: Boolean = false,
        attachments: List<AttachmentDraft> = emptyList(),
        onRemoveAttachment: (String) -> Unit = {},
        onSend: () -> Unit = {},
        onStop: () -> Unit = {},
    ) {
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = draft,
                    onDraftChange = {},
                    generation = generation,
                    canSend = canSend,
                    onSend = onSend,
                    onStop = onStop,
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    attachments = attachments,
                    onRemoveAttachment = onRemoveAttachment,
                    voiceInputEnabled = false,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun verifiedAttachment() = AttachmentDraft(
        id = AttachmentDraftId("active-run-attachment"),
        filename = "报告.pdf",
        mediaType = "application/pdf",
        sizeBytes = 3,
        sha256 = "0".repeat(64),
        state = AttachmentState.VERIFIED,
    )
}
