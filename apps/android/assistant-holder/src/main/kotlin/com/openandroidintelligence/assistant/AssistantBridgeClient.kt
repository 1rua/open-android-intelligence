package com.openandroidintelligence.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.TransactionTooLargeException
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.ASSISTANT_QUESTION_COMMAND
import com.openandroidintelligence.conversation.assistant.ASSISTANT_QUESTION_PAYLOAD_KEY
import com.openandroidintelligence.conversation.assistant.AssistantQuestionCommand
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.assistant.encodeQuestionCommand
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 绑定主进程并接收版本化的状态和预览。助手进程不初始化 Gateway、不持有凭据。 */
internal class AssistantBridgeClient(
    internal val context: Context,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) {
    constructor(context: Context, screenPreviews: AssistantLocalPreviews) : this(context) {
        this.screenPreviews = screenPreviews
    }

    private var screenPreviews: AssistantLocalPreviews? = null
    val screenPreparation = AssistantScreenPreparation { mainHandler.post(::clearScreenPreparationAdvisory) }
    private val current = MutableStateFlow(AssistantState())

    val state: StateFlow<AssistantState> = current.asStateFlow()

    private var bridge: Messenger? = null
    private var token: String? = null
    private var bound = false
    private var disposed = false

    private var desiredPresence: Boolean? = null

    /** 草稿入队前通知宿主，避免桥接回显延迟导致误进全屏定格。 */
    var onDraftDispatched: ((String) -> Unit)? = null

    private var sentPresence: Boolean? = null

    private var lastRevision = 0L
    /** 状态帧暂时没有会话身份时，仍用上一个已知身份隔离本地编辑。 */
    private var lastKnownSessionId: String? = null
    private var localDraft: String? = null
    private var lastEchoedDraft: String? = null
    private var draftRevision = 0L
    private data class PendingSend(val sessionId: String, val requestId: String, val draftRevision: Long)
    private var pendingSend: PendingSend? = null
    private var handoffAdvisory: String? = null
    private var advisoryBeforeHandoff: String? = null
    private var receiverGeneration = 0L
    private var receiver = createReceiver(receiverGeneration)

    private fun createReceiver(generation: Long) = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            if (disposed || generation != receiverGeneration) return@Handler true
            // 协议版本不符的消息整条丢弃：宁可停在上一帧，也不误解一次未知格式。
            if (message.data.getInt("version") != ASSISTANT_BRIDGE_VERSION) return@Handler true
            if (receiveScreenImport(message.data)) return@Handler true
            val published = message.data.getString("state") ?: return@Handler true
            val parsed = parseAssistantState(published) ?: return@Handler true
            // 状态帧按 revision 单调递增；旧帧晚到不能把界面倒退回去。
            if (lastRevision != 0L && parsed.revision <= lastRevision) return@Handler true
            lastRevision = parsed.revision
            applyPublishedSession(message.data, parsed)
            // 首帧带回 token 后，把绑定前声明的可见性补发一次：主进程要等确认
            // 客户端仍在展示该会话后才抑制原生气泡。已经发过就不用重复。
            replayPresenceIfNeeded()
            true
        },
    )

    private fun applyPublishedSession(body: Bundle, parsed: AssistantState) {
        val tokenChanged = updateFrameToken(body)
        val scopeChanged = tokenChanged || parsed.sessionId != lastKnownSessionId
        if (scopeChanged || !parsed.sessionReady) screenPreparation.clear()
        screenPreviews?.syncFrame(body, parsed, current.value.activeThread, scopeChanged, desiredPresence != false)
        applySessionState(parsed, bridgeTokenChanged = tokenChanged)
    }

    private fun receiveScreenImport(body: Bundle): Boolean {
        val result = AssistantScreenImportIpc.readResult(body, token, lastKnownSessionId) ?: return false
        screenPreviews?.finishScreenImport(result.request.requestId, result.draftId)
        return true
    }

    private fun updateFrameToken(body: Bundle): Boolean {
        val newToken = body.getString("token") ?: return false
        if (newToken == token) return false
        token = newToken
        return true
    }

    private fun applySessionState(parsed: AssistantState, bridgeTokenChanged: Boolean) {
        val previous = current.value
        val sessionId = parsed.sessionId?.takeIf(String::isNotBlank)
        val sessionUnavailable = sessionId == null && lastKnownSessionId != null
        val sessionChanged = sessionId != null && lastKnownSessionId != null && sessionId != lastKnownSessionId
        val sessionReady = sessionId != null && parsed.sessionReady
        val completeComposer = sessionReady && !parsed.bridgeComposerOmitted
        // 精简帧可能只省略附件，保留的非空草稿仍可确认回显。
        val hasDraftProjection = completeComposer || (sessionReady && parsed.draft.isNotEmpty())
        if (sessionChanged) {
            clearSessionEdits()
        } else if (!sessionReady && previous.sessionId != null && previous.sessionReady &&
            localDraft == null && (!previous.bridgeComposerOmitted || previous.draft.isNotEmpty())
        ) {
            // 已回显的草稿也可能先于工作区被清空，仅在原令牌恢复且主进程草稿为空时补回。
            lastEchoedDraft = previous.draft.takeIf(String::isNotEmpty)
        }
        if (sessionId != null) lastKnownSessionId = sessionId

        val pending = pendingSend
        val receipt = parsed.sendReceipt
        val matches = pending != null && sessionId == pending.sessionId && receipt?.requestId == pending.requestId
        val accepted = matches && !receipt?.clientMessageId.isNullOrBlank()
        if (matches) pendingSend = null
        val recovered = sessionReady && parsed.connected &&
            (previous.sessionId != sessionId || !previous.canInteract)
        // 恢复会话或换了桥接凭据后，不能沿用旧通道中尚未回显的草稿入队结果。
        var draftReplayPending = previous.draftReplayPending || recovered || bridgeTokenChanged
        // 只有完整帧的空草稿才需要补回旧回显。
        if (hasDraftProjection && parsed.connected && lastEchoedDraft != null) {
            if (localDraft == null && parsed.draft.isEmpty() && !accepted) {
                localDraft = lastEchoedDraft
                draftReplayPending = true
            }
            lastEchoedDraft = null
        }
        // 匹配的接纳回执只消费该次原稿。等待回执时保留本地编辑，避免回显帧先清掉它。
        if (accepted && pending?.draftRevision == draftRevision) {
            localDraft = null
            lastEchoedDraft = null
        } else if (hasDraftProjection && pendingSend == null && localDraft == parsed.draft) {
            localDraft = null
        }
        if (localDraft == null) {
            // 草稿被省略时，仍需确认主进程是否保留了断线前回显的稿件。
            draftReplayPending = lastEchoedDraft != null
        }

        // 身份未知时不发布会话数据。只允许显示用户在这段时间刚输入的文字。
        val projection = if (sessionUnavailable) {
            AssistantState(
                connected = parsed.connected,
                sessionReady = false,
                revision = parsed.revision,
                draft = previous.draft.takeIf { previous.bridgeAvailable && previous.sessionId == null }.orEmpty(),
                notice = parsed.notice,
                bridgeContentOmitted = parsed.bridgeContentOmitted,
                bridgeComposerOmitted = parsed.bridgeComposerOmitted,
                appearance = parsed.appearance,
            )
        } else {
            // 精简帧里的空草稿不覆盖同一助理会话此前显示的未发送内容。
            val projectedDraft = parsed.draft.ifEmpty {
                previous.draft.takeIf { parsed.bridgeComposerOmitted && sessionId == previous.sessionId && !accepted }.orEmpty()
            }
            parsed.copy(sessionId = sessionId, draft = localDraft ?: projectedDraft)
        }
        val resetHandoffAdvisory = sessionChanged || recovered
        current.value = projection.copy(
            bridgeAvailable = true,
            draftReplayPending = draftReplayPending,
            acceptedSendRequestId = if (accepted) pending?.requestId else
                previous.acceptedSendRequestId.takeUnless { sessionChanged || sessionUnavailable },
            advisory = if (resetHandoffAdvisory && previous.advisory == handoffAdvisory) {
                advisoryBeforeHandoff
            } else previous.advisory,
        )
        if (resetHandoffAdvisory) {
            handoffAdvisory = null
            advisoryBeforeHandoff = null
        }
        // 连接可能先于发送回执恢复。等原请求有结果后再同步尚存的编辑，不重发发送命令。
        val draft = localDraft
        if (hasDraftProjection && parsed.connected && pendingSend == null && draftReplayPending &&
            draft != null && queueDraft(draft)
        ) {
            // 草稿和交接通过同一 Messenger 顺序处理，草稿入队后即可交接。
            current.value = current.value.copy(draftReplayPending = false)
        }
    }

    private fun clearPendingScreenImports() {
        screenPreparation.clear()
        screenPreviews?.clearPendingScreenImports()
    }

    private fun clearSessionEdits() {
        clearPendingScreenImports()
        pendingSend = null
        localDraft = null
        lastEchoedDraft = null
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (disposed) return
            bridge = service?.let(::Messenger)
            if (bridge == null) {
                markDisconnected(context.getString(UiR.string.assistant_service_unavailable_open_app))
                return
            }
            // 重新绑定会得到新的 token 与从 1 重新开始的服务端帧序号，
            // 旧的序号门槛必须清掉，否则新会话的首帧会被当成"乱序"丢掉。
            // 新连接在主进程侧是从 `visible=false` 开始的，可见性也要重发。
            lastRevision = 0L
            token = null
            clearPendingScreenImports()
            receiver = createReceiver(++receiverGeneration)
            sentPresence = null
            command(COMMAND_CONNECT)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            markDisconnected(context.getString(UiR.string.assistant_service_interrupted_reopen))
        }

        override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)

        override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)
    }

    fun connect() {
        if (bound || disposed) return
        bound = runCatching {
            context.bindService(
                Intent().setClassName(context.packageName, BRIDGE_SERVICE),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        }.getOrDefault(false)
        if (!bound) {
            markDisconnected(context.getString(UiR.string.assistant_service_unavailable_open_app))
        }
    }

    /** 解除绑定并通知主进程释放这个客户端；调用后实例不可再用。 */
    fun dispose() {
        if (disposed) return
        command(COMMAND_DISCONNECT)
        disposed = true
        clearScreenPreviews()
        clearSessionEdits()
        lastKnownSessionId = null
        bridge = null
        token = null
        lastRevision = 0L
        if (bound) {
            runCatching { context.unbindService(connection) }
            bound = false
        }
        // 关闭后不再保留任何"已连接"的残影。
        current.value = AssistantState(bridgeAvailable = false)
    }

    /** 请求主进程切换会话，新的会话身份由状态帧下发。 */
    fun sessionNew(): Boolean {
        val delivered = command(COMMAND_SESSION_NEW)
        if (delivered) clearSessionEdits()
        return delivered
    }

    /** 声明窗口可见性。桥接未就绪时保存意图，供首帧后补发。 */
    fun setPresence(visible: Boolean): Boolean {
        desiredPresence = visible
        if (!visible) clearScreenPreviews()
        // 尚未绑定/还没拿到 token 时通道不存在，这不是"连接中断"：只记住意图，
        // 由首帧状态补发。直接走 command() 会被当成发送失败并错误地显示断连提示。
        if (bridge == null || token == null) return false
        // 主进程已经确认同一状态就不再重复发：宿主可能先后在 onStart 与
        // onResume 各声明一次，重复帧只会让主进程多做一次无意义的发布。
        if (sentPresence == visible) return true
        return deliverPresence(visible)
    }

    /** 把最近一次声明的可见性真正发出去；返回命令是否已送达。 */
    private fun deliverPresence(visible: Boolean): Boolean {
        val delivered = command(COMMAND_PRESENCE) { putBoolean("visible", visible) }
        if (delivered) sentPresence = visible
        return delivered
    }

    /**
     * 绑定建立后补发可见性。
     *
     * 只有"界面想要的状态"与"主进程已知的状态"不一致时才发：正常路径下
     * [setPresence] 已经送达，这里不会产生重复命令。
     */
    private fun replayPresenceIfNeeded() {
        val desired = desiredPresence ?: return
        if (desired == sentPresence) return
        deliverPresence(desired)
    }

    private fun clearScreenPreparationAdvisory() {
        if (!screenPreparation.hasPending && current.value.advisory == context.getString(UiR.string.conv_composer_attachment_preparing)) {
            clearAdvisory()
        }
    }

    /** 返回发送命令是否入队。草稿仅在收到匹配的接纳回执后清理。 */
    fun send(): Boolean = send(current.value.draft)

    fun send(text: String, requestId: String = java.util.UUID.randomUUID().toString()): Boolean {
        val sessionId = current.value.sessionId ?: return false
        if (current.value.bridgeComposerOmitted || requestId.isBlank() || pendingSend != null) return false
        val bounded = text.take(MAX_ASSISTANT_DRAFT_CHARS)
        localDraft = bounded
        if (screenPreparation.hasPending) {
            current.value = current.value.copy(draft = bounded)
            showAdvisory(context.getString(UiR.string.conv_composer_attachment_preparing))
            return false
        }
        val pending = PendingSend(sessionId, requestId, draftRevision)
        pendingSend = pending
        val delivered = command(COMMAND_SEND) {
            putString("sendRequestId", requestId)
            putString("text", bounded)
        }
        if (!delivered) pendingSend = null
        return delivered
    }

    fun cancel() {
        command(COMMAND_CANCEL)
    }

    /** 草稿同步：上限与主进程校验保持一致（50 000 字符）。 */
    fun updateDraft(text: String) {
        if (current.value.bridgeComposerOmitted) return
        if (text.length > MAX_ASSISTANT_DRAFT_CHARS) {
            showAdvisory(context.getString(UiR.string.assistant_draft_exceed_limit, MAX_ASSISTANT_DRAFT_CHARS))
        }
        val bounded = text.take(MAX_ASSISTANT_DRAFT_CHARS)
        draftRevision++
        localDraft = bounded
        onDraftDispatched?.invoke(text)
        val queued = queueDraft(bounded)
        current.value = current.value.copy(draft = bounded, draftReplayPending = !queued || !current.value.canInteract)
    }

    private fun queueDraft(text: String): Boolean =
        current.value.sessionId != null && bridge != null && token != null &&
            command(COMMAND_DRAFT) { putString("text", text) }

    /** 只投递同一帧的问答动作；提交状态由主进程的投影更新。 */
    fun submitQuestionAction(
        sessionId: String,
        conversationId: String,
        navigationEpoch: Long,
        questionId: AgentQuestionId,
        action: AgentQuestionAction,
    ): Boolean {
        val state = current.value
        if (disposed || !state.canInteract || token == null || state.sessionId != sessionId ||
            state.activeThread != conversationId || state.questionNavigationEpoch != navigationEpoch
        ) return false
        val request = AssistantQuestionCommand(sessionId, conversationId, navigationEpoch, questionId, action)
        val payload = encodeQuestionCommand(request) ?: run {
            showAdvisory(context.getString(UiR.string.agent_question_bridge_payload_too_large))
            return false
        }
        return command(ASSISTANT_QUESTION_COMMAND) { putString(ASSISTANT_QUESTION_PAYLOAD_KEY, payload) }
    }

    /** 从当前草稿移除一个附件（按附件草稿 ID）。 */
    fun removeAttachment(draftId: String): Boolean {
        if (draftId.isBlank()) return false
        return command(COMMAND_ATTACHMENT_REMOVE) { putString("draftId", draftId) }
    }

    /**
     * 提交一次审批决策。
     *
     * [choice] 是 Gateway 的审批意图（once / session / always / deny）；未知意图不发，
     * 避免把一个对端不认识的档位当成合法裁决。返回命令是否已送达。
     */
    fun decideApproval(approvalId: String, choice: ApprovalChoice): Boolean {
        if (approvalId.isBlank() || choice == ApprovalChoice.UNKNOWN) return false
        return command(COMMAND_APPROVAL) {
            putString("approvalId", approvalId)
            putString("choice", choice.wireValue)
        }
    }

    /**
     * 请求把当前助手会话 + 草稿 + 附件交给主 App（上滑交接）。
     *
     * 命令只带本次请求的代次 [handoffId]：会话身份由主进程已持有的 `sessionToken` 决定。
     * 结果随下一次状态帧的 `handoff` 字段下发（PENDING/ACCEPTED/REJECTED）并原样带回同
     * 一个代次；调用方必须等**本轮**回执，不能把「命令送达」或上一轮的终态当成成功。
     */
    fun requestHandoff(handoffId: String, deadlineElapsedRealtimeMs: Long? = null): Boolean {
        val state = current.value
        if (handoffId.isBlank() || !state.canHandoff || state.sessionId == null || token == null) return false
        return command(COMMAND_HANDOFF) {
            putString("handoffId", handoffId)
            deadlineElapsedRealtimeMs?.let { putLong("deadlineElapsedRealtimeMs", it) }
        }
    }

    fun cancelHandoff(handoffId: String): Boolean =
        command("handoff.cancel") { putString("handoffId", handoffId) }

    /**
     * 请求把本进程选中的文件加入主进程的草稿（一次最多 [MAX_COMPOSER_ATTACHMENTS] 个）。
     *
     * 只传 URI 字符串，不传字节：同 UID + 持久化读授权让主进程直接读同一 URI，
     * 避免把 8MB 级字节跨进程复制，也避免在本进程再实现一套文件读取逻辑。
     * 空列表或超限的列表直接拒绝（返回 false），由调用方提示，不静默裁剪。
     */
    fun attachFiles(uris: List<String>): Boolean {
        val bounded = uris.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (bounded.isEmpty() || bounded.size > MAX_COMPOSER_ATTACHMENTS) return false
        return command(COMMAND_ATTACHMENT) {
            putStringArray("uris", bounded.toTypedArray())
            putInt("count", bounded.size)
        }
    }

    /** 请求重试一次失败：时间线读取或未确认的发送，两者语义不同，必须由调用方明示。 */
    fun retry(target: AssistantRetryTarget): Boolean =
        command(COMMAND_RETRY) { putString("target", target.wireValue) }

    /** 一次性提示（截图缺失、附件编码失败等）；由界面显式关闭。 */
    fun showAdvisory(message: String) {
        if (disposed) return
        handoffAdvisory = null
        advisoryBeforeHandoff = null
        current.value = current.value.copy(advisory = message)
    }

    fun showHandoffAdvisory(message: String) {
        if (disposed) return
        if (handoffAdvisory == null) advisoryBeforeHandoff = current.value.advisory
        handoffAdvisory = message
        current.value = current.value.copy(advisory = message)
    }

    fun consumeAcceptedSend(requestId: String) {
        if (current.value.acceptedSendRequestId == requestId) {
            current.value = current.value.copy(acceptedSendRequestId = null)
        }
    }

    fun clearAdvisory() {
        if (disposed) return
        if (current.value.advisory == null) return
        val restored = if (current.value.advisory == handoffAdvisory) advisoryBeforeHandoff else null
        handoffAdvisory = null
        advisoryBeforeHandoff = null
        current.value = current.value.copy(advisory = restored)
    }

    /** 接管所选位图，并在编码前把已有本地预览交给本次导入请求。 */
    fun attachScreen(bitmap: Bitmap, filename: String = AssistantScreenImportIpc.DEFAULT_FILENAME, previewKey: String? = null) {
        val expectedBridge = bridge
        val expectedToken = token
        val sessionId = current.value.sessionId?.takeIf(String::isNotBlank)
        if (sessionId == null || !canSendAttachment(expectedBridge, expectedToken)) {
            bitmap.recycle()
            previewKey?.let { screenPreviews?.remove(it) }
            return
        }
        val request = AssistantScreenImportIpc.Request(UUID.randomUUID().toString(), sessionId)
        val preparation = screenPreparation.begin()
        previewKey?.let { screenPreviews?.beginScreenImport(request.requestId, it) }
        encodeAndDeliverAssistantScreen(
            bitmap, mainHandler,
            canDeliver = {
                preparation.isPending && canSendAttachment(expectedBridge, expectedToken) && current.value.sessionId == sessionId
            },
            deliver = { content, size ->
                command(AssistantScreenImportIpc.COMMAND) {
                    AssistantScreenImportIpc.writeRequest(this, request)
                    putParcelable("content", content)
                    putInt("size", size)
                    putString("filename", filename)
                }
            },
            onAdvisory = { showAdvisory(context.getString(it)) },
            onComplete = { delivered ->
                if (!delivered) screenPreviews?.finishScreenImport(request.requestId, draftId = null)
                preparation.close()
            },
        )
    }

    /**
     * 提交一段原始语音附件（字节流 + 真实时长 + 媒体类型）。
     *
     * [content] 必须是**可读端**（与 `screen` 相同：管道读端或文件描述符），主进程用
     * `AutoCloseInputStream` 读取恰好 [size] 字节。所有权随调用移交：无论命令是否送达，
     * 本方法都会关闭这个本地描述符；Binder 在 `send` 时已把描述符复制给主进程，
     * 关闭本地副本不会截断对方。
     *
     * 返回命令是否已送达。字节、时长与媒体类型的合法性由主进程校验：被拒绝时它会
     * 通过状态帧给出明确提示，本层不伪造"已发送"。
     */
    fun sendVoice(
        content: ParcelFileDescriptor,
        size: Int,
        durationMs: Long,
        mediaType: String,
    ): Boolean {
        val expectedBridge = bridge
        val expectedToken = token
        if (!canSendAttachment(expectedBridge, expectedToken)) {
            runCatching { content.close() }
            return false
        }
        return try {
            command(COMMAND_VOICE) {
                putParcelable("content", content)
                putInt("size", size)
                putLong("durationMs", durationMs)
                putString("mediaType", mediaType)
            }
        } finally {
            runCatching { content.close() }
        }
    }

    private fun clearScreenPreviews() {
        screenPreparation.clear()
        screenPreviews?.clear()
    }

    private fun markDisconnected(message: String) {
        receiverGeneration++
        clearScreenPreviews()
        pendingSend = null
        bridge = null
        token = null
        lastRevision = 0L
        // 连接已断：主进程侧的客户端随之消失，重新绑定后必须重发可见性。
        sentPresence = null
        // 保留上一帧的草稿与外观，只把连接轴置为不可用：界面据此显示明确引导。
        current.value = current.value.copy(
            bridgeAvailable = false,
            connected = false,
            sessionReady = false,
            account = null,
            sessionId = null,
            activeThread = null,
            timeline = emptyList(),
            timelineTruncated = false,
            turnFileChangesByGeneration = emptyMap(),
            canRetryTimeline = false,
            questionNavigationEpoch = null,
            agentQuestions = emptyList(),
            agentQuestionsTruncated = false,
            bridgeContentOmitted = false,
            bridgeComposerOmitted = false,
            draftReplayPending = localDraft != null || lastEchoedDraft != null,
            acceptedSendRequestId = null,
            notice = message,
        )
    }

    private fun canSendAttachment(expectedBridge: Messenger?, expectedToken: String?): Boolean =
        !disposed && current.value.canInteract && expectedBridge != null && bridge === expectedBridge &&
            expectedToken != null && token == expectedToken

    private fun command(name: String, fill: Bundle.() -> Unit = {}): Boolean {
        val body = Bundle().apply {
            putInt("version", ASSISTANT_BRIDGE_VERSION)
            putString("command", name)
            token?.let { putString("token", it) }
            fill()
        }
        // 协议字段封闭：白名单之外的键一律不发，避免把本地新字段误当成对端语义。
        // 主进程同样会整条丢弃带未知键的消息，两端保持同一份字段集合。
        if (!AssistantScreenImportIpc.allowsRequestKeys(name, body)) return false
        return runCatching {
            val target = bridge ?: error("BRIDGE_UNAVAILABLE")
            val message = Message.obtain().apply { data = body; replyTo = receiver }
            if (name == ASSISTANT_QUESTION_COMMAND && !AssistantStateFrames.fits(message)) {
                message.recycle()
                showAdvisory(context.getString(UiR.string.agent_question_bridge_payload_too_large))
                return false
            }
            target.send(message)
            true
        }.getOrElse { failure ->
            reportCommandFailure(name, failure)
            false
        }
    }

    private fun reportCommandFailure(name: String, failure: Throwable) {
        if (disposed) return
        if (failure !is TransactionTooLargeException) {
            markDisconnected(context.getString(UiR.string.assistant_connection_interrupted_reopen))
            return
        }
        val message = if (name == ASSISTANT_QUESTION_COMMAND) UiR.string.agent_question_bridge_payload_too_large
        else UiR.string.assistant_bridge_command_too_large
        showAdvisory(context.getString(message))
    }

    private companion object {
        const val BRIDGE_SERVICE =
            "com.openandroidintelligence.mobile.assistant.AssistantBridgeService"

        // 以下命令字面量是跨进程契约（v2），改名就会与主进程失配。
        const val COMMAND_CONNECT = "connect"
        const val COMMAND_SESSION_NEW = "session.new"
        const val COMMAND_PRESENCE = "presence"
        const val COMMAND_SEND = "send"
        const val COMMAND_CANCEL = "cancel"
        const val COMMAND_DRAFT = "draft"
        const val COMMAND_VOICE = "voice"
        const val COMMAND_ATTACHMENT_REMOVE = "attachment.remove"
        const val COMMAND_APPROVAL = "approval"
        const val COMMAND_RETRY = "retry"
        const val COMMAND_ATTACHMENT = "attachment"
        const val COMMAND_HANDOFF = "handoff"
        const val COMMAND_DISCONNECT = "disconnect"
    }
}

/** `retry` 命令的两种目标；与主进程的 `target` 字面量一致。 */
internal enum class AssistantRetryTarget(val wireValue: String) {
    /** 时间线读取失败：重新拉取当前对话。 */
    TIMELINE("timeline"),

    /** 未确认的发送：重试待确认的提交。 */
    SUBMISSION("submission"),
}
/** 草稿长度上限与主进程 `AssistantBridgeService` 的校验保持一致。 */
internal const val MAX_ASSISTANT_DRAFT_CHARS = 50_000
