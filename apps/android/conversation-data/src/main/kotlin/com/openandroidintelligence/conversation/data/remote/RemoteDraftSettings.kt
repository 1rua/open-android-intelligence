package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationCreationDispatch
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.DraftCreationCheckpoint
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 草稿的选择只随本次创建的真实会话移动。失败后重试复用该会话和未确认项。 */
class RemoteDraftSettings(private val storage: Storage? = null) {
    data class Selection(
        val model: RemoteModelSelection?, val permission: String?, val legacyAcpPreset: Boolean = false,
        val preparedSession: RemoteSessionRow? = null,
        val preparedOutcomeUnknown: Boolean = false,
    ) {
        val complete get() = model == null && permission == null
        val needsStorage get() = !complete || preparedSession != null || preparedOutcomeUnknown
        internal fun withoutPermission() = Selection(model, null)
    }

    interface Storage {
        suspend fun load(): Map<String, Selection>
        suspend fun save(records: Map<String, Selection>)
    }

    private class Pending(var selection: Selection) {
        val lock = Mutex()
        // 已从磁盘恢复的未知结果没有本进程中的请求，不能由另一页的新预建回执解除。
        var waitingFor: DraftCreationRequest? = null
    }

    private val journal = Mutex()
    private val pending = mutableMapOf<String, Pending>()
    // 宿主已确认但本机尚未完成绑定的会话，随工作区和登录身份一起退役。
    private data class Receipt(val row: RemoteSessionRow, val choice: Selection)
    private val receipts = ConcurrentHashMap<String, Receipt>()
    private val creating = ConcurrentHashMap.newKeySet<String>()
    // 点击只移交内存快照。工作台保存提交前或实际创建前，先在原有写入锁下保存预选。
    private val captured = mutableMapOf<String, DraftSelection>()
    private var loaded = storage == null

    /** 首次提交或改选时才读取加密记录。创建草稿页和切换工作区不做同步读写。 */
    private suspend fun loadLocked() {
        if (!loaded) {
            storage?.let { records ->
                accessStorage { records.load() }.forEach { (key, choice) -> pending[key] = Pending(choice) }
            }
            loaded = true
        }
    }

    private suspend fun lookup(id: String, requireBound: Boolean = false): Pending? = journal.withLock {
        loadLocked()
        // 目录可能先展示会话。等锁或读盘期间回执也可能刚到，需在读出记录时一并核对。
        if (requireBound && receipts.values.any { !it.choice.complete && RemoteLocalIds.encode(it.row.id) == id }) {
            throw RemoteSessionException("LOCAL_SAVE_FAILED")
        }
        pending[id]
    }

    private suspend fun commit(id: String, entry: Pending, next: Selection, creation: String? = null) = journal.withLock {
        commitLocked(id, entry, next, creation)
    }

    private suspend fun commitLocked(id: String, entry: Pending, next: Selection, creation: String? = null) {
        // 工作台此时尚未保存会话号。预建回执只保留会话身份，改选和应用权限均以会话记录为准。
        val anchor = creation?.let { pending[it]?.selection?.preparedSession }?.let { Selection(null, null, preparedSession = it) }
        // 只在提交本地快照时互斥，等待一个会话的远端确认不阻塞其他会话。
        if (storage != null) {
            val snapshot = pending.mapValues { it.value.selection }.toMutableMap()
            if (creation != null) snapshot.replaceOrRemove(creation, anchor)
            if (next.needsStorage) snapshot[id] = next else snapshot.remove(id)
            accessStorage { storage.save(snapshot) }
        }
        entry.selection = next
        if (!next.preparedOutcomeUnknown) entry.waitingFor = null
        if (creation != null) pending.replaceOrRemove(creation, anchor?.let(::Pending))
        if (next.needsStorage) pending[id] = entry else pending.remove(id)
    }

    private fun <T : Any> MutableMap<String, T>.replaceOrRemove(id: String, next: T?) {
        if (next == null) remove(id) else put(id, next)
    }

    // 手动改选和自动首发共用同一种可展示的本地错误，不能因记录不可读而继续按默认权限发送。
    private suspend fun <T> accessStorage(action: suspend () -> T): T =
        remoteOperation { action() }.getOrElse { cause ->
            throw RemoteSessionException("LOCAL_SAVE_FAILED").apply { initCause(cause) }
        }

