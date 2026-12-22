package com.openandroidintelligence.mobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openandroidintelligence.conversation.ports.SEND_RECOVERY_MS
import kotlinx.coroutines.delay

/** 展示宽限期按首次确认失联后的单调时间计算，休眠和重复重连都不延长。 */
@Composable
internal fun rememberWorkbenchDataLossGrace(runtime: RemoteRuntime, startedAtMs: Long?): Boolean {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    var expired by remember(runtime, startedAtMs) { mutableStateOf(false) }
    fun remaining() = startedAtMs?.let { SEND_RECOVERY_MS - (runtime.workbenchElapsedRealtime() - it) } ?: 0L
    LaunchedEffect(runtime, startedAtMs, lifecycle) {
        if (startedAtMs != null && !expired) {
            val remainingMs = remaining()
            if (remainingMs > 0) delay(remainingMs)
            expired = true
        }
    }
    return !expired && remaining() > 0
}
