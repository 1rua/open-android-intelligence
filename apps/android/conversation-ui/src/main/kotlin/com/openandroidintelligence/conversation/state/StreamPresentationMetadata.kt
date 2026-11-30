package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.StreamPresentationOrigin

/** 正文与工具进入界面的来源；缓存恢复时不保留这份临时信息。 */
data class StreamPresentationMetadata(
    val origin: StreamPresentationOrigin,
    val revision: Long,
    /** 以归一化工具 ID 记录首次来源，后续续片只更新工具内容。 */
    val toolOrigins: Map<String, StreamPresentationOrigin> = emptyMap(),
    /** 仍与历史快照相同的正文前缀，以 UTF-16 单元计。合并实时帧时该部分直接显示。 */
    val snapshotTextLength: Int = 0,
)
