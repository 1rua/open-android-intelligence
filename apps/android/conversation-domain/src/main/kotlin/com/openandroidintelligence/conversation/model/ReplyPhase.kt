package com.openandroidintelligence.conversation.model

/** 由可信输出事件声明的助手正文阶段，单条消息完成不代表整轮完成。 */
enum class ReplyPhase {
    UNKNOWN, PROGRESS, FINAL;

    /** 同一条消息的阶段只能向前推进。完成帧和归档均能确认终答。 */
    fun mergeEvidence(other: ReplyPhase): ReplyPhase = when {
        this == FINAL || other == FINAL -> FINAL
        this == PROGRESS || other == PROGRESS -> PROGRESS
        else -> UNKNOWN
    }
}
