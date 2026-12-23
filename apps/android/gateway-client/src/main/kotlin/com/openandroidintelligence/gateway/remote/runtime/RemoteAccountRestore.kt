package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount

internal fun RemoteAccountRuntime.startClientRole(active: RemoteActiveAccount, error: String?) = synchronized(selectionLock) {
    requireActive(active)
    publishClientRole(active, error, error == null && hostStandbyPolicy.hasStoredStandby(active))
    if (error == null) startClientWhenIdle(active)
}

/** 调用方持有选择锁并完成待命许可读取，统一发布角色终态及连接初始状态。 */
internal fun RemoteAccountRuntime.publishClientRole(active: RemoteActiveAccount, error: String?, standbyEnabled: Boolean) {
    mutableClientFailure.value = error?.let { RemoteClientFailure(active, it) }
    if (error != null) android.util.Log.w("RemoteAccountRuntime", "CLIENT_UNAVAILABLE $error")
    mutableState.value = if (error == null) RemoteAccountConnectionState.READY else RemoteAccountConnectionState.DISCONNECTED
    hostStandbyPolicy.publish(standbyEnabled)
}
