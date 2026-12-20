package com.openandroidintelligence.mobile.phone.transport

import android.database.sqlite.SQLiteException
import android.util.Log
import com.openandroidintelligence.mobile.phone.PhoneFailure
import com.openandroidintelligence.mobile.phone.PhoneResult
import com.openandroidintelligence.mobile.runWorkspaceOperation
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface PhoneExecutor {
    /** 手动确认需要排队或已结束等待时报告 false，确认窗口挂载后报告 true。 */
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
    private class Pending(val expires: Long, firstReply: CompletableDeferred<PhoneReply>) {
        private val first = AtomicReference<CompletableDeferred<PhoneReply>?>(firstReply)
        var answer: PhoneReply? = null
        @Volatile var awaitingConfirmation = false
        @Volatile var dispatched = false
        lateinit var task: Job

        // 移交首次应答后，任务和权限检查闭包不再持有已完成的应答及正文。
        fun deliver(reply: PhoneReply) = first.getAndSet(null)?.complete(reply) == true
        fun fail(cause: Throwable) = first.getAndSet(null)?.completeExceptionally(cause)

        fun status() = PhoneReply(if (awaitingConfirmation) "awaiting_confirmation" else "running")
    }

    private val pending = mutableMapOf<String, Pending>()

    fun canContinue(request: PhoneRequest): Boolean {
        val target = request.targetRequestId ?: return false
        val key = book.key(owner, target)
        return if (request.operation == "request.status") book.status(key) != null
        else synchronized(pending) { pending[key]?.task?.isActive == true }
    }

    suspend fun handle(request: PhoneRequest): PhoneReply {
        requireCurrent()
        request.targetRequestId?.let { return query(it, cancel = request.operation == "request.cancel") }
        val key = book.key(owner, request.id)
        val firstReply = CompletableDeferred<PhoneReply>()
        val item = Pending(request.expires, firstReply)
        // 同一连接上的查询和取消只能看到已登记且已发布的任务。
        synchronized(pending) {
            val previous = book.start(key)
            if (previous != null) return authorized(receipt(key, previous))
            item.task = scope.launch(start = CoroutineStart.LAZY) { execute(key, request, item) }
            pending[key] = item
        }
        activity?.track(item.task)
        item.task.invokeOnCompletion { cause ->
            if (cause != null) {
                synchronized(pending) { pending.remove(key, item) }
                item.fail(cause)
            }
        }
        item.task.start()
        return firstReply.await()
    }

    private fun query(target: String, cancel: Boolean): PhoneReply {
        val key = book.key(owner, target)
        val reply = synchronized(pending) {
            val state = if (cancel) book.cancel(key) else book.status(key)
            if (state == "cancelled") pending.remove(key)?.let { item ->
                item.deliver(PhoneReply(state))
                item.task.cancel()
            }
            receipt(key, state, checkingStatus = !cancel)
        }
        return authorized(reply).forTarget(target)
    }

    private fun authorized(reply: PhoneReply): PhoneReply {
        val authorized = runWorkspaceOperation(onFailure = { failure ->
            Log.i(PHONE_LOG, "PHONE_CONTENT_WITHHELD " + failure.javaClass.simpleName)
            PhoneReply(reply.state, error = reply.error)
        }) {
            reply.result?.requireContentAccess?.invoke()
            reply
        }
        requireCurrent()
        return authorized
    }

    private fun receipt(key: String, state: String?, checkingStatus: Boolean = false): PhoneReply {
        val item = pending[key]
        if (state == "cancelled") return PhoneReply(state)
        item?.takeIf { clock() < it.expires }?.answer?.let { return it.forDelivery() }
        return when (state) {
            null -> PhoneReply("failed", error = "REQUEST_NOT_FOUND")
            "pending" -> item?.status() ?: PhoneReply("cancelled")
            "outcome_unknown" -> dispatchedReceipt(item, checkingStatus)
            else -> PhoneReply(state)
        }
    }

    // 防重标记先于系统调用写入。仅原连接的状态查询能确认任务仍在等系统回执。
    private fun dispatchedReceipt(item: Pending?, checkingStatus: Boolean): PhoneReply {
        if (checkingStatus && item != null && item.task.isActive && clock() < item.expires) return PhoneReply("running")
        return PhoneReply("outcome_unknown", error = "ALREADY_DISPATCHED")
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
            finish(key, item, response)
        } catch (failure: SQLiteException) {
            Log.w(PHONE_LOG, "PHONE_RECEIPT_UNAVAILABLE " + failure.javaClass.simpleName)
            synchronized(pending) { pending.remove(key, item) }
            item.deliver(failed(item, "RECEIPT_UNAVAILABLE"))
        }
    }

    private fun finish(key: String, item: Pending, response: PhoneReply): Unit = synchronized(pending) {
        val state = book.complete(key, response.state)
        if (state == "cancelled") {
            response.result?.image?.fill(0)
            pending.remove(key, item)
            item.deliver(PhoneReply(state))
        } else if (item.deliver(response)) {
            pending.remove(key, item)
        } else {
            // 已返回运行状态的任务保留结果供查询，到期或断线立即释放，不延长后台连接。
            item.answer = response
            releaseOnExpiry(key, item)
        }
    }

    private fun releaseOnExpiry(key: String, item: Pending) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            delay(item.expires - clock())
        } finally {
            synchronized(pending) {
                pending.remove(key, item)
                item.answer?.result?.image?.fill(0)
                item.answer = null
            }
        }
    }

    private suspend fun executeAction(
        request: PhoneRequest, item: Pending, checkAccess: () -> Unit, beforeEffect: () -> Unit,
    ): PhoneReply = runWorkspaceOperation(onFailure = { failure -> classifyFailure(item, failure) }) {
        checkAccess()
        val result = executor.run(request, owner, checkAccess, beforeEffect) { waiting ->
            item.awaitingConfirmation = waiting
            item.deliver(item.status())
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
