package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.ApprovalSeverity
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.workbench.ExecutionStep
import com.openandroidintelligence.conversation.workbench.TimelineDisplayItem
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 助理桥接协议 v2 的回归：编解码往返、字段不丢失、以及线上预算的截断规则。
 *
 * 使用 Robolectric 只因为被测实现基于 Android 自带的 `org.json`；这些断言全部是
 * 纯数据映射，不渲染界面。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantBridgeProtocolTest : AssistantBridgeProtocolFixture() {
    @Test fun 助手显示进度独立于预取正文经状态帧往返() {
        val payload = """{"version":2,"connected":true,"sessionId":"session","activeThread":"thread",
            "reading":{"navigationEpoch":3,"marks":[{"key":"reply","generationId":"turn","offset":100,
            "prefixDigest":"ZAuR5sV0z7JRR7B37/Sf/vRovY9nlz2acuzaudTzd0g=","revision":2}],
            "thoughtMarks":[{"key":"reply:thought:0","generationId":"turn","offset":100,
            "prefixDigest":"ZAuR5sV0z7JRR7B37/Sf/vRovY9nlz2acuzaudTzd0g=","revision":2}]},
            "timeline":[{"id":"reply","sender":"assistant","text":"${"字".repeat(500)}","historySequence":8}]}"""
        val encoded = org.json.JSONObject(encodeState(requireNotNull(decodeState(payload))))
        val reading = encoded.getJSONObject("reading")
        assertEquals(3L, reading.getLong("navigationEpoch"))
        assertEquals(100, reading.getJSONArray("marks").getJSONObject(0).getInt("offset"))
        assertEquals("reply:thought:0", reading.getJSONArray("thoughtMarks").getJSONObject(0).getString("key"))
        assertEquals(500, encoded.getJSONArray("timeline").getJSONObject(0).getString("text").length)
        assertEquals(8L, encoded.getJSONArray("timeline").getJSONObject(0).getLong("historySequence"))
    }

    @Test fun 呈现来源和显式关闭触觉的偏好经桥接往返() {
        val entry = assistantEntry("active", "实时文字", streaming = true).copy(
            presentation = com.openandroidintelligence.conversation.state.StreamPresentationMetadata(
                com.openandroidintelligence.conversation.model.StreamPresentationOrigin.LIVE, 12L,
            ),
        )
        val restored = requireNotNull(decodeState(encodeState(AssistantStateDto(
            appearance = AssistantAppearanceDto(streamingHapticFeedback = false), timeline = listOf(entry.toDto()),
        ))))
        assertFalse(restored.appearance.streamingHapticFeedback)
        assertEquals(entry.presentation, decodeTimeline(restored).single().presentation)
        val legacy = requireNotNull(decodeState("""{"version":2,"timeline":[{"id":"old","text":"缓存","sender":"assistant"}]}"""))
        assertNull(decodeTimeline(legacy).single().presentation)
    }

    @Test fun 工具首次来源经系统助理桥接往返并用于有序步骤展示() {
        val restored = NativeExecutionStep("restored", "restore-event", "read_file", "{}", status = NativeExecutionStatus.RUNNING)
        val fresh = restored.copy(stepId = "fresh", eventId = "live-event")
        val entry = assistantEntry("mixed", "", streaming = true).copy(
            generationId = "turn",
            timelineSteps = listOf(
                ExecutionTimelineStep.ThinkingStep("thought", "正在查看"),
                ExecutionTimelineStep.ToolCallStep(restored, orderIndex = 1),
                ExecutionTimelineStep.ToolCallStep(fresh, orderIndex = 2),
            ),
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, 3L, mapOf(
                "restored" to StreamPresentationOrigin.SNAPSHOT,
                "fresh" to StreamPresentationOrigin.LIVE,
            )),
        )
        val state = requireNotNull(decodeState(encodeState(AssistantStateDto(timeline = listOf(entry.toDto())))))
        val entries = decodeTimeline(state)
        assertEquals(entry.presentation, entries.single().presentation)
        val item = TimelineDisplayModel().build(entries, GenerationState.RUNNING).single() as TimelineDisplayItem.Execution
        val tools = item.run.steps.filterIsInstance<ExecutionStep.ToolCall>()
        assertEquals(listOf("restored" to true, "fresh" to false), tools.map { it.nativeStepId to it.isSnapshot })
    }

    @Test fun 恢复的旧格式工具来源可经系统助理桥接传递() {
        val snapshot = "```bash\n\$ adb devices\n设备已连接\n```"
        val entry = assistantEntry("stream", "$snapshot\n\n```bash\n\$ adb shell pwd\n/data\n```", streaming = true).copy(
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 2L, snapshotTextLength = snapshot.length),
        )
        val state = requireNotNull(decodeState(encodeState(AssistantStateDto(timeline = listOf(entry.toDto())))))
        val restored = decodeTimeline(state).single()
        assertEquals(entry.presentation, restored.presentation)
        val run = (TimelineDisplayModel().build(listOf(restored)).single() as TimelineDisplayItem.Execution).run
        assertEquals(listOf(true, false), run.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.isSnapshot })
    }

    private fun approvalRequest(
        id: String,
        expiresAt: Long = 1_700_000_030_000L,
        options: List<ApprovalOption> = listOf(
            ApprovalOption(ApprovalChoice.ONCE, "允许一次", ApprovalOptionStyle.PRIMARY),
            ApprovalOption(ApprovalChoice.DENY, null, ApprovalOptionStyle.DANGER),
        ),
    ): ApprovalRequest = ApprovalRequest(
        approvalId = ApprovalId(id),
        conversationId = null,
        command = "adb shell rm -rf /sdcard/tmp",
        reason = "该命令会删除文件",
        severity = ApprovalSeverity.ELEVATED,
        options = options,
        timeoutSeconds = 30L,
        requestedAt = expiresAt - 30_000L,
        expiresAt = expiresAt,
    )

    @Test
    fun v2FullFieldStateSurvivesRoundTrip() {
        val state = AssistantStateDto(
            revision = 42L,
            connected = true,
            account = AssistantAccountDto("profile-1", "account-1", "OAI Agent"),
            sessionId = "session-1",
            generation = GenerationState.RUNNING.name,
            composer = ComposerState.SUBMITTING.name,
            creatingThread = true,
            draft = "帮我看看这个通知",
            activeThread = "thread-1",
            timelineTruncated = false,
            attachments = listOf(
                AssistantAttachmentDto("draft-1", "shot.png", "image/png", true, "draft-1", "SAVED"),
                AssistantAttachmentDto("draft-2", "log.txt", "text/plain", false, "draft-2", "PENDING"),
            ),
            notice = AssistantNoticeDto("APPROVAL_UNSUPPORTED:GATEWAY_UNSUPPORTED", "当前网关不支持审批卡片"),
            appearance = AssistantAppearanceDto("DARK", dynamicColor = true, palette = "AZURE", reduceMotion = true),
            timeline = listOf(
                AssistantTimelineEntryDto(
                    id = "m1",
                    sender = "user",
                    text = "你好",
                    messageStatus = "delivered",
                    clientMessageId = "client-1",
                ),
                AssistantTimelineEntryDto(
                    id = "m2",
                    sender = "assistant",
                    text = "你好，需要我做什么？",
                    streaming = true,
                ),
            ),
        )

        val decoded = requireNotNull(decodeState(encodeState(state))) { "v2 状态应当可以解析" }

        assertEquals(state, decoded)
        assertEquals(ASSISTANT_BRIDGE_VERSION, decoded.version)
    }

    /**
     * 交接结果随状态帧下发：ACCEPTED 携带被接管会话的身份，REJECTED 携带可读原因。
     * 这些字段只在主进程真正处理过交接后才出现，客户端不得自己造。
     */
    @Test
    fun handoffResultSurvivesRoundTrip() {
        val accepted = AssistantStateDto(
            revision = 3L,
            connected = true,
            handoff = AssistantHandoffDto(
                state = AssistantHandoffState.ACCEPTED.wireValue,
                conversationId = "thread-9",
            ),
        )
        val rejected = AssistantStateDto(
            revision = 4L,
            connected = true,
            handoff = AssistantHandoffDto(
                state = AssistantHandoffState.REJECTED.wireValue,
                reason = "当前账号不一致，未交接",
            ),
        )

        assertEquals(accepted, requireNotNull(decodeState(encodeState(accepted))))
        assertEquals(rejected, requireNotNull(decodeState(encodeState(rejected))))
    }

    /** 旧帧（或从未请求过交接）没有 handoff 字段：解码为 null，不能伪造一次成功的交接。 */
    @Test
    fun aFrameWithoutHandoffDecodesToNull() {
        val decoded = requireNotNull(decodeState("""{"version":2,"connected":true}"""))

        assertNull(decoded.handoff)
    }

    /** 未知状态字面量不升级成 ACCEPTED：按 PENDING 处理，调用方继续等待或超时失败。 */
    @Test
    fun anUnknownHandoffStateIsNotTreatedAsAccepted() {
        val decoded = requireNotNull(
            decodeState("""{"version":2,"handoff":{"state":"SOMETHING_NEW","reason":""}}"""),
        )

        val handoff = requireNotNull(decoded.handoff)
        assertEquals(AssistantHandoffState.PENDING.wireValue, handoff.state)
        assertNull(AssistantHandoffState.of(handoff.state)?.takeIf { it == AssistantHandoffState.ACCEPTED })
    }

    @Test
    fun decodeTimelineMapsSenderAndIdentityBackToEntries() {        val dto = AssistantStateDto(
            timeline = listOf(
                AssistantTimelineEntryDto(
                    id = "m1",
                    sender = "user",
                    text = "你好",
                    messageStatus = "delivered",
                    submissionFailureCode = "AGENT_UNAVAILABLE",
                    clientMessageId = "client-1",
                    localPlaceholder = true,
                ),
                AssistantTimelineEntryDto(id = "m2", sender = "assistant", text = "在的", streaming = true),
            ),
        )

        val entries = decodeTimeline(dto)

        assertEquals(2, entries.size)
        assertEquals("m1", entries[0].key)
        assertTrue(entries[0].isUser)
        assertEquals("delivered", entries[0].messageStatus?.wireValue)
        assertEquals("AGENT_UNAVAILABLE", entries[0].submissionFailureCode)
        assertEquals(ClientMessageId("client-1"), entries[0].clientMessageId)
        assertTrue(entries[0].localPlaceholder)
        assertFalse(entries[1].isUser)
        assertTrue(entries[1].isStreaming)
    }

    /**
     * 执行段身份必须完整跨进程：缺 `generationId` 时助手进程永远判不出「这是执行段」，
     * 工具卡会退化成一条空气泡（见 issue #109）。
     */
    @Test
    fun executionSegmentIdentitySurvivesTheWire() {
        val step = NativeExecutionStep(
            stepId = "step-1",
            eventId = "event-1",
            toolName = "device.shell",
            arguments = """{"command":"ls"}""",
            output = "a.txt",
            status = NativeExecutionStatus.COMPLETED,
            revision = 7L,
            sourceMessageId = "msg-source",
            occurredAt = 1_700_000_000_000L,
        )
        val original = executionEntry(step)

        val dto = original.toDto()
        assertEquals("gen-1", dto.generationId)
        assertTrue("execution-fact 行必须让对端看出它是执行事实", dto.executionFact)
        assertEquals("COMPLETED", dto.executionGenerationState)
        assertEquals(7L, dto.executionSteps.single().revision)
        assertEquals("msg-source", dto.executionSteps.single().sourceMessageId)
        assertEquals(1_700_000_000_000L, dto.executionSteps.single().occurredAt)

        // 走一次真实 JSON 编解码，而不是只比较 DTO 对象。
        val stateDto = requireNotNull(decodeState(encodeState(AssistantStateDto(timeline = listOf(dto)))))
        val decoded = decodeTimeline(stateDto).single()

        assertEquals("gen-1", decoded.generationId)
        assertTrue(decoded.executionFact)
        assertEquals(GenerationState.COMPLETED, decoded.executionGenerationState)
        // 线上没有独立的 eventId：解码时按既有契约沿用 stepId，其余字段逐一相等。
        val decodedStep = decoded.executionSteps.single()
        assertEquals(step.stepId, decodedStep.stepId)
        assertEquals(step.toolName, decodedStep.toolName)
        assertEquals(step.arguments, decodedStep.arguments)
        assertEquals(step.output, decodedStep.output)
        assertEquals(step.status, decodedStep.status)
        assertEquals(step.revision, decodedStep.revision)
        assertEquals(step.sourceMessageId, decodedStep.sourceMessageId)
        assertEquals(step.occurredAt, decodedStep.occurredAt)
    }

    private fun executionEntry(step: NativeExecutionStep): TimelineEntry {
        return TimelineEntry(
            key = "execution-fact:gen-1",
            sender = "system",
            text = "",
            isUser = false,
            timestamp = 1_700_000_000_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = "gen-1",
            executionSteps = listOf(step),
            executionFact = true,
            executionGenerationState = GenerationState.COMPLETED,
        )
    }

    @Test
    fun unknownGenerationStateDecodesAsAbsentRatherThanInvented() {
        val dto = AssistantTimelineEntryDto(
            id = "m1",
            sender = "assistant",
            generationId = "gen-1",
            // 未知终态不能猜成 COMPLETED/FAILED，只能当作「不知道」。
            executionGenerationState = "SOMETHING_NEW",
        )

        val entry = dto.toTimelineEntry()

        assertEquals("gen-1", entry.generationId)
        assertNull(entry.executionGenerationState)
    }

    @Test
    fun executionStepsAndApprovalAreNotLost() {
        val options = listOf(
            ApprovalOption(ApprovalChoice.ONCE, "允许一次", ApprovalOptionStyle.PRIMARY),
            ApprovalOption(ApprovalChoice.SESSION, "本会话允许", ApprovalOptionStyle.SECONDARY),
            ApprovalOption(ApprovalChoice.DENY, "拒绝", ApprovalOptionStyle.DANGER),
        )
        val request = approvalRequest("approval-1", options = options)
        val step = NativeExecutionStep(
            stepId = "step-1",
            eventId = "step-1",
            toolName = "device.shell",
            arguments = """{"command":"ls"}""",
            output = "a.txt\nb.txt",
            status = NativeExecutionStatus.COMPLETED,
        )
        val original = TimelineEntry(
            key = "approval_approval-1",
            sender = "system",
            text = "",
            isUser = false,
            timestamp = 0L,
            pendingAcceptance = false,
            batchGroupId = null,
            approval = ApprovalCardState.Waiting(request),
            executionSteps = listOf(step),
        )

        val roundTripped = original.toDto().toTimelineEntry()

        assertEquals(original.key, roundTripped.key)
        assertEquals(original.executionSteps, roundTripped.executionSteps)
        // 协议只承诺这些审批字段；severity、conversationId 不在线上投影里，不能断言整卡相等。
        val card = roundTripped.approval as? ApprovalCardState.Waiting
        assertEquals(request.approvalId, card?.request?.approvalId)
        assertEquals(request.command, card?.request?.command)
        assertEquals(request.reason, card?.request?.reason)
        assertEquals(request.expiresAt, card?.request?.expiresAt)
        assertEquals(options.map { it.choice }, card?.request?.options?.map { it.choice })
        assertEquals(options.map { it.style }, card?.request?.options?.map { it.style })
        assertEquals(listOf("允许一次", "本会话允许", "拒绝"), card?.request?.options?.map { it.label })
    }

    @Test
    fun approvalCardLifecycleStatesArePreserved() {
        val request = approvalRequest("approval-2")
        val states = listOf<Pair<ApprovalCardState, String>>(
            ApprovalCardState.Waiting(request) to "WAITING",
            ApprovalCardState.Submitting(request, ApprovalChoice.SESSION) to "SUBMITTING:session",
            ApprovalCardState.Resolved(request, ApprovalOutcome.ALLOWED_ONCE) to "RESOLVED:once",
            // 协议只传一条 command；TextOnly 的命令列表由它还原。
            ApprovalCardState.TextOnly(request, commands = listOf(request.command)) to "TEXT_ONLY",
        )

        for ((card, expectedState) in states) {
            val dto = TimelineEntry(
                key = "approval_approval-2",
                sender = "system",
                text = "",
                isUser = false,
                timestamp = 0L,
                pendingAcceptance = false,
                batchGroupId = null,
                approval = card,
            ).toDto()
            assertEquals("编码后的卡片生命周期不得丢失", expectedState, dto.approval?.state)
            assertEquals(request.approvalId.value, dto.approval?.approvalId)
            assertEquals(request.expiresAt, dto.approval?.expiresAt)
            // 解码后必须是同一类生命周期，而不是被折成 WAITING。
            val restored = requireNotNull(decodeTimeline(AssistantStateDto(timeline = listOf(dto))).single().approval)
            assertEquals(card::class, restored::class)
            when (card) {
                is ApprovalCardState.Submitting ->
                    assertEquals(card.choice, (restored as ApprovalCardState.Submitting).choice)
                is ApprovalCardState.Resolved ->
                    assertEquals(card.outcome, (restored as ApprovalCardState.Resolved).outcome)
                is ApprovalCardState.TextOnly ->
                    assertEquals(card.commands, (restored as ApprovalCardState.TextOnly).commands)
                is ApprovalCardState.Waiting -> Unit
            }
        }
    }

    @Test
    fun attachmentMetadataRoundTripsWithoutBytes() {
        val attachment = TimelineAttachment(
            draftId = "draft-9",
            filename = "photo.jpg",
            mediaType = "image/jpeg",
            previewBytes = byteArrayOf(1, 2, 3),
        )
        val entry = TimelineEntry(
            key = "m9",
            sender = "user",
            text = "",
            isUser = true,
            timestamp = 0L,
            pendingAcceptance = false,
            batchGroupId = null,
            attachments = listOf(attachment),
        )

        val dto = entry.toDto()
        assertEquals(1, dto.attachments.size)
        assertTrue(dto.attachments.single().isImage)
        assertEquals("draft-9", dto.attachments.single().localKey)

        val restored = dto.toTimelineEntry().attachments.single()
        assertEquals("draft-9", restored.draftId)
        assertEquals("photo.jpg", restored.filename)
        assertEquals("image/jpeg", restored.mediaType)
        assertNull("线上协议不传字节", restored.previewBytes)
    }

    @Test
    fun unknownVersionIsDroppedInsteadOfMisread() {
        assertNull(decodeState("""{"version":1,"connected":true}"""))
        assertNull(decodeState("""{"version":3,"connected":true}"""))
        assertNull(decodeState("""{"connected":true}"""))
    }

    @Test
    fun malformedPayloadReturnsNull() {
        assertNull(decodeState("not json at all"))
        assertNull(decodeState(""))
        assertNull(decodeState("""[{"version":2}]"""))
    }

    @Test
    fun unknownEnumerationsDegradeToNeutralDefaults() {
        val decoded = requireNotNull(
            decodeState(
                """
                {"version":2,"timeline":[
                  {"id":"m1","sender":"assistant","text":"x","messageStatus":"future-status",
                   "executionSteps":[{"stepId":"s1","toolName":"t","status":"FUTURE","arguments":"{}"}],
                   "approval":{"approvalId":"a1","state":"FUTURE_STATE","command":"c","reason":"r","expiresAt":1,
                     "options":[{"choice":"future","style":"future"}]}
                  }
                ]}
                """.trimIndent(),
            ),
        )
        val entry = decodeTimeline(decoded).single()
        assertNull("未知消息状态不得冒充已知状态", entry.messageStatus)
        assertEquals(NativeExecutionStatus.UNKNOWN, entry.executionSteps.single().status)
        val card = entry.approval as ApprovalCardState.Waiting
        assertEquals(ApprovalChoice.UNKNOWN, card.request.options.single().choice)
        assertEquals(ApprovalOptionStyle.NEUTRAL, card.request.options.single().style)
    }

    @Test
    fun approvalWithoutUsableIdIsDropped() {
        val decoded = requireNotNull(
            decodeState(
                """{"version":2,"timeline":[{"id":"m1","sender":"assistant","text":"x",
                   "approval":{"approvalId":"bad id with spaces","state":"WAITING","command":"c"}}]}""",
            ),
        )
        assertNull(decodeTimeline(decoded).single().approval)
    }
}
