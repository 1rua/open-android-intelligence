package com.openandroidintelligence.mobile.phone.transport

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 切到其他应用也要完成已接受的动作和回执。仅探测端口、等待新请求均不占用后台时间。 */
internal class PhoneRequestActivity(
    private val mayStart: () -> Boolean,
    private val refreshClient: () -> Unit,
) {
    private val work = MutableStateFlow(0)
    val count = work.asStateFlow()
    val busy get() = work.value > 0

    suspend fun receive(endpoint: PhoneProtocol, dispatcher: PhoneDispatcher): Boolean {
        var delivering = false
        try {
            return endpoint.receive handle@{ request ->
                // 未开启待命时只能查询同一主体的既有回执，或取消本连接仍在执行的任务。
                if (!mayStart() && !dispatcher.canContinue(request)) {
                    return@handle PhoneReply("denied", error = "PHONE_BACKGROUND_DISABLED", target = request.targetRequestId)
                }
                work.update { it + 1 }
                delivering = true
                dispatcher.handle(request)
            }
        } finally {
            if (delivering) release()
        }
    }

    /** 手动确认可能已先返回等待回执，此时实际系统操作仍未完成。 */
    fun track(task: Job) {
        work.update { it + 1 }
        task.invokeOnCompletion { release() }
    }

    private fun release() {
        work.update { it - 1 }
        if (!busy) refreshClient()
    }
}
