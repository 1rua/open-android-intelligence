package com.openandroidintelligence.mobile.assistant

import android.app.Service
import android.content.Intent
import android.os.*
import android.util.Log
import com.openandroidintelligence.assistant.AssistantScreenImportIpc
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.assistant.ASSISTANT_QUESTION_COMMAND
import com.openandroidintelligence.conversation.assistant.ASSISTANT_QUESTION_PAYLOAD_KEY
import com.openandroidintelligence.conversation.assistant.AssistantQuestionCommand
import com.openandroidintelligence.conversation.assistant.decodeQuestionCommand
import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_COMMAND
import com.openandroidintelligence.conversation.assistant.ASSISTANT_READING_PROGRESS_PAYLOAD_KEY
import com.openandroidintelligence.conversation.assistant.decodeReadingProgressCommand
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.RemoteRuntime
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import java.io.IOException
import java.util.UUID
import com.openandroidintelligence.mobile.assistant.AssistantBridgeClientState as Client

/** 同 UID、未导出的助手桥接。状态帧只传当前会话投影和有界缩略图。 */
class AssistantBridgeService : Service() {
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @androidx.annotation.VisibleForTesting internal var runtimeForTest: RemoteRuntime? = null
    private val runtime get() = runtimeForTest ?: (application as OpenAndroidIntelligenceApplication).remoteRuntime

    private val clients = linkedMapOf<IBinder, Client>()

    private val handler: Handler = Handler(Looper.getMainLooper()) { message ->
        if (message.sendingUid != android.os.Process.myUid()) return@Handler true
        val reply = message.replyTo ?: return@Handler true
        val b = message.data
        // 协议字段封闭：未知字段整条丢弃，不能把新字段误当成旧语义执行。
        val command = b.getString("command") ?: return@Handler true
        if (b.getInt("version") != ASSISTANT_BRIDGE_VERSION ||
            !AssistantScreenImportIpc.allowsRequestKeys(command, b)) return@Handler true
        if (command == "connect") {
            if (clients.size >= MAX_CLIENTS && !clients.containsKey(reply.binder)) return@Handler true
            val account = runtime.accountRuntime.account.value
            val client = Client(reply, UUID.randomUUID().toString(), AssistantClientScope(account?.accountId), account)
            clients.put(reply.binder, client)?.let(::releaseClient)
            try {
                reply.binder.linkToDeath({
                    handler.post {
                        if (clients.remove(reply.binder, client)) releaseClient(client)
                    }
                }, 0)
            } catch (failure: RemoteException) {
                Log.w("AssistantBridge", "ASSISTANT_CLIENT_UNAVAILABLE:" + failure.javaClass.simpleName)
            }
            openSession(client, UUID.randomUUID().toString())
            publish(client)
            return@Handler true
        }
        val client = clients[reply.binder] ?: return@Handler true
        // 工作区变更与消息投递可能交错，先轮换凭据再验证排队中的旧命令。
        if (rotateIdentityIfNeeded(client)) publish(client)
        if (!assistantCommandAllowed(b.getString("token"), client.token)) return@Handler true
        when (command) {
            "disconnect" -> {
                clients.remove(reply.binder)
                releaseClient(client)
                return@Handler true
            }
            "session.new" -> {
                cancelCurrentHandoff(client)
                val created = openSession(client, UUID.randomUUID().toString())
                publish(client, if (created == null) getString(UiR.string.assistant_bridge_create_failed) else null)
            }
            "presence" -> {
                val visible = b.getBoolean("visible")
                val returning = visible && !client.visible
                client.visible = visible
                updatePresence(client)
                publish(client, refreshReading = returning)
            }
            "handoff" -> runHandoff(client, b)
            "handoff.cancel" -> {
                if (b.getString("handoffId") == client.handoffId) {
                    cancelCurrentHandoff(client)
                    client.handoffJob?.cancel()
                    client.handoffJob = null
                    client.handoff = null
                    client.handoffId = null
                    publish(client)
                }
            }
            "send" -> send(client, b)
            ASSISTANT_READING_PROGRESS_COMMAND -> recordReadingProgress(client, b)
            else -> {
                val controller = controllerFor(client) ?: run {
                    publish(client, getString(UiR.string.assistant_bridge_not_connected_hint))
                    return@Handler true
                }
                publish(client, handleCommand(client, controller, command, b))
            }
        }
        true
    }

    private fun send(client: Client, body: Bundle) {
        AssistantDraftSend(
            context = this, jobs = jobs, client = client,
            access = runtime::assistantAccess,
            controllerFor = { controllerFor(client, it) },
            publish = { publish(client, it) },
        ).enqueue(body, ATTACHMENT_READ_TIMEOUT_MILLIS)
    }

