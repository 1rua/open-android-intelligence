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
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 验证运行中引导能力约束与远端会话级业务拒绝详情呈现。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN")
class ComposerSteeringConstraintTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun attachmentDraftWhileRunningHidesSteerAndForcesQueueDelivery() {
        val sentModes = mutableListOf<MessageDeliveryMode>()
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = "附带图片补充",
                    onDraftChange = {},
                    onSubmitDraft = { _, _, mode -> sentModes += mode; 1L },
                    generation = GenerationState.RUNNING,
                    canSend = true,
                    onSend = { sentModes += MessageDeliveryMode.NORMAL },
                    onQueue = { sentModes += MessageDeliveryMode.QUEUE },
                    onSteer = { sentModes += MessageDeliveryMode.STEER },
                    onStop = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    attachments = listOf(verifiedImage()),
                )
            }
        }
        compose.onNodeWithContentDescription("引导当前任务").assertDoesNotExist()
        compose.onNodeWithContentDescription("排队等待当前任务完成").assertIsDisplayed()
        compose.onNodeWithText("带附件的消息仅支持排队，将在本轮结束后发送。").assertIsDisplayed()
        compose.onNodeWithContentDescription("发送").performClick()
        assertEquals(listOf(MessageDeliveryMode.QUEUE), sentModes)
    }

    @Test
    fun unsupportedSteeringHidesSteerAndForcesQueueDeliveryEvenWithoutAttachments() {
        val sentModes = mutableListOf<MessageDeliveryMode>()
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = "纯文本补充",
                    onDraftChange = {},
                    onSubmitDraft = { _, _, mode -> sentModes += mode; 1L },
                    generation = GenerationState.RUNNING,
                    canSend = true,
                    onSend = { sentModes += MessageDeliveryMode.NORMAL },
                    onQueue = { sentModes += MessageDeliveryMode.QUEUE },
                    onSteer = { sentModes += MessageDeliveryMode.STEER },
                    onStop = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    steeringSupported = false,
                )
            }
        }
        compose.onNodeWithContentDescription("引导当前任务").assertDoesNotExist()
        compose.onNodeWithContentDescription("排队等待当前任务完成")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assert(hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)))
            .assertIsSelected()
            .assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("当前会话仅支持排队，将在本轮结束后发送。").assertIsDisplayed()
        compose.onNodeWithContentDescription("发送").performClick()
        assertEquals(listOf(MessageDeliveryMode.QUEUE), sentModes)
    }

    @Test
    fun togglingSteeringSupportOrAttachmentsDowngradesSelectedSteerToQueue() {
        var steeringSupported by mutableStateOf(true)
        var attachments by mutableStateOf<List<AttachmentDraft>>(emptyList())
        val sentModes = mutableListOf<MessageDeliveryMode>()
        compose.setContent {
            MaterialTheme {
                ComposerBar(
                    draft = "补充说明",
                    onDraftChange = {},
                    onSubmitDraft = { _, _, mode -> sentModes += mode; null },
                    generation = GenerationState.RUNNING,
                    canSend = true,
                    onSend = { sentModes += MessageDeliveryMode.NORMAL },
                    onQueue = { sentModes += MessageDeliveryMode.QUEUE },
                    onSteer = { sentModes += MessageDeliveryMode.STEER },
                    onStop = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    attachments = attachments,
                    steeringSupported = steeringSupported,
                )
            }
        }
        // 支持引导且无附件时保留原有排队/引导切换体验
        compose.onNodeWithContentDescription("引导当前任务").assertIsDisplayed()
        compose.onNodeWithContentDescription("排队等待当前任务完成").assertIsDisplayed()
        compose.onNodeWithContentDescription("发送").performClick()
        assertEquals(listOf(MessageDeliveryMode.STEER), sentModes)

        // 运行中新增附件立即降级为排队
        compose.runOnIdle { attachments = listOf(verifiedImage()) }
        compose.onNodeWithContentDescription("引导当前任务").assertDoesNotExist()
        compose.onNodeWithContentDescription("发送").performClick()
        assertEquals(listOf(MessageDeliveryMode.STEER, MessageDeliveryMode.QUEUE), sentModes)

        // 移除附件后恢复引导，再切换为后端不支持引导，立即降级为排队
        compose.runOnIdle { attachments = emptyList() }
        compose.onNodeWithContentDescription("引导当前任务").assertIsDisplayed()
        compose.runOnIdle { steeringSupported = false }
        compose.onNodeWithContentDescription("引导当前任务").assertDoesNotExist()
        compose.onNodeWithContentDescription("发送").performClick()
        assertEquals(
            listOf(MessageDeliveryMode.STEER, MessageDeliveryMode.QUEUE, MessageDeliveryMode.QUEUE),
            sentModes,
        )
    }

    @Test
    fun remoteSessionNoticeShowsMessageCodeAndRetryAction() {
        var retries = 0
        compose.setContent {
            MaterialTheme {
                ConversationFailureRow(
                    key = "subscription:thread-a",
                    failure = ConversationFailure(
                        origin = ConversationFailureOrigin.REMOTE,
                        code = "INVALID_MESSAGE",
                        message = "消息内容不符合要求",
                    ),
                    subscription = true,
                    sessionNotice = true,
                    onRetry = { retries++ },
                )
            }
        }
        compose.onNodeWithText("消息内容不符合要求").assertIsDisplayed()
        compose.onNodeWithText("INVALID_MESSAGE").assertIsDisplayed()
        compose.onNodeWithText("重试").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun remoteSessionNoticeWithoutMessageMapsStableCodeInsteadOfSubscriptionFallback() {
        compose.setContent {
            MaterialTheme {
                ConversationFailureRow(
                    key = "subscription:thread-b",
                    failure = ConversationFailure(
                        origin = ConversationFailureOrigin.REMOTE,
                        code = "IMAGE_TOO_LARGE",
                    ),
                    subscription = true,
                    sessionNotice = true,
                    onRetry = {},
                )
            }
        }
        compose.onNodeWithText("图片文件过大，请压缩或缩小后再试。").assertIsDisplayed()
        compose.onNodeWithText("IMAGE_TOO_LARGE").assertIsDisplayed()
    }

    private fun verifiedImage() = AttachmentDraft(
        id = AttachmentDraftId("img-1"),
        filename = "photo.png",
        mediaType = "image/png",
        sizeBytes = 2048L,
        sha256 = "a".repeat(64),
        state = AttachmentState.VERIFIED,
    )
}
