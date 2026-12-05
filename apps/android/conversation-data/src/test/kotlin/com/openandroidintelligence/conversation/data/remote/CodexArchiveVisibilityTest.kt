package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexArchiveVisibilityTest {
    @Test fun `已读到的镜像撤回在消息移出首页后仍保护通知对账`() = runTest {
        assertNotReintroduced(CodexArchiveEvidence(retractions = mapOf("old" to 100L)))
    }

    @Test fun `曾经无法核验的镜像行移出首页后仍不会出现在通知快照`() = runTest {
        assertNotReintroduced(CodexArchiveEvidence(unavailableRows = setOf("old")))
    }

    private suspend fun TestScope.assertNotReintroduced(learned: CodexArchiveEvidence) {
        val local = RemoteLocalIds.encode(CODEX_HISTORY_TEST_THREAD)
        var evidence = CodexArchiveEvidence()
        val records = listOf(archiveRow(0, "old"), archiveRow(1, "current"), archiveRow(2, "new"))
        var revisionOnHost = 1
        val channel = CodexHistoryChannel { _ ->
            obj("header" to obj("id" to "codex:$CODEX_HISTORY_TEST_THREAD"), "cursor" to revisionOnHost,
                "hasMore" to (revisionOnHost > 1), "records" to records.subList(revisionOnHost - 1, revisionOnHost + 1))
        }
        val revision = AtomicLong()
        withCodexRepository(channel, allocateRevision = revision::incrementAndGet, readCodexArchiveEvidence = { _, candidates ->
            if ("old" in candidates) evidence else CodexArchiveEvidence()
        }) { repository ->
            assertEquals(listOf("old", "current"), repository.timeline(local, PageRequest()).messages.map { it.id })
            evidence = learned
            assertEquals(listOf("current"), repository.fetchReconciliationSnapshot(local).messages.map { it.id })
            revisionOnHost = 2
            assertEquals(listOf("current", "new"), repository.fetchReconciliationSnapshot(local).messages.map { it.id })
        }
    }

    private fun archiveRow(seq: Int, id: String) = obj("type" to "event", "event" to obj(
        "type" to "assistant/message", "seq" to seq, "time" to seq, "surfaceOp" to "append",
        "data" to obj("message" to obj("id" to id, "role" to "assistant",
            "source" to obj("kind" to "model", "provider" to "codex"),
            "content" to listOf(obj("type" to "text", "text" to "归档回答")))),
    ))
}