    /** 执行一条控制命令；返回需要提示给用户的错误文案，成功时为 null。 */
    private fun handleCommand(client: Client, controller: WorkbenchController, command: String, b: Bundle): String? {
        return try {
            dispatchCommand(client, controller, command, b)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            commandFailure(failure)
        } catch (failure: IllegalArgumentException) {
            commandFailure(failure)
        } catch (failure: IOException) {
            commandFailure(failure)
        } catch (failure: BadParcelableException) {
            commandFailure(failure)
        } catch (failure: SecurityException) {
            commandFailure(failure)
        }
    }

    private fun commandFailure(failure: Exception): String {
        Log.w("AssistantBridge", "ASSISTANT_COMMAND_FAILED:" + failure.javaClass.simpleName)
        return getString(UiR.string.assistant_bridge_command_failed)
    }

    private fun dispatchCommand(client: Client, controller: WorkbenchController, command: String, b: Bundle) {
        when (command) {
            "draft" -> {
                val text = b.getString("text") ?: ""
                require(text.length <= MAX_DRAFT_CHARS) { "DRAFT_TOO_LARGE" }
                controller.editDraft(text)
            }
            "cancel" -> controller.stopGeneration()
            ASSISTANT_QUESTION_COMMAND -> answerQuestion(client, controller, b)
            "approval" -> decideApproval(controller, b)
            "retry" -> retry(controller, b)
            else -> attachmentCommand(client, controller, command, b)
        }
    }

    private fun answerQuestion(client: Client, controller: WorkbenchController, b: Bundle) {
        val request = b.getString(ASSISTANT_QUESTION_PAYLOAD_KEY)?.let(::decodeQuestionCommand)
        if (request != null && runtime.assistantAccess().connected &&
            assistantQuestionActionAllowed(request, client.sessionToken, controller.state.value)
        ) {
            controller.submitQuestionAction(request.conversationId, request.navigationEpoch, request.questionId, request.action)
        }
    }

    private fun recordReadingProgress(client: Client, body: Bundle) {
        if (!client.visible) return
        val controller = controllerFor(client) ?: return
        val request = body.getString(ASSISTANT_READING_PROGRESS_PAYLOAD_KEY)?.let(::decodeReadingProgressCommand) ?: return
        client.reading.record(client.sessionToken, controller, request)
    }

    private fun decideApproval(controller: WorkbenchController, b: Bundle) {
        val approvalId = b.getString("approvalId") ?: error("APPROVAL_ID_REQUIRED")
        val choice = ApprovalChoice.of(b.getString("choice"))
        require(choice != ApprovalChoice.UNKNOWN) { "APPROVAL_CHOICE_INVALID" }
        controller.decideApproval(approvalId, choice)
    }

    // 时间线读取失败与未确认发送失败是两类不同的重试，必须由调用方明示。
    private fun retry(controller: WorkbenchController, b: Bundle) {
        when (b.getString("target")) {
            "timeline" -> controller.retryTimeline()
            "submission" -> controller.retryPendingSubmissions()
            else -> error("RETRY_TARGET_INVALID")
        }
    }

    private fun attachmentCommand(client: Client, controller: WorkbenchController, command: String, b: Bundle) {
        val current = { clients[client.reply.binder] === client && controllerFor(client) === controller }
        val report: (String?) -> Unit = { publish(client, it) }
        fun streams() = AssistantStreamAttachments(this, jobs, handler, client, controller, current, report)
        when (command) {
            "attachment.remove" -> {
                val draftId = b.getString("draftId") ?: error("DRAFT_ID_REQUIRED")
                client.advanceAttachmentIntent(controller)
                controller.removeAttachment(draftId)
                client.removeComposerPreview(draftId)
            }
            AssistantScreenImportIpc.COMMAND -> streams().readScreenAttachment(b)
            "voice" -> streams().readVoiceAttachment(b, getString(UiR.string.assistant_bridge_voice_unreadable),
                getString(UiR.string.assistant_bridge_voice_draft))
            "attachment" -> AssistantPickedAttachments(applicationContext, jobs, client, controller, current, report).enqueue(b)
            else -> error("IPC_COMMAND_UNSUPPORTED")
        }
    }

    /** 重发沿用已有请求代次，独立协程负责等待附件并准备交接。 */
    private fun runHandoff(client: Client, body: Bundle) {
        val handoffId = body.getString("handoffId")?.takeIf(String::isNotBlank) ?: return
        if (client.handoffId == handoffId) {
            publish(client)
            return
        }
        if (client.handoffJob?.isActive == true) return
        val access = runtime.assistantAccess()
        val token = client.sessionToken
        val sender = controllerFor(client, access)
        if (sender == null || token == null) {
            rejectHandoffBeforePreparation(client, handoffId, AssistantHandoffReasons.workbenchNotReady(this))
            return
        }
        if (!access.connected) {
            rejectHandoffBeforePreparation(client, handoffId, AssistantHandoffReasons.notConnected(this))
            return
        }
        if (activeHandoff != null) {
            rejectHandoffBeforePreparation(client, handoffId, AssistantHandoffReasons.workbenchNotReady(this))
            return
        }
        val maximum = SystemClock.elapsedRealtime() + ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS
        val deadline = body.getLong("deadlineElapsedRealtimeMs", maximum).coerceAtMost(maximum)
        startHandoffPreparation(client, AssistantHandoffKey(token, handoffId), sender, deadline)
    }

