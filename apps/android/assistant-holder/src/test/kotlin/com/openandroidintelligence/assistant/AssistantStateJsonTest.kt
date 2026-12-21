package com.openandroidintelligence.assistant

import com.openandroidintelligence.conversation.assistant.AssistantAttachmentDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.encodeState
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 桥接状态解析的纯逻辑回归（协议 v2）。
 *
 * 这里刻意断言"JSON 字段到界面状态"的映射，而不是渲染结果：跨进程协议已经存在，
 * 界面换皮不得改变字段语义；同时确保空/坏数据不会被解释成"已连接"或"有消息"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantStateJsonTest {
    private fun parsed(payload: String): AssistantState =
        requireNotNull(parseAssistantState(payload)) { "payload 应当可以解析：$payload" }

    @Test fun publishedGenerationKeepsItsIdentityAcrossProcess() {
        val state = parsed(encodeState(AssistantStateDto(generation = "RUNNING", generationId = "new-turn")))
        assertTrue(state.isGenerating)
        assertEquals("new-turn", state.generationId)
        assertNull(parsed("""{"version":2,"generation":"RUNNING"}""").generationId)
    }

    @Test fun publishedAttachmentSlotControlsSelectionEvenWithNoVisibleDrafts() {
        val frame = AssistantStateDto(sessionReady = true, attachmentSlotAvailable = false)
        assertFalse(parsed(encodeState(frame)).canAddAttachment)
        assertTrue(parsed(encodeState(frame.copy(attachmentSlotAvailable = true))).canAddAttachment)
    }

    @Test fun legacyFrameUsesVisibleAttachmentCountForSelection() {
        val attachments = List(MAX_COMPOSER_ATTACHMENTS) { AssistantAttachmentDto(draftId = "draft-$it") }
        val frame = AssistantStateDto(sessionReady = true, attachments = attachments)
        assertFalse(parsed(encodeState(frame)).canAddAttachment)
        assertTrue(parsed(encodeState(frame.copy(attachments = attachments.dropLast(1)))).canAddAttachment)
    }

    @Test fun publishedFileChangesKeepTheirGenerationAndExplicitEmptyDiff() {
        val file = FileChangeEntry(
            path = "src/current.txt", oldPath = "src/previous.txt", kind = FileChangeKind.RENAME,
            addedLines = 1, removedLines = 1, unifiedDiff = "@@ -1 +1 @@\n-old\n+new\n", sourceStepId = "edit",
        )
        val changes = mapOf(
            "turn-1" to TurnFileChangeSummary(listOf(file), 1, 1, authoritativeTurnDiff = true),
            "turn-empty" to TurnFileChangeSummary(emptyList(), null, null, authoritativeTurnDiff = true),
        )
        val state = parsed(encodeState(AssistantStateDto(
            turnFileChangesByGeneration = changes.mapValues { (_, summary) -> summary.toAssistantDto() },
        )))
        assertEquals(changes, state.turnFileChangesByGeneration)
    }

    @Test fun legacyFrameDefaultsToAnEmptyFileChangesMap() {
        assertTrue(AssistantState().turnFileChangesByGeneration.isEmpty())
        assertTrue(parsed("""{"version":2,"connected":true,"timeline":[]}""").turnFileChangesByGeneration.isEmpty())
    }

    /**
     * 外观必须来自主进程下发的字段：跨进程读 SharedPreferences 会拿到旧缓存，
     * 所以这条锁定"桥接里带了就用桥接值"。
     */
    @Test fun appearanceIsTakenFromPublishedPayload() {
        val state = parsed(
            """
            {
              "version": 2,
              "connected": true,
              "appearance": {
                "theme": "DARK",
                "dynamicColor": false,
                "palette": "VIOLET",
                "reduceMotion": true
              }
            }
            """.trimIndent(),
        )
        val appearance = requireNotNull(state.appearance) { "应当解析出 appearance" }
        assertEquals(THEME_DARK, appearance.theme)
        assertFalse(appearance.dynamicColor)
        assertEquals("VIOLET", appearance.palette)
        assertTrue(appearance.reduceMotion)
    }

    /**
     * 首帧之前（还没有任何桥接状态）外观是 null，界面据此回落到本地偏好；
     * 一旦收到 v2 帧，外观就以主进程下发的值为准。
     */
    @Test fun appearanceIsOnlyNullBeforeTheFirstFrame() {
        assertNull(AssistantState().appearance)
        // v2 服务端每帧都带 appearance；帧里缺失时取协议默认值，而不是 null。
        val state = parsed("""{"version": 2, "connected": true}""")
        assertEquals(THEME_SYSTEM, requireNotNull(state.appearance).theme)
    }

    @Test fun publishedPayloadMapsToStateWithoutLosingFields() {
        val state = parsed(
            """
            {
              "version": 2,
              "revision": 7,
              "connected": true,
              "account": {
                "profileId": "profile-1",
                "accountId": "account-1",
                "agentName": "助手"
              },
              "sessionId": "session-1",
              "draft": "草稿",
              "activeThread": "thread-1",
              "generation": "RUNNING",
              "timelineTruncated": true,
              "notice": {"code": "AGENT_OFFLINE", "message": "操作未完成，请检查当前连接或对话"},
              "timeline": [
                {
                  "id": "m1",
                  "sender": "user",
                  "text": "你好",
                  "attachments": [
                    {"draftId": "draft-1", "filename": "screen.png", "mediaType": "image/png", "isImage": true, "localKey": "draft-1", "localState": "PENDING"}
                  ]
                },
                {"id": "m2", "sender": "assistant", "text": "在的", "streaming": true}
              ]
            }
            """.trimIndent(),
        )

        assertTrue(state.bridgeAvailable)
        assertTrue(state.connected)
        assertTrue(state.canInteract)
        assertEquals(7L, state.revision)
        assertEquals("session-1", state.sessionId)
        assertEquals("thread-1", state.activeThread)
        assertEquals("account-1", requireNotNull(state.account).accountId)
        assertEquals("profile-1", state.account?.profileId)
        assertEquals("助手", state.account?.agentName)
        assertEquals("草稿", state.draft)
        assertEquals("操作未完成，请检查当前连接或对话", state.notice)
        assertTrue(state.isGenerating)
        assertFalse(state.isStopping)
        assertPublishedTimeline(state)
    }

    private fun assertPublishedTimeline(state: AssistantState) {
        assertTrue(state.timelineTruncated)
        assertEquals(2, state.timeline.size)
        assertTrue(state.timeline[0].isUser)
        assertEquals("draft-1", state.timeline[0].attachments.single().draftId)
        assertFalse(state.timeline[1].isUser)
        assertTrue(state.timeline[1].isStreaming)
    }

    /**
     * 草稿附件元数据必须从 v2 帧解析出来：输入栏的缩略条直接消费它，
     * 缺字段会让用户看不见已加入草稿的图片/语音。
     */
    @Test fun draftAttachmentsAreParsedFromThePublishedPayload() {
        val state = parsed(
            """
            {
              "version": 2,
              "connected": true,
              "attachments": [
                {"draftId": "draft-1", "filename": "screen.png", "mediaType": "image/png", "isImage": true, "localKey": "draft-1", "localState": "PENDING"},
                {"draftId": "draft-2", "filename": "voice_1.m4a", "mediaType": "audio/mp4", "isImage": false, "localKey": "draft-2", "localState": "SAVED"}
              ]
            }
            """.trimIndent(),
        )

        assertEquals(2, state.attachments.size)
        val image = state.attachments[0]
        assertEquals("draft-1", image.draftId)
        assertEquals("screen.png", image.filename)
        assertEquals("image/png", image.mediaType)
        assertTrue(image.isImage)
        assertEquals("draft-1", image.localKey)
        assertEquals("PENDING", image.localState)
        assertFalse(state.attachments[1].isImage)
        assertEquals("SAVED", state.attachments[1].localState)
    }

    @Test fun missingAttachmentsMeansAnEmptyDraftAttachmentList() {
        val state = parsed("""{"version": 2, "connected": true}""")

        assertTrue(state.attachments.isEmpty())
    }

    @Test fun disconnectedPayloadNeverLooksInteractive() {
        val state = parsed("""{"version": 2, "connected": false}""")

        assertFalse(state.canInteract)
        assertTrue(state.timeline.isEmpty())
        assertNull(state.account)
        assertNull(state.sessionId)
        assertFalse(state.timelineTruncated)
        assertEquals("未连接", state.gatewayStatusLabel(RuntimeEnvironment.getApplication()))
        assertEquals("请先在 App 中连接", state.composerBlockReason(RuntimeEnvironment.getApplication()))
    }

    @Test fun connectedWithoutAccountStillAllowsInteractionAndPublishesNoAccount() {
        val state = parsed("""{"version": 2, "connected": true, "account": null}""")

        assertTrue(state.canInteract)
        assertNull(state.account)
        assertEquals("已连接", state.gatewayStatusLabel(RuntimeEnvironment.getApplication()))
        assertNull(state.composerBlockReason(RuntimeEnvironment.getApplication()))
    }

    @Test fun jsonNullStringsAreFoldedIntoEmptyText() {
        val state = parsed(
            """{"version": 2, "connected": true, "draft": null, "activeThread": null, "sessionId": null}""",
        )

        assertEquals("", state.draft)
        assertNull(state.activeThread)
        assertNull(state.sessionId)
        assertEquals("", state.notice)
    }

    @Test fun unknownGenerationOutcomeBlocksSendingAndSaysSo() {
        val state = parsed(
            """{"version": 2, "connected": true, "generation": "OUTCOME_UNKNOWN"}""",
        )

        assertTrue(state.hasUnknownOutcome)
        assertFalse(state.isGenerating)
        assertEquals("上一条消息结果未知，请先在 App 中确认", state.composerBlockReason(RuntimeEnvironment.getApplication()))
    }

    /**
     * 渲染层需要强类型终态：执行过程是否该折叠、流式光标是否该收掉都由它决定。
     * 未知字面量只能是「不知道」，不能猜成已完成。
     */
    @Test fun generationStateIsProjectedForTheRendererWithoutGuessingTheOutcome() {
        assertEquals(
            "COMPLETED",
            parsed("""{"version": 2, "connected": true, "generation": "COMPLETED"}""")
                .generationState?.name,
        )
        assertEquals(
            "RUNNING",
            parsed("""{"version": 2, "connected": true, "generation": "RUNNING"}""")
                .generationState?.name,
        )
        assertNull(
            "未知状态名不能猜成任何一种终态",
            parsed("""{"version": 2, "connected": true, "generation": "SOMETHING_NEW"}""").generationState,
        )
    }

    @Test fun malformedOrWrongVersionPayloadIsRejectedInsteadOfGuessing() {        assertNull(parseAssistantState("不是 JSON"))
        assertNull(parseAssistantState(""))
        // v1 帧与新格式不兼容：整帧丢弃，保留上一帧而不是误读旧字段。
        assertNull(parseAssistantState("""{"version": 1, "connected": true}"""))
        assertNull(parseAssistantState("""{"connected": true}"""))
    }

    @Test fun bridgeFailureIsALocalFactThatOverridesPublishedState() {
        val base = parsed("""{"version": 2, "connected": true}""")
        val failed = base.copy(bridgeAvailable = false)

        assertFalse(failed.canInteract)
        assertEquals("助理服务未连接", failed.gatewayStatusLabel(RuntimeEnvironment.getApplication()))
        assertEquals("助理服务无法连接，请打开 App 后重试", failed.composerBlockReason(RuntimeEnvironment.getApplication()))
    }
}
