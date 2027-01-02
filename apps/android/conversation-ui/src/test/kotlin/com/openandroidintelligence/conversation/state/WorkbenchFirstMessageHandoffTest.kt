package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.LocalSendAtom
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchFirstMessageHandoffTest : WorkbenchSendFixture() {
    @Test fun `切入已建会话后在首条发送记录写入前重开仍可直接编辑原问`() = runTest {
        val store = SnapshotStore()
        val first = open(RecordingRepository(), store)
        try {
            runCurrent()
            first.createThread()
            first.editDraft("准备交付的首问")
            requireNotNull(first.enqueueDraft())
            runCurrent()
        } finally { first.close() }
        val beforeSend = requireNotNull(store.firstBound)
        val repo = RecordingRepository()
        val restored = open(repo, SnapshotStore(beforeSend))
        try {
            runCurrent()
            assertEquals("conv_created", restored.state.value.activeThreadId)
            assertEquals("准备交付的首问", restored.state.value.draft)
            restored.editDraft("编辑后手动发送")
            requireNotNull(restored.enqueueDraft())
            runCurrent()
            assertEquals(0, repo.creates)
            assertEquals("编辑后手动发送", repo.sent.single().text)
        } finally { restored.close() }
    }

    private fun TestScope.open(repo: RecordingRepository, store: SnapshotStore) = WorkbenchController(
        workbenchTestScope(), repo, catalogRepository(), ::testScopeIdentity,
        persistence = store, persistenceDispatcher = UnconfinedTestDispatcher(testScheduler),
        lazyDraftCreation = true, supportsConversationManagement = true, restoreLastThread = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    /** 固定在已保存会话号且还没有任何发送记录的时间点，重建时只读取这份快照。 */
    private class SnapshotStore(private var saved: WorkbenchCheckpoint? = null) : WorkbenchPersistence {
        var firstBound: WorkbenchCheckpoint? = null
        private var rows = emptyList<LocalSendAtom>()

        override fun load() = saved
        override fun save(checkpoint: WorkbenchCheckpoint) {
            if (checkpoint.threadId != null && rows.isEmpty() && firstBound == null) firstBound = checkpoint
            saved = checkpoint
        }
        override fun loadSendAtoms(conversationId: String) = rows
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) { rows = atoms }
    }
}
