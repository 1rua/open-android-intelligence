package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount

internal fun RemoteAccountRuntime.startClientRole(active: RemoteActiveAccount, error: String?) = synchronized(selectionLock) {
    requireActive(active)
    mutableClientFailure.value = error?.let { RemoteClientFailure(active, it) }
    if (error != null) android.util.Log.w("RemoteAccountRuntime", "CLIENT_UNAVAILABLE $error")
    mutableState.value = if (error == null) RemoteAccountConnectionState.READY else RemoteAccountConnectionState.DISCONNECTED
    hostStandbyPolicy.publish(error == null && hostStandbyPolicy.hasStoredStandby(active))
    if (error == null) startClientWhenIdle(active)
}
