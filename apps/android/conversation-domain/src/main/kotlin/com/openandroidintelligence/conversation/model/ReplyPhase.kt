package com.openandroidintelligence.conversation.model

/** 由可信输出事件声明的助手正文阶段，单条消息完成不代表整轮完成。 */
enum class ReplyPhase { UNKNOWN, PROGRESS, FINAL }