    private fun startHandoffPreparation(client: Client, key: AssistantHandoffKey, sender: WorkbenchController, deadline: Long) {
        client.handoff = null
        client.handoffId = key.handoffId
        val attempt = client to key.handoffId
        activeHandoff = attempt
        client.handoffJob = jobs.launch(start = CoroutineStart.LAZY) {
            fun current(): Boolean = clients[client.reply.binder] === client &&
                assistantHandoffMatches(client.sessionToken, client.handoffId, key.sessionToken, key.handoffId) &&
                controllerFor(client) === sender
            try {
                val result = runtime.prepareAssistantHandoff(key, deadline, ::current)
                // 完成通知可能先于准备结果到达，不能把终态退回准备态。
                if (current() && client.handoff !is AssistantHandoffResult.Accepted &&
                    client.handoff !is AssistantHandoffResult.Rejected) {
                    client.handoff = result
                    publish(client)
                }
            } finally {
                if (activeHandoff === attempt) activeHandoff = null
            }
        }
        client.handoffJob?.start()
    }

    private fun rejectHandoffBeforePreparation(client: Client, handoffId: String, reason: String) {
        val rejection = AssistantHandoffResult.Rejected(reason)
        client.handoff = rejection
        client.handoffId = handoffId
        // 本地结算即成立，状态帧仍按工作区身份决定能否投影回执。
        if (client.shouldLogEarlyRejection(handoffId)) RuntimeDiagnostics.from(this)?.handoff(rejection)
        publish(client)
    }

    private var activeHandoff: Pair<Client, String>? = null

    /**
     * 打开一条新会话。
     *
     * 会话身份先登记、再尝试取控制器：工作区可能晚于 connect 建立（正在连接、Agent
     * 尚未发现）。此时保留 sessionToken，`onCreate` 的版本观察者会在工作区就绪后
     * 接回同一会话，而不是把界面永久停在未连接。
     */
    private fun openSession(client: Client, sessionToken: String): WorkbenchController? {
        releaseSession(client)
        client.identity = null
        client.sessionToken = sessionToken
        bindSession(client)
        return client.controller
    }

    private fun cancelCurrentHandoff(client: Client) {
        val session = client.sessionToken ?: return
        val handoff = client.handoffId ?: return
        runtime.cancelAssistantHandoff(AssistantHandoffKey(session, handoff))
    }

    /** 仅已验证的新身份触发轮换；旧指令与旧会话同时失效。 */
    private fun rotateIdentityIfNeeded(client: Client): Boolean {
        val identity = runtime.assistantAccess().identity
        if (assistantIdentityAction(client.identity, identity) != AssistantIdentityAction.ROTATE) return false
        cancelCurrentHandoff(client)
        val oldToken = client.token
        releaseSession(client)
        runtime.releaseAssistantClient(oldToken)
        client.token = UUID.randomUUID().toString()
        client.identity = null
        client.account = identity?.account
        client.sessionToken = UUID.randomUUID().toString()
        bindSession(client)
        return true
    }

    private fun bindSession(client: Client) {
        if (rotateIdentityIfNeeded(client)) return
        val token = client.sessionToken ?: return
        val access = runtime.assistantAccess()
        val identity = access.identity?.takeIf { client.identity == null || client.identity == it }
        val current = if (identity != null) {
            client.account = identity.account
            client.identity = identity
            client.scope.bind(identity.account.accountId)
            runtime.reattachAssistantSession(token) ?:
                if (access.connected) runtime.createAssistantSessionController(token, identity) else null
        } else null
        observeController(client, current)
        if (current != null && access.connected && client.sendNotice in setOf(
                AssistantHandoffReasons.notConnected(this), AssistantHandoffReasons.workbenchNotReady(this),
            )
        ) client.sendNotice = null
        updatePresence(client)
    }

    private fun observeController(client: Client, current: WorkbenchController?) {
        if (current === client.controller) return
        client.reading.reset()
        client.observer?.cancel()
        client.controller = current
        client.observer = current?.let { controller ->
            jobs.launch {
                controller.state.collect { if (client.controller === controller) publish(client) }
            }
        }
    }