    private suspend fun bind(id: String, choice: DraftSelection, creation: String? = null) {
        val next = if (creation == null) choice.settings
        else choice.settings.copy(preparedSession = null, preparedOutcomeUnknown = false)
        if (!choice.settings.needsStorage || (creation != null && next.complete)) return
        val entry = lookup(id) ?: Pending(next)
        entry.lock.withLock { commit(id, entry, next, creation) }
    }

    internal fun capture(metadata: WorkspaceMetadata, clientId: String): DraftCreationCheckpoint? = synchronized(captured) {
        val key = "creation:$clientId"
        val current = metadata.takeDraft(clientId, requireOwner = receipts.containsKey(key)) ?: return@synchronized null
        // 空槽可能只是此前已移交选择，不能把同一创建号的限制抹掉。
        if (current.hasChoice || current.preparation != null || key !in captured) {
            captured[key] = current.copy(creationId = clientId)
        }
        val saved = captured[key]
        if (storage == null || saved == null || !saved.requiresCheckpoint()) return@synchronized null
        val request = saved.preparation?.session?.takeUnless { it.isCompleted }
        DraftCreationCheckpoint(
            persistSelection = { saveCaptured(key, saved.preparation) },
            awaitReceipt = if (request == null) null else suspend { request.join() },
        )
    }

    private fun DraftSelection.requiresCheckpoint() = settings.needsStorage || preparation != null

    /** 校验附件期间也能重启。先写原创建号，不消费点击快照，不让后续页面的预选混入。 */
    private suspend fun saveCaptured(key: String, source: PreparedDraft?) = try {
        // 先保存待核实结果，等工作台写好原稿后再等待回执。网络等待期间不持有写锁。
        val prepared = if (source != null && !source.session.isCompleted) {
            Result.failure(unconfirmedDraftCreation())
        } else source?.awaitSession()
        journal.withLock { saveCapturedLocked(key, source, prepared) }
    } catch (failure: RemoteSessionException) {
        // 工作台按磁盘异常重试同一帧。只在保存入口还原真实的读写故障。
        throw (failure.cause as? java.io.IOException ?: failure)
    }

    private suspend fun saveCapturedLocked(key: String, source: PreparedDraft?, prepared: Result<RemoteSessionRow>?) {
        loadLocked()
        // 若创建已经接管并保存了设置，迟到的工作台快照不能重新写回旧记录。
        val clicked = snapshot(key)?.takeIf { it.preparation === source } ?: return
        val prior = pending[key]
        if (prior?.selection?.preparedOutcomeUnknown == true && prior.waitingFor !== source?.creation) return
        val choice = creationChoice(key.removePrefix("creation:"), clicked, null, prior?.selection)
        val next = choice.settings.withPreparedOutcome(prepared)
        if (next == prior?.selection || (!next.needsStorage && prior == null)) return
        val entry = prior ?: Pending(next)
        commitLocked(key, entry, next)
        entry.waitingFor = source?.creation?.takeIf { next.preparedOutcomeUnknown }
    }

    internal fun snapshot(key: String) = synchronized(captured) { captured[key] }

    /** 旧记录只补充本次创建结果；离页恢复不能用其他草稿的选择覆盖已有快照。 */
    internal suspend fun retain(key: String, choice: DraftSelection) {
        val prior = lookup(key)?.selection
        val unknown = choice.settings.preparedOutcomeUnknown
        if (prior != null && (!unknown || prior.preparedOutcomeUnknown)) return
        val original = synchronized(captured) {
            val saved = captured[key] ?: choice.copy(creationId = key.removePrefix("creation:"))
            val next = if (unknown) saved.copy(settings = (prior ?: saved.settings).copy(preparedOutcomeUnknown = true)) else saved
            next.also { captured[key] = it }
        }
        bind(key, original)
        synchronized(captured) { captured.remove(key, original) }
    }

