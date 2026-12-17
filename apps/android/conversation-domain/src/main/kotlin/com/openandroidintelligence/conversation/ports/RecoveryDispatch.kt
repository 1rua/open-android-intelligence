package com.openandroidintelligence.conversation.ports

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 只随本次断线恢复提交传递。原会话或连接失效后，剩余的派发时间立即归零。 */
class RecoveryDispatch(val remainingMillis: () -> Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RecoveryDispatch>
}

/** 工作台的弱提示和本次未发消息使用同一恢复上限。 */
const val SEND_RECOVERY_MS = 5_000L
