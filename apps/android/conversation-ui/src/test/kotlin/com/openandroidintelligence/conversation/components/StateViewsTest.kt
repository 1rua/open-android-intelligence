package com.openandroidintelligence.conversation.components

import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.state.WorkbenchNotices
import com.openandroidintelligence.conversation.workbench.attachmentStateLabel
import com.openandroidintelligence.conversation.workbench.formatAttachmentSize
import com.openandroidintelligence.conversation.workbench.generationLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.openandroidintelligence.ui.resources.R as UiR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN")
class StateViewsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val connectionFallbackText get() = context.getString(UiR.string.conv_state_fallback_connection)

    @Test
    fun `缺回执时保留原批次和附件的操作指引且不显示内部错误码`() {
        assertEquals("原批次含已删除消息，只能查询其余成员，禁止重发", context.noticeText(WorkbenchNotices.BatchDeleted))
        assertEquals("原批次已有受理或删除事实，请重新查询确认", context.noticeText(WorkbenchNotices.BatchAccepted))
        assertEquals("点击发送可查询并重试原消息", context.noticeText(WorkbenchNotices.RetryMessage))
        assertEquals("请确认并查询待处理批次", context.noticeText(WorkbenchNotices.RetryBatch))
        assertTrue(context.noticeText("ATTACHMENT_DELIVERY_UNCONFIRMED").contains("移除"))
        assertEquals("电脑没有返回发送结果。", context.noticeText("SEND_OUTCOME_UNKNOWN:UNKNOWN"))
    }

    @Test
    fun `投递包装后仍能识别引导不可用和建会话的具体原因`() {
        assertEquals(context.getString(UiR.string.conv_state_steer_failed), context.noticeText("SEND_FAILED:STEER_UNAVAILABLE"))
        assertEquals(context.getString(UiR.string.conv_create_hermes_upstream),
            context.noticeText("SEND_FAILED:CONVERSATION_CREATE_FAILED:HERMES_UPSTREAM_ERROR"))
    }

    @Test
    fun knownFailuresAndFallbacksDoNotMentionRetiredServices() {
        val codes = listOf("APPROVAL_FAILED", "CONVERSATION_MANAGEMENT_UNSUPPORTED", "MASTER_KEY_UNAVAILABLE",
            "NEGOTIATION_FAILED", "SESSION_REVOKED", "SSL", "UNKNOWN")
        for (label in codes.map { context.readableFailure(it) } + connectionFallbackText) {
            assertTrue(label, label.isNotBlank() && !label.contains("Gateway", ignoreCase = true) && !label.contains("网关"))
        }
    }

    @Test
    fun localSaveFailureNamesPhoneStorageWithoutReportingANetworkDisconnect() {
        for (code in listOf("LOCAL_SAVE_FAILED:IOException", "EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:LOCAL_SAVE_FAILED:IOException")) {
            val text = context.noticeText(code)
            assertTrue(text.contains("保存") && text.contains("存储"))
            assertTrue(text.contains("重新进入会话"))
            assertTrue("本机保存错误不能报网络断线", !text.contains("通道已断开") && !text.contains("检查网络"))
            assertTrue("本机同步失败不能声称 Agent 任务停止", !text.contains("任务已停止") && !text.contains("任务已取消"))
        }
    }

    @Test
    fun ackFailureNamesTheUnconfirmedProgressAndPreservesLocalRecords() {
        val text = context.noticeText("EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:ACK_FAILED:IOException")
        assertTrue(text.contains("确认") && text.contains("本机") && text.contains("已保留"))
        assertTrue(text.contains("重新进入会话"))
        assertTrue(!text.contains("通道已断开") && !text.contains("任务已停止") && !text.contains("任务已取消"))
    }

    @Test
    fun nativeProtocolAndProjectionFailuresCannotBeMisreportedAsNetworkOutages() {
        for (code in listOf("EVENT_APPLY_FAILED:IllegalStateException",
            "EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:READ_FAILED:AGENT_RESPONSE_INVALID",
            "EVENTS_FAILED:NATIVE_EVENT_SYNC_FAILED:READ_FAILED:NATIVE_EVENT_SCOPE_MISMATCH")) {
            val text = context.noticeText(code)
            assertTrue(text.contains("同步") && text.contains("重试"))
            assertTrue(text.contains("版本") || text.contains("数据"))
            assertTrue(!text.contains("通道已断开") && !text.contains("检查网络"))
            assertTrue(!text.contains("任务已停止") && !text.contains("任务已取消"))
        }
        assertTrue(context.noticeText("EVENTS_FAILED:EVENT_STREAM_FAILED").contains("实时通道已断开"))
    }

    @Test
    fun sessionRejectionNamesThePostLoginEventChannelAndKeepsAccountHistory() {
        val rejected = context.readableFailure("SESSION_REJECTED", connectionFallbackText)
        assertTrue("登录成功后的事件认证拒绝必须区分于网络失败", rejected.contains("登录") && rejected.contains("事件"))
        assertTrue("必须提示保留账号和历史记录", rejected.contains("历史") && rejected.contains("保留"))
        val revoked = context.readableFailure("SESSION_REVOKED", connectionFallbackText)
        assertTrue("会话撤销必须明确引导重新登录", revoked.contains("会话") && revoked.contains("重新登录"))
    }

    @Test
    fun localInitializationFailureNamesTheLocalStageWithoutBlamingTheGatewayNetwork() {
        val failure = context.readableFailure("POST_LOGIN_INITIALIZATION_FAILED:WORKBENCH", connectionFallbackText)
        assertTrue("初始化失败必须明确已经登录成功", failure.contains("登录") && failure.contains("成功"))
        assertTrue("工作台和本机数据必须有对应说明", failure.contains("工作台") && failure.contains("本机"))
        assertTrue("失败不应建议用户删除历史", failure.contains("保留"))
        assertTrue("已知初始化错误不能落到通用连接失败", failure != connectionFallbackText)
    }

    @Test
    fun readableFailureMapsAllProtocolErrorCodesToHumanActionableGuidance() {
        val cursorExpired = context.readableFailure("CURSOR_EXPIRED:evt_123")
        assertTrue("CURSOR_EXPIRED 必须提示刷新重新同步", cursorExpired.contains("重新同步") || cursorExpired.contains("过期"))

        val outcomeUnknown = context.readableFailure("OUTCOME_UNKNOWN")
        assertTrue("OUTCOME_UNKNOWN 必须提醒避免重复提交", outcomeUnknown.contains("核实") || outcomeUnknown.contains("重复"))

        val conflict = context.readableFailure("IDEMPOTENCY_CONFLICT:409")
        assertTrue("409冲突必须提示核实结果", conflict.contains("冲突") || conflict.contains("核实"))

        val unauth = context.readableFailure("UNAUTHORIZED_401")
        assertTrue("未授权必须引导重新登录", unauth.contains("重新登录") || unauth.contains("凭据"))

        val forbidden = context.readableFailure("FORBIDDEN:REVOKED")
        assertTrue("禁止访问必须提示权限", forbidden.contains("权限"))

        val ssl = context.readableFailure("SSLHandshakeException: TLS pin mismatch")
        assertTrue("证书错误必须提示安全连接与证书", ssl.contains("证书") || ssl.contains("安全连接"))

        val storageUnavailable = context.readableFailure("ATTACHMENT_STORAGE_UNAVAILABLE")
        assertTrue("附件暂存不可用必须提示服务端存储", storageUnavailable.contains("存储"))

        val rateLimit = context.readableFailure("RATE_LIMIT_EXCEEDED:429")
        assertTrue("限频必须提示稍后重试", rateLimit.contains("频繁") || rateLimit.contains("稍后"))

        val timeout = context.readableFailure("SocketTimeoutException: timed out")
        assertTrue("超时必须提示检查网络", timeout.contains("超时") || timeout.contains("网络"))

        val fallback = context.readableFailure("SOME_UNKNOWN_GATEWAY_INTERNAL_ERROR")
        assertTrue("兜底文案必须友好", fallback.contains("暂时无法") || fallback.contains("重试"))

        val emptyCode = context.readableFailure("")
        assertTrue("空错误码必须命中友好兜底", emptyCode.contains("暂时无法") || emptyCode.contains("重试"))
    }

    @Test
    fun versionMismatchIsNamedAsSuchInsteadOfBeingReportedAsANetworkProblem() {
        // 2026-09-22 真机故障：App 与插件各算出的核心 Schema 摘要不同，Gateway 按契约 §4
        // 拒绝协商（406），而旧文案只给了兜底句，用户以为是自己网络不通。
        val mismatch = context.readableFailure("PROTOCOL_INCOMPATIBLE:406")
        assertTrue("版本不一致必须指向两端版本", mismatch.contains("版本"))
        assertTrue("必须给出可执行的下一步", mismatch.contains("升级") || mismatch.contains("重新登录"))

        val hostMismatch = context.readableFailure("HOST_INCOMPATIBLE:503")
        assertTrue("宿主不兼容必须指向 Agent 端", hostMismatch.contains("宿主") || hostMismatch.contains("插件"))

        val incompleteHandshake = context.readableFailure("NEGOTIATION_FAILED:400")
        assertTrue("协商或连接失败必须点名协商或连接", incompleteHandshake.contains("协商") || incompleteHandshake.contains("连接"))
    }

    @Test
    fun agentAttachmentFailuresAreReportedAsProcessingFailures() {
        assertTrue(context.readableFailure("AGENT_MESSAGE_FAILED:AGENT_MEDIA_REJECTED").contains("不支持处理"))
        assertTrue(context.readableFailure("AGENT_MESSAGE_FAILED:ATTACHMENT_READ_FAILED").contains("重新选择"))
        assertTrue(context.readableFailure("AGENT_MESSAGE_FAILED:MODEL_REQUEST_REJECTED").contains("模型"))
    }

    @Test
    fun statusOnlyRefusalIsStillReportedAsAVersionMismatchButNotEveryOccurrenceOf406() {
        // 登录时协商已失效：`GatewayAuthClient` 在非 2xx 时只能回落到状态码，而契约把
        // 406 专属给 PROTOCOL_INCOMPATIBLE，所以这条路径也必须指向「两端版本不一致」。
        val loginRefusal = context.readableFailure("AUTHENTICATION_FAILED:406")
        assertTrue("只带状态码的拒绝必须指向版本", loginRefusal.contains("版本"))

        val bare = context.readableFailure("406")
        assertTrue("裸状态码也必须被识别", bare.contains("版本"))

        // 反面：恰好含这三个数字的标识不能被误判成版本问题，否则会给用户错误的升级指引。
        val unrelated = context.readableFailure("SEND_FAILED:406001", "兜底说明")
        assertEquals("兜底说明", unrelated)
    }

    @Test
    fun moreSpecificCodesWinOverTheNegotiationFailedPrefix() {
        // `NEGOTIATION_FAILED:` 前缀会包着更具体的原因：TLS 身份缺失必须命中它自己的说明，
        // 否则安全要求会被说成笼统的「协商失败」，用户会去重试而不是检查证书。
        val missingIdentity = context.readableFailure("NEGOTIATION_FAILED:missing-tls-identity")
        assertTrue("必须命中 TLS 身份说明", missingIdentity.contains("TLS") || missingIdentity.contains("身份"))
        assertTrue("不能被泛化的协商失败说明覆盖", !missingIdentity.contains("没有完成协议协商"))
    }

    @Test
    fun callersCanSupplyTheirOwnFallbackWithoutLosingKnownCodes() {
        val connectionFallback = "连接失败，请检查地址与网络后重试。"
        assertEquals(
            "未知码必须使用调用方给的兜底文案",
            connectionFallback,
            context.readableFailure("SOME_UNKNOWN_GATEWAY_INTERNAL_ERROR", connectionFallback),
        )
        assertEquals(
            "已知码不受自定义兜底影响",
            context.readableFailure("CURSOR_EXPIRED"),
            context.readableFailure("CURSOR_EXPIRED", connectionFallback),
        )
        assertEquals(
            "默认兜底仍是内容加载场景的说明",
            context.getString(UiR.string.conv_state_fallback_content),
            context.readableFailure("SOME_UNKNOWN_GATEWAY_INTERNAL_ERROR"),
        )
    }

    @Test
    fun allNineAttachmentStatesHaveExplicitDistinctLabels() {
        val states = AttachmentState.values()
        assertEquals(9, states.size)
        val labels = states.map { attachmentStateLabel(it) }
        states.forEach { state ->
            val label = attachmentStateLabel(state)
            assertTrue("附件状态 $state 必须有具体中文说明", label.isNotBlank())
        }
        assertEquals("所有状态标签必须明确独立", states.size, labels.toSet().size)
    }

    @Test
    fun generationStatesHaveClearExplanationsAndNoFabricatedTerminalState() {
        assertNull(context.generationLabel(GenerationState.IDLE))
        assertNull(context.generationLabel(GenerationState.COMPLETED))
        assertEquals("消息已接收，等待回复", context.generationLabel(GenerationState.QUEUED))
        assertEquals("正在接收回复", context.generationLabel(GenerationState.RUNNING))
        assertEquals("正在请求停止，等待确认", context.generationLabel(GenerationState.CANCEL_REQUESTED))
        assertEquals("本次生成已停止", context.generationLabel(GenerationState.CANCELLED))
        assertNull(context.generationLabel(GenerationState.FAILED))
        assertEquals("当前不支持停止生成", context.generationLabel(GenerationState.UNSUPPORTED))
        assertNull(context.generationLabel(GenerationState.OUTCOME_UNKNOWN))
    }

    @Test
    fun formatAttachmentSizeHandlesBoundaryValues() {
        assertEquals("0 B", formatAttachmentSize(0))
        assertEquals("512 B", formatAttachmentSize(512))
        assertEquals("1023 B", formatAttachmentSize(1023))
        assertEquals("1 KB", formatAttachmentSize(1024))
        assertEquals("1023 KB", formatAttachmentSize(1024 * 1024 - 1))
        assertTrue(formatAttachmentSize(1024 * 1024).contains("1.0 MB"))
        assertTrue(formatAttachmentSize(5 * 1024 * 1024).contains("5.0 MB"))
    }

    @Test
    fun validationAndSteeringErrorCodesHaveDistinctChineseGuidance() {
        val codes = listOf(
            "IMAGE_FORMAT_UNSUPPORTED",
            "IMAGE_TOO_LARGE",
            "IMAGE_DIMENSIONS_INVALID",
            "ATTACHMENT_COUNT_EXCEEDED",
            "MESSAGE_TEXT_TOO_LONG",
            "IMAGE_ATTACHMENT_UNSUPPORTED",
            "STEERING_UNSUPPORTED",
        )
        val fallback = "FALLBACK_SENTINEL"
        val messages = codes.map { code ->
            val text = context.readableFailure("SEND_FAILED:$code", fallback)
            assertTrue("错误码 $code 必须命中独立文案而非兜底", text != fallback && text.isNotBlank())
            assertTrue("错误码 $code 不得原样暴露给用户：$text", !text.contains(code))
            text
        }
        assertEquals("7 个错误码文案必须互不相同", codes.size, messages.toSet().size)
        val queueOnly = context.getString(UiR.string.conv_composer_queue_only_hint)
        val attachQueueOnly = context.getString(UiR.string.conv_composer_queue_only_attachments_hint)
        assertTrue(queueOnly.isNotBlank() && attachQueueOnly.isNotBlank() && queueOnly != attachQueueOnly)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun validationAndSteeringErrorCodesHaveDistinctEnglishGuidance() {
        val codes = listOf(
            "IMAGE_FORMAT_UNSUPPORTED",
            "IMAGE_TOO_LARGE",
            "IMAGE_DIMENSIONS_INVALID",
            "ATTACHMENT_COUNT_EXCEEDED",
            "MESSAGE_TEXT_TOO_LONG",
            "IMAGE_ATTACHMENT_UNSUPPORTED",
            "STEERING_UNSUPPORTED",
        )
        val fallback = "FALLBACK_SENTINEL"
        val messages = codes.map { code ->
            val text = context.readableFailure("SEND_FAILED:$code", fallback)
            assertTrue("English copy for $code must not fall back", text != fallback && text.isNotBlank())
            assertTrue("English copy for $code must not leak raw code: $text", !text.contains(code))
            assertTrue("English copy for $code must not contain Chinese: $text", text.none { it in '\u4e00'..'\u9fff' })
            text
        }
        assertEquals("All 7 English messages must be distinct", codes.size, messages.toSet().size)
        val queueOnly = context.getString(UiR.string.conv_composer_queue_only_hint)
        val attachQueueOnly = context.getString(UiR.string.conv_composer_queue_only_attachments_hint)
        assertTrue(queueOnly.isNotBlank() && attachQueueOnly.isNotBlank() && queueOnly != attachQueueOnly)
        assertTrue(listOf(queueOnly, attachQueueOnly).all { hint -> hint.none { it in '\u4e00'..'\u9fff' } })
    }
}