    private suspend fun savedCreation(key: String, source: PreparedDraft?, receipt: Receipt?) = journal.withLock {
        // 直接发送有机会先于异步保存任务接管点击快照。
        if (source != null && !source.session.isCompleted) {
            saveCapturedLocked(key, source, Result.failure(unconfirmedDraftCreation()))
        } else loadLocked()
        val entry = pending[key]
        (entry?.selection ?: receipt?.choice) to entry?.waitingFor
    }

    /** 首次点击的快照独占这次发送。失败后同页重发可逐项改选，离页重试只读创建号。 */
    internal suspend fun forCreation(key: String, reserved: DraftSelection?): DraftSelection {
        val id = key.removePrefix("creation:")
        val receipt = receipts[key]
        val clicked = snapshot(key)
        val (prior, waitingFor) = savedCreation(key, clicked?.preparation, receipt)
        // 宿主已确认会话后，未标明创建号的预选属于下一份草稿。
        val current = reserved?.takeIf { it.creationId == id || (it.creationId == null && receipt == null) }
        if (clicked == null && prior == null && current?.preparation == null) return current ?: DraftSelection()
        // 直接首发可能比附件的异步检查点先接管快照。接管时也须把已知创建结果落盘。
        val selected = creationChoice(id, clicked, current, prior)
        val choice = if (prior?.preparedOutcomeUnknown == true && waitingFor !== selected.preparation?.creation) {
            selected.copy(preparation = null)
        } else selected.completePreparation()
        transferCreationSnapshot(key, choice, prior, clicked)
        return choice
    }

    private suspend fun transferCreationSnapshot(key: String, choice: DraftSelection, prior: Selection?, clicked: DraftSelection?) {
        val next = choice.settings
        if (!next.needsStorage && prior?.preparedOutcomeUnknown == true) {
            // 宿主明确拒绝会解除临时标记，即使草稿没有额外预选也要清掉旧记录。
            commit(key, Pending(next), next)
            synchronized(captured) { captured.remove(key, clicked) }
        } else if (next.needsStorage && next != prior) {
            // 先替换内存记录，落盘失败后重试也不能用旧权限放行。
            val saving = choice.copy(creationId = key.removePrefix("creation:"))
            synchronized(captured) { captured[key] = saving }
            bind(key, choice)
            synchronized(captured) { captured.remove(key, saving) }
        } else if (clicked != null) {
            synchronized(captured) { captured.remove(key, clicked) }
        }
    }

    private fun creationChoice(
        id: String, clicked: DraftSelection?, current: DraftSelection?, prior: Selection?,
    ): DraftSelection {
        // 点击后另行输入的预选属于下一份草稿。原页失败回填的选择携带本次创建号。
        val active = current?.takeIf { it.hasChoice && (clicked == null || it.creationId == id) }
        // 只改模型时沿用原权限和它的来源。手选新权限才替换整项授权。
        val choices = listOfNotNull(active?.settings, clicked?.settings, prior)
        val permission = choices.firstOrNull { it.permission != null } ?: Selection(null, null)
        return DraftSelection(
            settings = permission.copy(
                model = choices.firstNotNullOfOrNull { it.model },
                preparedSession = prior?.preparedSession,
                preparedOutcomeUnknown = choices.any { it.preparedOutcomeUnknown },
            ),
            creationId = if (active != null) active.creationId else id,
            preparation = (clicked ?: current)?.preparation,
        )
    }

    /** 同号的常规创建与离页重试互斥，不阻塞其他草稿。 */
    internal suspend fun <T> withCreation(key: String, action: suspend () -> T): T {
        check(creating.add(key)) { "REMOTE_CREATION_IN_PROGRESS" }
        try {
            return action()
        } finally {
            creating.remove(key)
        }
    }

