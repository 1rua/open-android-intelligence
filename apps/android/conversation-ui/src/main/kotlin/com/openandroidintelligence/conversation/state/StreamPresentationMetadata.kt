package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.StreamPresentationOrigin

/** 正文与工具进入界面的来源；缓存恢复时不保留这份临时信息。 */
data class StreamPresentationMetadata(
    val origin: StreamPresentationOrigin,
    val revision: Long,
    /** 以归一化工具 ID 记录首次来源，后续续片只更新工具内容。 */
    val toolOrigins: Map<String, StreamPresentationOrigin> = emptyMap(),
    /** 仍与恢复正文相同的前缀长度，用于没有原生 ID 的工具块。 */
    val snapshotTextLength: Int = 0,
)
