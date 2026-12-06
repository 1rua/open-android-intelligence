package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import kotlinx.coroutines.CompletableDeferred

/** 在发送记录已保存、请求尚未交给宿主的持久化边界暂停。 */
internal class VoiceDispatchPersistence : AwaitableWorkbenchPersistence {
    private var checkpoint: WorkbenchCheckpoint? = null
    private val sendAtoms = mutableMapOf<String, List<LocalSendAtom>>()
    val waiting = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    var waitToDispatch: () -> Boolean = { false }

    override fun load() = checkpoint
    override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
    override fun loadSendAtoms(conversationId: String) = sendAtoms[conversationId].orEmpty()
    override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) { sendAtoms[conversationId] = atoms.toList() }
    override suspend fun loadTimeline(conversationId: String) = TimelinePage(emptyList(), null)
    override suspend fun loadKnownMediaMessages() = emptyList<TimelineMessage>()
    override suspend fun saveCheckpoint(checkpoint: WorkbenchCheckpoint) = save(checkpoint)
    override suspend fun saveSendAtomsDurably(conversationId: String, atoms: List<LocalSendAtom>) = saveSendAtoms(conversationId, atoms)
    override suspend fun closeStore() = Unit
    override suspend fun flush() {
        if (waitToDispatch()) {
            waiting.complete(Unit)
            resume.await()
        }
    }
}