    /** 同一创建号重试只补本地写入。新会话预选和旧记录清理共用一次持久化。 */
    internal suspend fun createAndBind(
        repo: RemoteConversationRepository, key: String, choice: DraftSelection, onCreated: () -> Unit = {},
    ): Conversation {
        val recovered = receipts[key]?.row
        val confirmed = recovered ?: choice.settings.preparedSession
        if (confirmed == null && choice.settings.preparedOutcomeUnknown) throw unconfirmedDraftCreation()
        val prepared = confirmed ?: choice.preparation?.awaitSession()?.getOrThrow()
        // 加密草稿中的预建回执可跨进程恢复，复用时不会再次经过新建入口。
        if (confirmed != null) (repo.carrier as? AcpSessionCarrier)?.restoreOpenDraft(confirmed.id)
        val conversation = runCatching {
            repo.createNativeConversation(prepared, fresh = recovered == null) { row ->
                receipts[key] = Receipt(row, choice.settings)
                onCreated()
            }
        }.onFailure { failure ->
            // 原生创建不接收本机创建号。只读草稿首发丢失回执后，同号重试也无法在电脑上去重。
            if (prepared == null && !receipts.containsKey(key) && !failure.creationRejected()) {
                retainCreation(key, choice.copy(settings = choice.settings.copy(preparedOutcomeUnknown = true)), failure)
            }
        }.getOrThrow()
        // 先接住仅在创建时下发的命令公告，预选落盘并复核连接后才向调用者交付。
        bind(conversation.id.value, choice, creation = key)
        currentCoroutineContext().ensureActive()
        repo.current()
        synchronized(captured) { captured.remove(key) }
        receipts.remove(key)
        return conversation
    }

    internal suspend fun <T> change(id: String, update: (Selection, T) -> Selection, operation: suspend () -> T): T {
        val entry = lookup(id, requireBound = true) ?: return operation()
        return entry.lock.withLock {
            val result = operation()
            // 创建后立即手动改选时，以最新的确认结果为准。
            commit(id, entry, update(entry.selection, result))
            result
        }
    }

    internal suspend fun hasPermission(id: String, preset: String): Boolean {
        val entry = lookup(id, requireBound = true) ?: return false
        return entry.lock.withLock { entry.selection.permission == preset }
    }

    /** 仅撤销失败提示对应的原预选。会话切换、重试和改选可能发生在等待写入锁期间。 */
    internal suspend fun discardPermission(id: String, preset: String, ownsConversation: () -> Boolean): Boolean {
        val entry = lookup(id, requireBound = true) ?: return false
        return entry.lock.withLock {
            journal.withLock discard@{
                if (pending[id] !== entry || entry.selection.permission != preset || !ownsConversation()) {
                    return@discard false
                }
                commitLocked(id, entry, entry.selection.withoutPermission())
                true
            }
        }
    }

    // 工作台在交付正文前已持久保存发送记录和真实会话号，此时才消费预建回执。
    private suspend fun releasePrepared(id: String) = journal.withLock {
        val key = pending.entries.singleOrNull { (_, row) ->
            row.selection.preparedSession?.id?.let(RemoteLocalIds::encode) == id
        }?.key ?: return@withLock
        val empty = Selection(null, null)
        commitLocked(key, Pending(empty), empty)
    }

    internal suspend fun applyBeforePrompt(repo: RemoteConversationRepository, id: String, turn: PendingTurn) {
        remoteOperation {
            try {
                val entry = lookup(id, requireBound = true)
                releasePrepared(id)
                if (entry == null) return
                entry.lock.withLock { applySelection(repo, id, entry, turn) }
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw RemoteSessionException("RPC_TIMEOUT").apply { initCause(timeout) }
            }
        }.getOrElse { cause ->
            // 预选写入失败时正文一定尚未发出，保留原始错误供界面展示。
            val detail = cause.conversationFailure() ?: RemoteSessionException("LOCAL_SAVE_FAILED").conversationFailure()
            throw RemoteSessionException("REMOTE_SUBMISSION_NOT_SENT", detail, RemoteDeliveryOutcome.NOT_SENT)
                .apply { initCause(cause) }
        }
    }

    private suspend fun applySelection(repo: RemoteConversationRepository, id: String, entry: Pending, turn: PendingTurn) {
        // 旧宿主预设没有原生模式授权。用户撤销或改选前，模型、权限和正文均保持待确认。
        if (entry.selection.legacyAcpPreset) throw unavailableDraftPermission(requireNotNull(entry.selection.permission))
        entry.selection.model?.let { requested ->
            val confirmed = repo.writeDraftSetting(id, turn) { repo.selectModelInternal(id, requested) }
            if (confirmed.key != requested.key || requested.effortId != null && confirmed.effortId != requested.effortId) {
                throw RemoteSessionException("REMOTE_MODEL_NOT_CONFIRMED")
            }
            // Codex 仅校验模型，直至首个 turn/start 得到受理回执才算写入。
            if (repo.carrier !is CodexSessionCarrier) commit(id, entry, entry.selection.copy(model = null))
            repo.onDraftApplied(id, confirmed, null)
        }
        entry.selection.permission?.let { requested ->
            val confirmed = repo.writeDraftSetting(id, turn) { repo.confirmDraftPermission(id, requested) }
            commit(id, entry, entry.selection.withoutPermission())
            repo.onDraftApplied(id, null, confirmed)
        }
    }

