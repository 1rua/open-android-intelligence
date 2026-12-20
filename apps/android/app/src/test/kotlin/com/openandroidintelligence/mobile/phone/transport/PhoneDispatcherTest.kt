package com.openandroidintelligence.mobile.phone.transport

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.phone.PhoneFailure
import com.openandroidintelligence.mobile.phone.PhoneResult
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneDispatcherTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val ok = PhoneResult(fields("ok" to true))
    private val id = UUID.randomUUID().toString()

    private fun request(method: String = "ui.tap", target: String? = null): PhoneRequest {
        val requestId = if (target == null) id else UUID.randomUUID().toString()
        val args = if (target == null) fields() else fields("targetRequestId" to target)
        return PhoneRequest(requestId, method, args, System.currentTimeMillis() + 90_000L)
    }

    private fun CoroutineScope.dispatcher(
        book: PhoneRequestBook, owner: String = "one", access: () -> Unit = { ensureActive() }, action: PhoneExecutor,
    ) = PhoneDispatcher(this, owner, book, System::currentTimeMillis, access, executor = action)

    @Test fun 新连接已取消的读取即使旧连接交回正文也只返回取消回执() = runBlocking {
        PhoneRequestBook(app).use { book ->
            val reading = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val previous = dispatcher(book) { _, _, _, _, _ ->
                reading.complete(Unit)
                finish.await()
                PhoneResult(fields("snapshotId" to "screen"), byteArrayOf(1, 2))
            }
            val current = dispatcher(book) { _, _, _, _, _ -> error("不得重做原读取") }
            val original = async { previous.handle(request("ui.capture_som")) }
            reading.await()
            val cancelled = current.handle(request("request.cancel", id))
            finish.complete(Unit)
            assertEquals("cancelled", cancelled.state)
            val reply = original.await()
            assertEquals(cancelled.state, reply.state)
            assertNull(reply.result)
            assertEquals(cancelled.state, previous.handle(request("request.status", id)).state)
            assertEquals(cancelled.state, current.handle(request("ui.capture_som")).state)
        }
    }

    @Test fun 取消进行中的读取时原调用和查询均收到取消回执() = runBlocking {
        PhoneRequestBook(app).use { book ->
            val reading = CompletableDeferred<Unit>()
            val service = dispatcher(book) { _, _, _, _, _ ->
                reading.complete(Unit)
                awaitCancellation()
            }
            val call = async { service.handle(request("sms.query")) }
            reading.await()
            val cancelled = service.handle(request("request.cancel", id))
            assertEquals("cancelled", cancelled.state)
            assertEquals(cancelled.state, call.await().state)
            assertEquals(cancelled.state, service.handle(request("request.status", id)).state)
        }
    }

    @Test fun 只在等待用户时报告确认且未提交的其他阶段均为执行中() = runTest {
        PhoneRequestBook(app).use { book ->
            val query = request("request.status", id)
            val ready = CompletableDeferred<Unit>()
            val show = CompletableDeferred<Unit>()
            val approve = CompletableDeferred<Unit>()
            val performing = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val service = backgroundScope.dispatcher(book) { _, _, _, _, waiting ->
                ready.complete(Unit)
                show.await()
                waiting(true)
                approve.await()
                waiting(false)
                performing.complete(Unit)
                finish.await()
                ok
            }
            val call = async { service.handle(request()) }
            ready.await()
            assertEquals("running", service.handle(query).state)
            show.complete(Unit)
            assertEquals("awaiting_confirmation", call.await().state)
            assertEquals("awaiting_confirmation", service.handle(query).state)
            approve.complete(Unit)
            performing.await()
            assertEquals("running", service.handle(query).state)
            finish.complete(Unit)
            yield()
            assertEquals("completed", service.handle(query).state)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun 已确认的截图到期后无需新请求即释放且回执仍可查询() = runTest {
        PhoneRequestBook(app).use { book ->
            val image = byteArrayOf(1, 2, 3)
            val instant = { testScheduler.currentTime }
            val service = PhoneDispatcher(backgroundScope, "one", book, instant, { ensureActive() }) { _, _, _, _, waiting ->
                waiting(true)
                waiting(false)
                PhoneResult(fields("snapshotId" to "screen"), image)
            }
            val capture = PhoneRequest(id, "ui.capture_som", fields(), 1_000)
            assertEquals("awaiting_confirmation", service.handle(capture).state)
            val query = request("request.status", id)
            val answer = service.handle(query)
            assertArrayEquals(byteArrayOf(1, 2, 3), answer.result?.image)
            advanceTimeBy(1_000)
            runCurrent()
            assertArrayEquals(byteArrayOf(0, 0, 0), image)
            assertArrayEquals(byteArrayOf(1, 2, 3), answer.result?.image)
            val receipt = service.handle(query)
            assertEquals("completed", receipt.state)
            assertNull(receipt.result)
        }
    }

    @Test fun 已接受的手动任务确认后释放连接且允许查回执但不能再次取消() = runTest {
        val gate = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val activity = PhoneRequestActivity({ false }) { released.complete(Unit) }
        PhoneRequestBook(app).use { book ->
            val dispatcher = PhoneDispatcher(backgroundScope, "one", book, System::currentTimeMillis, { ensureActive() }, activity) {
                _, _, _, before, waiting ->
                waiting(true)
                gate.await()
                before()
                ok
            }
            assertEquals("awaiting_confirmation", dispatcher.handle(request()).state)
            assertTrue(activity.busy)
            assertTrue(dispatcher.canContinue(request("request.status", id)))
            assertTrue(dispatcher.canContinue(request("request.cancel", id)))
            assertFalse(dispatcher.canContinue(request("request.status", UUID.randomUUID().toString())))
            assertFalse(dispatcher.canContinue(request("ui.tap")))
            gate.complete(Unit)
            withTimeout(5_000) { released.await() }
            assertFalse(activity.busy)
            assertTrue(dispatcher.canContinue(request("request.status", id)))
            assertFalse(dispatcher.canContinue(request("request.cancel", id)))
            assertEquals("completed", dispatcher.handle(request("request.status", id)).state)
        }
    }

    @Test fun 重启后只接受当前主体查询且不会重做已执行操作() = runBlocking {
        var actions = 0
        val execute = PhoneExecutor { _, _, _, before, _ ->
            before()
            actions++
            ok
        }
        PhoneRequestBook(app).use { book ->
            val first = dispatcher(book, action = execute).handle(request())
            assertEquals("completed", first.state)
            assertEquals(ok, first.result)
        }
        PhoneRequestBook(app).use { book ->
            val restored = dispatcher(book, action = execute)
            assertEquals("completed", restored.handle(request()).state)
            val query = restored.handle(request("request.status", id))
            assertEquals(id, query.target)
            assertEquals("completed", query.state)
            assertNull(query.result)
            val other = dispatcher(book, "two", action = execute)
            assertTrue(restored.canContinue(request("request.status", id)))
            assertFalse(other.canContinue(request("request.status", id)))
            assertEquals("REQUEST_NOT_FOUND", other.handle(request("request.status", id)).error)
        }
        assertEquals(1, actions)
    }

    @Test fun 已提交后同连接查询仍在执行且取消不撤回系统操作() = runTest {
        PhoneRequestBook(app).use { book ->
            val sent = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val service = backgroundScope.dispatcher(book) { _, _, _, before, waiting ->
                waiting(true)
                waiting(false)
                before()
                sent.complete(Unit)
                finish.await()
                ok
            }
            assertEquals("awaiting_confirmation", service.handle(request("sms.send")).state)
            sent.await()
            val query = request("request.status", id)
            assertEquals("running", service.handle(query).state)
            assertEquals("outcome_unknown", service.handle(request("request.cancel", id)).state)
            assertEquals("running", service.handle(query).state)
            finish.complete(Unit)
            yield()
            assertEquals("completed", service.handle(query).state)
        }
    }

    @Test fun 已提交写入后断线只允许查询未知状态() = runBlocking {
        val sent = CompletableDeferred<Unit>()
        val service = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
        PhoneRequestBook(app).use { book ->
            val first = service.dispatcher(book) { _, _, _, before, _ ->
                before()
                sent.complete(Unit)
                awaitCancellation()
            }
            val call = async { first.handle(request()) }
            sent.await()
            service.coroutineContext.job.cancelAndJoin()
            call.join()
            assertTrue(call.isCancelled)
        }
        PhoneRequestBook(app).use { book ->
            val restored = dispatcher(book) { _, _, _, _, _ -> error("不可重复执行") }
            assertEquals("outcome_unknown", restored.handle(request()).state)
            assertTrue(restored.canContinue(request("request.status", id)))
            assertEquals("outcome_unknown", restored.handle(request("request.cancel", id)).state)
        }
    }

    @Test fun 等待确认期间可取消且取消后不得再提交() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var sent = false
        PhoneRequestBook(app).use { book ->
            val service = dispatcher(book) { _, _, _, before, waiting ->
                waiting(true)
                gate.await()
                before()
                sent = true
                ok
            }
            assertEquals("awaiting_confirmation", service.handle(request()).state)
            assertEquals("awaiting_confirmation", service.handle(request("request.status", id)).state)
            assertEquals("cancelled", service.handle(request("request.cancel", id)).state)
            gate.complete(Unit)
            yield()
            assertEquals("cancelled", service.handle(request()).state)
            assertFalse(sent)
        }
    }

    @Test fun 用户确认后查询能取回原结果且仍受内容权限限制() = runTest {
        val gate = CompletableDeferred<Unit>()
        var allowed = true
        PhoneRequestBook(app).use { book ->
            val service = backgroundScope.dispatcher(book) { _, _, access, before, waiting ->
                waiting(true)
                gate.await()
                before()
                PhoneResult(fields("result" to true), requireContentAccess = { access(); check(allowed) })
            }
            assertEquals("awaiting_confirmation", service.handle(request()).state)
            gate.complete(Unit)
            yield()
            val reply = service.handle(request("request.status", id))
            assertEquals("completed", reply.state)
            val result = requireNotNull(reply.result)
            result.requireContentAccess()
            allowed = false
            assertThrows(IllegalStateException::class.java) { result.requireContentAccess() }
            val hidden = service.handle(request("request.status", id))
            assertEquals("completed", hidden.state)
            assertEquals(id, hidden.target)
            assertNull(hidden.result)
        }
        Unit
    }

    @Test fun 已写持久标记但系统明确未收到时保留拒绝和失败状态() = runBlocking {
        PhoneRequestBook(app).use { book ->
            val subscription = dispatcher(book) { _, _, _, before, _ ->
                before()
                throw PhoneFailure("SMS_SUBSCRIPTION_CHANGED", denied = true, notDispatched = true)
            }
            assertEquals("denied", subscription.handle(request("sms.send")).state)
            assertEquals("denied", subscription.handle(request("request.status", id)).state)
            val failed = dispatcher(book, "two") { _, _, _, before, _ ->
                before()
                throw PhoneFailure("SCREEN_STALE_REFERENCE", notDispatched = true)
            }
            assertEquals("failed", failed.handle(request()).state)
            assertEquals("failed", failed.handle(request("request.status", id)).state)
            val ambiguous = dispatcher(book, "three") { _, _, _, before, _ ->
                before()
                throw PhoneFailure("SYSTEM_PERMISSION_REVOKED", denied = true)
            }
            assertEquals("outcome_unknown", ambiguous.handle(request()).state)
        }
    }

    @Test fun 本机拒绝和系统明确失败保留各自结果() = runBlocking {
        PhoneRequestBook(app).use { book ->
            val denied = dispatcher(book) { _, _, _, _, _ -> throw PhoneFailure("LOCAL_READ_ONLY", denied = true) }
            assertEquals("denied", denied.handle(request()).state)
            val failed = dispatcher(book, "two") { _, _, _, before, _ ->
                before()
                PhoneResult(fields("sent" to false), failed = true)
            }
            val reply = failed.handle(request("sms.send"))
            assertEquals("failed", reply.state)
            assertEquals("SMS_SEND_FAILED", reply.error)
            assertNotNull(reply.result)
        }
    }
}
