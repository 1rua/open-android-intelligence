package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.mobile.plugins.CapabilitySnapshot
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import java.io.IOException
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
            result.value = withContext(Dispatchers.IO) { host.readCapabilitySnapshot() }
        }
    }
    return result
}

// 配置正在撤销或底层数据无法读取时，页面显示暂不可用。
private fun ProductionPluginHost.readCapabilitySnapshot(): CapabilitySnapshot? = runCatching { capabilitySnapshot() }.getOrElse { failure ->
    when (failure) {
        is CapabilityDenied, is IOException, is SecurityException -> null
        else -> throw failure
    }
}