    internal suspend fun confirmCodexTurn(id: String, sentModel: RemoteModelSelection?) {
        val entry = lookup(id) ?: return
        entry.lock.withLock {
            // 旧轮次受理前又改选时，旧回执不能消费下一次选择。
            if (sentModel == null || entry.selection.model != sentModel) return@withLock
            // 已有宿主受理凭据后，本地清理错误不能改判为发送失败。
            remoteOperation { commit(id, entry, entry.selection.copy(model = null)) }.onFailure {
                GatewayLog.w("RemoteDraftSettings", "stage=confirm kind=" + it.javaClass.simpleName)
            }
        }
    }
}

/** 准备会挂起等加载或前一个模型回执，传输认领时仍需复核同一提交和轮次。 */
private suspend fun <T> RemoteConversationRepository.writeDraftSetting(id: String, turn: PendingTurn, write: suspend () -> T): T {
    val target = projection(id)
    val turns = pending[id] ?: throw unsentPromptError(QUEUE_DISPATCH_DEFERRED)
    fun valid() = isCurrent() && !turn.cancelledBeforeDispatch &&
        synchronized(turns) { turns[turn.submission.key] === turn } && turn.ownsQueuedDispatch(target)
    currentCoroutineContext().ensureActive()
    if (!synchronized(target) { valid() }) throw unsentPromptError(QUEUE_DISPATCH_DEFERRED)
    return withContext(RemoteRpcSendGuard(target) { valid() }) { write() }
}

const val DRAFT_PERMISSION_UNAVAILABLE_CODE = "REMOTE_DRAFT_PERMISSION_UNAVAILABLE"

suspend fun RemoteConversationRepository.hasFailedDraftPermission(id: String, preset: String): Boolean =
    isCurrent() && draftSettings.hasPermission(id, preset)

suspend fun RemoteConversationRepository.discardFailedDraftPermission(
    id: String, preset: String, ownsConversation: () -> Boolean,
): Boolean = draftSettings.discardPermission(id, preset) { isCurrent() && ownsConversation() }

private suspend fun RemoteConversationRepository.confirmDraftPermission(id: String, preset: String): SessionPermissionState =
    try {
        confirmPermission(id, preset, draft = true)
    } catch (failure: RemoteSessionException) {
        if (failure.code !in setOf("REMOTE_INVALID_PERMISSION_PRESET", "PERMISSION_PRESETS_UNSUPPORTED")) throw failure
        throw unavailableDraftPermission(preset).apply { initCause(failure) }
    }

// 本地标记连同原预选写入未送达回执，重开后仍能辨认可撤销项。
private fun unavailableDraftPermission(preset: String): RemoteSessionException {
    val detail = ConversationFailure(ConversationFailureOrigin.LOCAL, DRAFT_PERMISSION_UNAVAILABLE_CODE, details = preset)
    return RemoteSessionException(DRAFT_PERMISSION_UNAVAILABLE_CODE, detail, RemoteDeliveryOutcome.NOT_SENT)
}

private suspend fun RemoteConversationRepository.confirmPermission(
    id: String, preset: String, draft: Boolean = false,
): SessionPermissionState {
    current()
    val confirmed = try {
        carrier.selectPermissionPreset(RemoteLocalIds.decode(id), preset)
    } catch (failure: RemotePermissionNotConfirmed) {
        rememberPermissionReadback(id, failure.readback)
        throw failure
    }
    rememberPermissionReadback(id, confirmed)
    // 只有载体已明确报告没有目录时才将旧预选标为不可用。其他确认失败仍可原样重试。
    if (draft && !confirmed.supported && confirmed.error == null) throw RemoteSessionException("PERMISSION_PRESETS_UNSUPPORTED")
    if (!confirmed.supported || confirmed.currentPreset != preset || confirmed.error != null) {
        throw RemotePermissionNotConfirmed(confirmed)
    }
    return confirmed
}

