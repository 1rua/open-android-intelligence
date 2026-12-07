package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import kotlin.test.assertFailsWith
import org.junit.Test

class RemoteHistoryWindowTest {
    @Test fun `最近完整轮就绪后旧页等待下拉且允许末尾追加`() = runTest {
        val current = turn(10, 2)
        val previous = turn(4, 1)
        var reads = 0
        withCodexRepository({ request ->
            reads++
            when (request.number("beforeSeq")) {
                null -> response(current, 13, true)
                11L -> response(previous + current.first(), 17, false)
                else -> error("未预期的旧页边界")
            }
        }) { repository ->
            val recent = repository.readRecentHistory(localId)
            assertEquals(1, reads)
            assertEquals(listOf("user-2", "answer-2"), recent.messages.map { it.id })
            assertEquals("user-2", recent.recentTurnStartId)
            assertTrue(recent.hasRecentHistory)
            assertFalse(recent.hasCompleteHistory)
            val older = repository.readOlderHistory(localId, requireNotNull(recent.nextCursor))
            assertEquals(listOf("user-1", "answer-1"), older.messages.map { it.id })
            assertEquals(2, reads)
        }
    }

    @Test fun `当前轮进行中补拉上一轮并保留同页候选`() = runTest {
        val newest = turn(12, 3).take(3)
        val preceding = turn(8, 2)
        withCodexRepository({ request ->
            if (request.number("beforeSeq") == null) response(newest, 14, true, active = "turn-3")
            else response(preceding + newest.first(), 14, true, active = "turn-3")
        }) { repository ->
            val page = repository.readRecentHistory(localId)
            assertEquals("user-2", page.recentTurnStartId)
            assertEquals(listOf("user-2", "answer-2", "user-3", "answer-3"), page.messages.map { it.id })
            assertNotNull(page.nextCursor)
        }
    }

    @Test fun `首批只有提问和思考时补拉最近完整问答`() = runTest {
        val latest = turn(12, 3).take(2) + event(14, "assistant/message", obj("turn" to 3,
            "message" to obj("id" to "thought-3", "role" to "assistant", "source" to obj("kind" to "model"),
                "content" to listOf(obj("type" to "reasoning", "text" to "Working")))))
        val previous = turn(8, 2)
        val reads = mutableListOf<Long?>()
        withCodexRepository({ request ->
            val before = request.number("beforeSeq").also { reads += it }
            if (before == null) response(latest, 14, true)
            else response(previous + latest.first(), 14, false)
        }) { repository ->
            val page = repository.readRecentHistory(localId)
            assertEquals(listOf(null, 13L), reads)
            assertEquals("user-2", page.recentTurnStartId)
            assertTrue(page.messages.map { it.id }.containsAll(listOf("user-2", "answer-2", "user-3")))
        }
    }

    @Test fun `同一页的相邻完整轮次成为首屏补足候选`() = runTest {
        val records = turn(4, 1) + turn(8, 2)
        withCodexRepository({ response(records, 11, false) }) { repository ->
            val page = repository.readRecentHistory(localId)
            assertEquals("user-2", page.recentTurnStartId)
            assertEquals(listOf("user-1"), page.earlierTurnStartIds)
            assertTrue(page.hasCompleteHistory)
        }
    }

    @Test fun `边界不匹配时旧页失败且不视为已读到底`() = runTest {
        val current = turn(10, 2)
        withCodexRepository({ request ->
            if (request.number("beforeSeq") == null) response(current, 13, true)
            else response(turn(4, 1) + turn(10, 9).first(), 17, false)
        }) { repository ->
            val page = repository.readRecentHistory(localId)
            val failure = assertFailsWith<RemoteSessionException> {
                repository.readOlderHistory(localId, requireNotNull(page.nextCursor))
            }
            assertEquals("CURSOR_EXPIRED", failure.code)
            assertEquals(listOf("user-2", "answer-2"), page.messages.map { it.id })
        }
    }

    @Test fun `超长最新轮最多读取三页并保留续拉`() = runTest {
        val replies = (10..16).map { seq ->
            event(seq, "assistant/message", obj("turn" to 2, "message" to message(2, "answer-$seq", "model")))
        }
        var reads = 0
        withCodexRepository({ request ->
            reads++
            val before = request.number("beforeSeq")?.toInt() ?: 17
            response(replies.take(before - 10).takeLast(2), 16, true)
        }) { repository ->
            val page = repository.readRecentHistory(localId)
            assertEquals(3, reads)
            assertNotNull(page.nextCursor)
            assertTrue(page.messages.isNotEmpty())
            assertFalse(page.hasCompleteHistory)
        }
    }

    @Test fun `游标过期后下一次下拉重新核验同一个边界`() = runTest {
        val current = turn(10, 2)
        val previous = turn(4, 1)
        val requests = mutableListOf<Long?>()
        val channel = CodexHistoryChannel { request ->
            val through = request.number("throughSeq")
            requests.add(through)
            when (through) {
                null -> response(current, if (requests.size == 1) 13 else 17, true)
                13L -> throw RemoteRpcException("CURSOR_EXPIRED")
                17L -> response(previous + current.first(), 17, false)
                else -> error("未预期的历史版本")
            }
        }
        withCodexRepository(channel) { repository ->
            val cursor = requireNotNull(repository.readRecentHistory(localId).nextCursor)
            assertFailsWith<RemoteRpcException> { repository.readOlderHistory(localId, cursor) }
            assertEquals(listOf("user-1", "answer-1"), repository.readOlderHistory(localId, cursor).messages.map { it.id })
            assertEquals(listOf(null, 13L, null, 17L), requests)
        }
    }

    private fun turn(seq: Int, turn: Int) = listOf(
        event(seq, "turn/start", obj("turn" to turn, "nativeTurnId" to "turn-$turn")),
        event(seq + 1, "user/message", message(turn, "user", "user")),
        event(seq + 2, "assistant/message", obj("turn" to turn, "message" to message(turn, "answer", "model"))),
        event(seq + 3, "turn/end", obj("turn" to turn, "reason" to obj("kind" to "completed"))),
    )

    private fun message(turn: Int, prefix: String, source: String) = obj(
        "id" to "$prefix-$turn", "turn" to turn, "role" to if (source == "user") "user" else "assistant",
        "source" to obj("kind" to source),
        "content" to listOf(obj("type" to "text", "text" to "$prefix $turn", "source" to obj("kind" to source))),
    )

    private fun event(seq: Int, type: String, data: JsonValue) =
        obj("type" to "event", "event" to obj("seq" to seq, "type" to type, "time" to seq, "data" to data))

    private fun response(records: List<JsonValue>, revision: Int, more: Boolean, active: String? = null) = obj(
        "cursor" to revision, "nextTurn" to 3, "hasMore" to more, "activeTurnId" to active, "records" to records,
        "header" to obj("id" to "codex:$CODEX_HISTORY_TEST_THREAD", "version" to 1, "createdAt" to 0),
    )

    private val localId = RemoteLocalIds.encode(CODEX_HISTORY_TEST_THREAD)
}