    private fun controllerFor(client: Client, access: RemoteRuntime.AssistantAccess = runtime.assistantAccess()): WorkbenchController? {
        val identity = access.identity ?: return null
        if (identity != client.identity || !client.scope.canShare(identity.account.accountId)) return null
        val token = client.sessionToken ?: return null
        return client.controller?.takeIf { runtime.reattachAssistantSession(token) === it }
    }

    private fun updatePresence(client: Client) {
        // 已鉴权的窗口可先唤醒连接，只有已挂接的会话才能抑制对应通知。
        val attached = client.sessionToken?.takeIf { client.visible && controllerFor(client) != null }
        runtime.setAssistantPresence(client.token, attached, client.visible)
    }

    private fun releaseSession(client: Client) {
        client.reading.reset()
        client.observer?.cancel()
        client.observer = null
        client.handoffJob?.cancel()
        client.handoffJob = null
        if (activeHandoff?.first === client) activeHandoff = null
        client.resetHandoff()
        client.pendingAttachmentSend?.cancel()
        client.pendingAttachmentSend = null
        client.clearAttachmentImportResult()
        client.sendReceipt = null
        client.sendNotice = null
        client.sessionToken?.let(runtime::releaseAssistantSession)
        client.sessionToken = null
        client.controller = null
        client.protectedReplyId = null
        client.protectedThreadId = null
        client.clearComposerPreviews()
    }

    /**
     * 客户端离开：交给运行时按在途状态延迟关闭会话。
     *
     * 界面关闭不取消已被 Gateway 接受的提交；运行时在工作区里等终态到达后再释放。
     */
    private fun releaseClient(client: Client) {
        releaseSession(client)
        client.visible = false
        runtime.releaseAssistantClient(client.token)
    }

    /**
     * 发布 v2 状态帧。
     *
     * 只含当前活动会话的时间线和权威轮次补丁；时间线经过线上预算，条数被丢弃时
     * `timelineTruncated=true`，单条正文截断由该条自己的 `textTruncated` 标记。
     */
    private fun publish(client: Client, error: String? = null, refreshReading: Boolean = false) {
        val access = runtime.assistantAccess()
        val controller = controllerFor(client, access)
        val state = controller?.state?.value
        val retired = client.identity?.let { it != access.identity } == true
        val entries = visibleTimeline(client, state)
        val appearance = (application as OpenAndroidIntelligenceApplication).appearancePreferences.settings.value
        val reading = client.reading.project(client.sessionToken, controller, state, jobs, refreshReading, client.visible) { publish(client) }
        val dto = buildAssistantState(runtime, appearance, client, state, controller != null, retired, access.connected && !retired, error)
            .copy(reading = reading)
        sendAssistantStateFrame(
            client.token, dto, entries, client.protectedReplyId, client.reply::send,
            workbenchState = state, attachmentSlotAvailable = controller?.let { it.availableAttachmentSlots > 0 },
            includePreviews = client.visible, composerPreview = client::composerPreview,
        ) {
            if (clients.remove(client.reply.binder, client)) releaseClient(client)
        }
    }

    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onCreate() {
        super.onCreate()
        runtime.restoreSessionIfAvailable()
        jobs.launch {
            runtime.assistantHandoffCompletions.collect { (key, result) ->
                clients.values.toList().forEach { client ->
                    if (assistantHandoffMatches(client.sessionToken, client.handoffId, key.sessionToken, key.handoffId) &&
                        (result is AssistantHandoffResult.Accepted || result is AssistantHandoffResult.Rejected)) {
                        client.handoff = result
                        publish(client)
                    }
                }
            }
        }
        // 设置变化也主动发布，不能等下一条网络内容才同步助理开关。
        jobs.launch {
            (application as OpenAndroidIntelligenceApplication).appearancePreferences.settings.collect {
                clients.values.toList().forEach { client -> publish(client) }
            }
        }
        jobs.launch {
            combine(
                runtime.assistantWorkspaceVersion,
                runtime.agentConnection,
                runtime.workspaceContext,
                runtime.accountRuntime.account,
                runtime.accountRuntime.state,
            ) { _, _, _, _, _ -> Unit }.collect {
                clients.values.toList().forEach { client ->
                    bindSession(client)
                    publish(client)
                }
            }
        }
    }

    override fun onDestroy() {
        clients.values.toList().forEach(::releaseClient)
        clients.clear()
        jobs.cancel()
        super.onDestroy()
    }

    private companion object {
        const val MAX_CLIENTS = 4
    }
}

/** 助理会话 token 与控制器活动线程必须同时匹配。 */
internal fun assistantQuestionActionAllowed(
    request: AssistantQuestionCommand,
    sessionId: String?,
    state: WorkbenchUiState,
): Boolean = state.isOnline && request.matches(sessionId, state.activeThreadId, state.timelineRequestEpoch)
