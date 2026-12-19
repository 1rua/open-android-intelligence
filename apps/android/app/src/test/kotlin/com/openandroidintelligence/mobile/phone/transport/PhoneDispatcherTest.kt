package com.openandroidintelligence.mobile.phone.transport

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.phone.PhoneFailure
import com.openandroidintelligence.mobile.phone.PhoneResult
import java.util.UUID
import kotlinx.coroutines.*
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

    @Test fun 已接受的手动任务在确认期间只允许查询本次任务且结束后释放连接() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val activity = PhoneRequestActivity({ false }) { released.complete(Unit) }
        PhoneRequestBook(app).use { book ->
            val dispatcher = PhoneDispatcher(this, "one", book, System::currentTimeMillis, { ensureActive() }, activity) {
                _, _, _, before, waiting ->
                waiting(true)
                gate.await()
                before()
                ok
            }
            assertEquals("awaiting_confirmation", dispatcher.handle(request()).state)
            assertTrue(activity.busy)
            assertTrue(dispatcher.isPendingQuery(request("request.status", id)))
            assertTrue(dispatcher.isPendingQuery(request("request.cancel", id)))
            assertFalse(dispatcher.isPendingQuery(request("request.status", UUID.randomUUID().toString())))
            assertFalse(dispatcher.isPendingQuery(request("ui.tap")))
            gate.complete(Unit)
            withTimeout(5_000) { released.await() }
            assertFalse(activity.busy)
            assertFalse(dispatcher.isPendingQuery(request("request.status", id)))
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
            assertEquals("REQUEST_NOT_FOUND", other.handle(request("request.status", id)).error)
        }
        assertEquals(1, actions)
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

    @Test fun 用户确认后查询能取回原结果且仍受内容权限限制() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var allowed = true
        PhoneRequestBook(app).use { book ->
            val service = dispatcher(book) { _, _, access, before, waiting ->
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
