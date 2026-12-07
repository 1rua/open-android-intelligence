package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.ConversationSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteHistoryPrefetchBatchTest {
    @Test fun 按七天边界过滤并按工作区隔离同名会话() = runTest {
        val source = Directory(mapOf(
            "workspace-a" to listOf(row("boundary", NOW - WEEK), row("expired", NOW - WEEK - 1), row("unknown", 0), row("future", NOW + 1)),
            "workspace-b" to listOf(row("boundary", NOW - WEEK), row("new", NOW)),
        ))
        source.cached += "workspace-a" to "boundary"
        val intervals = mutableListOf<Long>()
        val batch = RemoteHistoryPrefetchBatch(now = { NOW }, wait = { intervals += it })

        batch.run(source, null, { true }, {})

        assertEquals(listOf("workspace-b" to "boundary", "workspace-b" to "new"), source.writes)
        assertEquals(listOf(3_000L), intervals)
    }

    @Test fun 每批最多读取四个会话并从上次位置继续() = runTest {
        val source = Directory(mapOf("a" to (1..6).map { row("session-$it", NOW) }, "z" to listOf(row("last", NOW))))
        val waits = mutableListOf<Long>()
        val batch = RemoteHistoryPrefetchBatch(now = { NOW }, wait = { waits += it })
        var position: RemotePrefetchPosition? = null

        batch.run(source, position, { true }) { position = it }
        assertEquals((1..4).map { "a" to "session-$it" }, source.writes)
        assertEquals(listOf(3_000L, 3_000L, 3_000L), waits)
        assertEquals(RemotePrefetchPosition("a", afterSessionId = "session-4"), position)

        batch.run(source, position, { true }) { position = it }
        assertEquals(listOf("a" to "session-5", "a" to "session-6", "z" to "last"), source.writes.drop(4))
        assertNull(position)
    }

    @Test fun 节流期间换代会停止旧批次并保留已完成写入() = runTest {
        val source = Directory(mapOf("a" to listOf(row("first", NOW), row("second", NOW))))
        var current = true
        val batch = RemoteHistoryPrefetchBatch(now = { NOW }, wait = { current = false })

        val result = runCatching { batch.run(source, null, { current }, {}) }

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(listOf("a" to "first"), source.writes)
    }

    private class Directory(private val rows: Map<String, List<ConversationSummary>>) : RemoteHistoryPrefetchBatch.Source {
        val cached = mutableSetOf<Pair<String, String>>()
        val writes = mutableListOf<Pair<String, String>>()

        override suspend fun workspaceIds() = rows.keys.toList()
        override suspend fun list(workspaceId: String, cursor: String?) = RemotePrefetchPage(rows.getValue(workspaceId), null)
        override suspend fun isCurrent(workspaceId: String, summary: ConversationSummary) = workspaceId to summary.id.value in cached
        override suspend fun cache(workspaceId: String, summary: ConversationSummary) {
            val key = workspaceId to summary.id.value
            writes += key
            cached += key
        }
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val WEEK = 7 * 24 * 60 * 60_000L
        fun row(id: String, updatedAt: Long) = ConversationSummary(ConversationId(id), "标题", updatedAt)
    }
}
