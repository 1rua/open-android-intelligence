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
import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_COMMAND
import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_PAYLOAD_KEY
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
    val reading = AssistantReadingReporter(mainHandler, { desiredPresence != false }) { payload ->
        desiredPresence != false && command(ASSISTANT_READING_PROGRESS_COMMAND) { putString(ASSISTANT_READING_PROGRESS_PAYLOAD_KEY, payload) }
    }

    /** 草稿入队前通知宿主，避免桥接回显延迟导致误进全屏定格。 */
    var onDraftDispatched: ((String) -> Unit)? = null

    private var sentPresence: Boolean? = null

    private var lastRevision = 0L
    private val session = AssistantSessionProjection(current, ::clearPendingScreenImports, ::queueDraft)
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
        val scopeChanged = tokenChanged || parsed.sessionId != session.lastKnownSessionId
        if (scopeChanged || !parsed.sessionReady) screenPreparation.clear()
        screenPreviews?.syncFrame(body, parsed, current.value.activeThread, scopeChanged, desiredPresence != false)
        reading.published(parsed, scopeChanged)
        session.applySessionState(parsed, bridgeTokenChanged = tokenChanged)
    }

    private fun receiveScreenImport(body: Bundle): Boolean {
        val result = AssistantScreenImportIpc.readResult(body, token, session.lastKnownSessionId) ?: return false
        screenPreviews?.finishScreenImport(result.request.requestId, result.draftId)
        return true
    }

    private fun updateFrameToken(body: Bundle): Boolean {
        val newToken = body.getString("token") ?: return false
        if (newToken == token) return false
        token = newToken
        return true
    }

    private fun clearPendingScreenImports() {
        screenPreparation.clear()
        screenPreviews?.clearPendingScreenImports()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (disposed) return
            bridge = service?.let(::Messenger)
            if (bridge == null) {
                markDisconnected(context.getString(UiR.string.assistant_service_unavailable_open_app))
                return
            }
            // 重新绑定后状态序号和可见性都需重新确认。
            lastRevision = 0L
            token = null
            clearPendingScreenImports()
            reading.reset()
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
        bound = try {
            context.bindService(
                Intent().setClassName(context.packageName, BRIDGE_SERVICE),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        } catch (failure: SecurityException) {
            AssistantDiagnostics.handoff("bind", failure.javaClass.simpleName)
            false
        } catch (failure: IllegalArgumentException) {
            AssistantDiagnostics.handoff("bind", failure.javaClass.simpleName)
            false
        }
        if (!bound) {
            markDisconnected(context.getString(UiR.string.assistant_service_unavailable_open_app))
        }
    }

    /** 解除绑定并通知主进程释放这个客户端；调用后实例不可再用。 */
    fun dispose() {
        if (disposed) return
        reading.flush()
        reading.reset()
        command(COMMAND_DISCONNECT)
        disposed = true
        clearScreenPreviews()
        session.clearSessionEdits(forgetSession = true)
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
        reading.flush()
        val delivered = command(COMMAND_SESSION_NEW)
        if (delivered) { reading.reset(); session.clearSessionEdits() }
        return delivered
    }

    /** 声明窗口可见性。桥接未就绪时保存意图，供首帧后补发。 */
    fun setPresence(visible: Boolean): Boolean {
        if (!visible) reading.flush()
        desiredPresence = visible
        if (!visible) clearScreenPreviews()
        // 还没拿到 token 时只记住意图，由首帧补发。
        if (bridge == null || token == null) return false
        // 已确认同一可见状态，无需重复发。
        if (sentPresence == visible) return true
        return deliverPresence(visible)
    }

    /** 把最近一次声明的可见性真正发出去；返回命令是否已送达。 */
    private fun deliverPresence(visible: Boolean): Boolean {
        val delivered = command(COMMAND_PRESENCE) { putBoolean("visible", visible) }
        if (delivered) sentPresence = visible
        return delivered
    }

    /** 首帧后只补发尚未送达的可见性，避免重复发布。 */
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
        if (current.value.bridgeComposerOmitted || requestId.isBlank() || session.waitingForReceipt) return false
        val bounded = text.take(MAX_ASSISTANT_DRAFT_CHARS)
        session.stageDraft(bounded)
        if (screenPreparation.hasPending) {
            current.value = current.value.copy(draft = bounded)
            showAdvisory(context.getString(UiR.string.conv_composer_attachment_preparing))
            return false
        }
        session.beginSend(sessionId, requestId)
        val delivered = command(COMMAND_SEND) {
            putString("sendRequestId", requestId)
            putString("text", bounded)
        }
        if (!delivered) session.releasePendingSend()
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
        session.stageDraft(bounded, edited = true)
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

    /** 仅允许提交网关认识的审批意图。 */
    fun decideApproval(approvalId: String, choice: ApprovalChoice): Boolean {
        if (approvalId.isBlank() || choice == ApprovalChoice.UNKNOWN) return false
        return command(COMMAND_APPROVAL) {
            putString("approvalId", approvalId)
            putString("choice", choice.wireValue)
        }
    }

    /** 交接命令只携带请求代次，界面须等待同一代次的回执。 */
    fun requestHandoff(handoffId: String, deadlineElapsedRealtimeMs: Long? = null): Boolean {
        val state = current.value
        if (handoffId.isBlank() || !state.canHandoff || state.sessionId == null || token == null) return false
        reading.flush()
        return command(COMMAND_HANDOFF) {
            putString("handoffId", handoffId)
            deadlineElapsedRealtimeMs?.let { putLong("deadlineElapsedRealtimeMs", it) }
        }
    }

    fun cancelHandoff(handoffId: String): Boolean =
        command("handoff.cancel") { putString("handoffId", handoffId) }

    /** 只传 URI，空列表或超出附件上限时直接拒绝。 */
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
        session.setAdvisory(message)
    }

    fun showHandoffAdvisory(message: String) {
        if (disposed) return
        session.setAdvisory(message, handoff = true)
    }

    fun consumeAcceptedSend(requestId: String) {
        if (current.value.acceptedSendRequestId == requestId) {
            current.value = current.value.copy(acceptedSendRequestId = null)
        }
    }

    fun clearAdvisory() {
        if (disposed) return
        if (current.value.advisory == null) return
        session.setAdvisory(null)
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
        reading.reset()
        clearScreenPreviews()
        bridge = null
        token = null
        lastRevision = 0L
        // 连接已断：主进程侧的客户端随之消失，重新绑定后必须重发可见性。
        sentPresence = null
        session.disconnect(message)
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
