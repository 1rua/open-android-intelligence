package com.openandroidintelligence.mobile

import android.content.Context
import android.util.Log
import com.openandroidintelligence.gateway.remote.authproduction.RemoteInstallationIdentityStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 每次需要时读取当前设置名称。存储暂时不可用时仍可通过已认证的设备标识区分手机。 */
internal suspend fun remoteDeviceName(context: Context): String = withContext(Dispatchers.IO) {
    runWorkspaceOperation(onFailure = { failure ->
        if (failure is CancellationException) throw failure
        Log.w("OAI-Remote", "REMOTE_DEVICE_NAME_UNAVAILABLE:${failure.javaClass.simpleName}")
        "Android"
    }) { RemoteInstallationIdentityStore(context).deviceName() }
}
