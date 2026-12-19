package com.openandroidintelligence.mobile.phone.transport

import android.database.sqlite.SQLiteException
import android.util.Log
import com.openandroidintelligence.mobile.phone.PhoneFailure
import com.openandroidintelligence.mobile.phone.PhoneResult
import com.openandroidintelligence.mobile.runWorkspaceOperation
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface PhoneExecutor {
    suspend fun run(request: PhoneRequest, owner: String, requireCurrent: () -> Unit,
        beforeEffect: () -> Unit, awaiting: (Boolean) -> Unit): PhoneResult
}

/** 每条真实连接只有一个调度器。断线取消旧确认，副作用回执通过持久记录跨连接查询。 */
internal class PhoneDispatcher(
    private val scope: CoroutineScope,
    private val owner: String,
    private val book: PhoneRequestBook,
    private val clock: () -> Long,
    private val requireCurrent: () -> Unit,
    private val activity: PhoneRequestActivity? = null,
    private val executor: PhoneExecutor,
) {
    private class Pending(val expires: Long) {
        val firstReply = CompletableDeferred<PhoneReply>()
        @Volatile var answer: PhoneReply? = null
        @Volatile var dispatched = false
        lateinit var task: Job
    }

    private val pending = ConcurrentHashMap<String, Pending>()

    fun isPendingQuery(request: PhoneRequest): Boolean {
        val target = request.targetRequestId ?: return false
        return pending[book.key(owner, target)]?.task?.isActive == true
    }

    suspend fun handle(request: PhoneRequest): PhoneReply {
        requireCurrent()
        pending.entries.removeIf { it.value.expires <= clock() && it.value.task.isCompleted }
        request.targetRequestId?.let { return query(it, cancel = request.operation == "request.cancel") }
        val key = book.key(owner, request.id)
        val previous = book.start(key)
        if (previous != null) return receipt(key, previous)
        val item = Pending(request.expires)
        item.task = scope.launch(start = CoroutineStart.LAZY) { execute(key, request, item) }
        activity?.track(item.task)
        item.task.invokeOnCompletion { cause ->
            if (cause != null) item.firstReply.completeExceptionally(cause)
        }
        pending[key] = item
        item.task.start()
        return item.firstReply.await()
    }

    private fun query(target: String, cancel: Boolean): PhoneReply {
        val key = book.key(owner, target)
        val state = if (cancel) {
            book.cancel(key).also { if (it == "cancelled") pending.remove(key)?.task?.cancel() }
        } else book.status(key)
        val reply = receipt(key, state)
        val authorized = runWorkspaceOperation(onFailure = { failure ->
            Log.i(PHONE_LOG, "PHONE_CONTENT_WITHHELD " + failure.javaClass.simpleName)
            PhoneReply(reply.state, error = reply.error)
        }) {
            reply.result?.requireContentAccess?.invoke()
            reply
        }
        requireCurrent()
        return authorized.forTarget(target)
    }

    private fun receipt(key: String, state: String?): PhoneReply {
        val item = pending[key]
        if (state == "cancelled") return PhoneReply(state)
        item?.answer?.let { return it }
        return when (state) {
            null -> PhoneReply("failed", error = "REQUEST_NOT_FOUND")
            "pending" -> if (item != null) PhoneReply("awaiting_confirmation") else PhoneReply("cancelled")
            "outcome_unknown" -> PhoneReply(state, error = "ALREADY_DISPATCHED")
            else -> PhoneReply(state)
        }
    }

    private suspend fun execute(key: String, request: PhoneRequest, item: Pending) {
        val task = currentCoroutineContext().job
        val checkAccess = {
            if (!task.isCompleted) task.ensureActive()
            requireCurrent()
            check(clock() < request.expires) { "PHONE_REQUEST_EXPIRED" }
        }
        try {
            val response = withTimeoutOrNull(request.expires - clock()) {
                executeAction(request, item, checkAccess) {
                    checkAccess()
                    book.beforeEffect(key)
                    item.dispatched = true
                    checkAccess()
                }
            } ?: failed(item, "REQUEST_EXPIRED")
            book.complete(key, response.state)
            item.answer = response
            if (item.firstReply.complete(response)) pending.remove(key, item)
        } catch (cancelled: CancellationException) {
            pending.remove(key, item)
            throw cancelled
        } catch (failure: SQLiteException) {
            Log.w(PHONE_LOG, "PHONE_RECEIPT_UNAVAILABLE " + failure.javaClass.simpleName)
            pending.remove(key, item)
            item.firstReply.complete(failed(item, "RECEIPT_UNAVAILABLE"))
        }
    }

    private suspend fun executeAction(
        request: PhoneRequest, item: Pending, checkAccess: () -> Unit, beforeEffect: () -> Unit,
    ): PhoneReply = runWorkspaceOperation(onFailure = { failure -> classifyFailure(item, failure) }) {
        checkAccess()
        val result = executor.run(request, owner, checkAccess, beforeEffect) { waiting ->
            if (waiting) item.firstReply.complete(PhoneReply("awaiting_confirmation"))
        }
        when {
            result.outcomeUnknown -> PhoneReply("outcome_unknown", result)
            result.failed -> PhoneReply("failed", result, "SMS_SEND_FAILED")
            else -> PhoneReply("completed", result)
        }
    }

    private fun classifyFailure(item: Pending, failure: Throwable) = when (failure) {
        is PhoneFailure -> phoneFailure(item, failure)
        is SecurityException -> failed(item, "ACCESS_REVOKED")
        is IllegalArgumentException -> failed(item, "INVALID_ARGUMENT")
        is SQLiteException -> failed(item, "RECEIPT_UNAVAILABLE")
        else -> failed(item, "ACTION_UNAVAILABLE")
    }

    private fun phoneFailure(item: Pending, failure: PhoneFailure): PhoneReply {
        val state = when {
            item.dispatched && !failure.notDispatched -> "outcome_unknown"
            failure.denied -> "denied"
            else -> "failed"
        }
        return PhoneReply(state, error = failure.code)
    }

    private fun failed(item: Pending, code: String) =
        PhoneReply(if (item.dispatched) "outcome_unknown" else "failed", error = code)
}
