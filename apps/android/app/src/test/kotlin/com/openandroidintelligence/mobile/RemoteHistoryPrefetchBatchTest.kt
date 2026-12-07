package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.ports.ConversationSummary
import java.io.IOException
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

    @Test fun 一个会话的镜像写入失败后仍为后续会话保留配额() = runTest {
        val directory = Directory(mapOf("a" to listOf(row("disk-failure", NOW), row("second", NOW))))
        val source = object : RemoteHistoryPrefetchBatch.Source by directory {
            override suspend fun cache(workspaceId: String, summary: ConversationSummary) {
                if (summary.id.value == "disk-failure") throw IOException("MIRROR_COMMIT_FAILED")
                directory.cache(workspaceId, summary)
            }
        }
        val intervals = mutableListOf<Long>()
        RemoteHistoryPrefetchBatch(now = { NOW }, wait = { intervals += it }).run(source, null, { true }, {})
        assertEquals(listOf("a" to "second"), directory.writes)
        assertEquals(listOf(3_000L), intervals)
    }

    @Test fun 包装后的历史错误不影响下一工作区() = runTest {
        val directory = Directory(mapOf("a" to listOf(row("broken", NOW)), "b" to listOf(row("healthy", NOW))))
        val source = object : RemoteHistoryPrefetchBatch.Source by directory {
            override suspend fun cache(workspaceId: String, summary: ConversationSummary) {
                if (summary.id.value == "broken") throw ConversationHistoryFailureException(
                    ConversationFailure(ConversationFailureOrigin.REMOTE, "REMOTE_ACP_HISTORY_FAILED"))
                directory.cache(workspaceId, summary)
            }
        }
        RemoteHistoryPrefetchBatch(now = { NOW }, wait = {}).run(source, null, { true }, {})
        assertEquals(listOf("b" to "healthy"), directory.writes)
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
