package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import com.openandroidintelligence.mobile.plugins.CapabilitySnapshot
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

@Composable
internal fun rememberCapabilitySnapshot(host: ProductionPluginHost, vararg refreshKeys: Any?): State<CapabilitySnapshot?> {
    val refresh = rememberUpdatedState(refreshKeys.asList())
    val result = remember(host) { mutableStateOf<CapabilitySnapshot?>(null) }
    LaunchedEffect(host) {
        // 刷新信号可来自系统、插件或轮询。读完当前快照后，再处理期间合并的最新刷新信号。
        snapshotFlow { refresh.value }.conflate().collect {
            result.value = withContext(Dispatchers.IO) { runCatching { host.capabilitySnapshot() }.getOrNull() }
        }
    }
    return result
}