/** 回读与实时快照共享相同的权限基线，后续只推模式时不会重新带回旧目录。 */
private fun RemoteConversationRepository.rememberPermissionReadback(id: String, permission: SessionPermissionState) {
    current()
    metadata.rememberPermission(permission)
    if (carrier !is HarnessSessionCarrier) return
    val target = projections[id] ?: return
    synchronized(target) { target.quickControl.harnessReadback(permission) }
}

suspend fun RemoteConversationRepository.selectPermissionPreset(id: String, preset: String): SessionPermissionState =
    draftSettings.change(id, { choice, _ -> choice.withoutPermission() }) { confirmPermission(id, preset) }

/** 离页重试只读取原创建号。成功绑定到真实会话后才消费，超时或取消仍可按原号恢复。 */
internal suspend fun RemoteConversationRepository.createFromSavedSelection(clientConversationId: String): Conversation {
    current()
    val key = "creation:$clientConversationId"
    return draftSettings.withCreation(key) {
        draftSettings.createAndBind(this, key, draftSettings.forCreation(key, null))
    }
}

/** 首发一开始就冻结本页预选。工作台换页后由新代次独立接收编辑。 */
fun RemoteConversationRepository.reserveDraftCreation(
    onSelectionChanged: () -> Unit = {}, stillOwnsDraft: (() -> Boolean)? = null,
): ConversationCreationDispatch {
    val reserved = metadata.reserve()
    onSelectionChanged()
    return object : ConversationCreationDispatch {
        override suspend fun createConversation(
            scope: ConversationScope, clientConversationId: String, beforeDispatch: suspend () -> Unit,
        ): Conversation {
            val key = "creation:$clientConversationId"
            var dispatched = false
            var created = false
            // 读盘或保存可能先于 forCreation 返回而失败，清理时也要认准原稿。
            var choice = draftSettings.snapshot(key) ?: reserved
            return runCatching {
                current()
                draftSettings.withCreation(key) {
                    choice = draftSettings.forCreation(key, reserved)
                    beforeDispatch()
                    dispatched = true
                    draftSettings.createAndBind(this@reserveDraftCreation, key, choice) { created = true }
                }
            }.onFailure { failure ->
                val unknown = dispatched && !created && !failure.creationRejected()
                val owned = stillOwnsDraft?.invoke() ?: !unknown
                val independent = choice.preserves(reserved)
                // 用本次实际生效的快照恢复原页。新页面或点击之后另选的内容仍归用户。
                val restore = when {
                    independent -> reserved
                    !owned -> null
                    // 只回填已由原页捕获的选择。普通创建不能把已消费权限留给下一次创建。
                    created -> choice.takeIf { it.creationId == clientConversationId }
                    // 写入失败可能发生在 forCreation 返回之前，保留待保存记录的创建号供再次改选。
                    !dispatched -> draftSettings.snapshot(key) ?: choice
                    unknown -> choice.copy(creationId = clientConversationId, preparation = null)
                    else -> choice.copy(creationId = reserved.creationId, preparation = null)
                }
                val released = metadata.finish(reserved, restore)
                if (released && owned) onSelectionChanged()
                // 即使宿主明确拒绝，离页原稿也只能从创建号找回限制，不能按默认权限重试。
                if (!created && !unknown && (!owned || !released)) draftSettings.retainCreation(key, choice, failure)
            }.onSuccess {
                metadata.finish(reserved, reserved.takeIf { choice.preserves(it) })
            }.getOrThrow()
        }
    }
}

/** 请求已派发后即使离页取消也要保存原限制，写入故障不能覆盖取消信号。 */
private suspend fun RemoteDraftSettings.retainCreation(key: String, choice: DraftSelection, failure: Throwable) {
    try {
        withContext(NonCancellable) { retain(key, choice) }
    } catch (saveFailure: RemoteSessionException) {
        if (failure !is CancellationException) throw saveFailure
        failure.addSuppressed(saveFailure)
    }
}
