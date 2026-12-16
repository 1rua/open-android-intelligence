package com.openandroidintelligence.conversation.state

internal const val STREAM_FAILED_NOTICE = "EVENTS_FAILED:EVENT_STREAM_FAILED"
internal const val MAX_ORGANIZATION_UPDATE_ATTEMPTS = 3
internal val APPROVAL_ERROR_CODE = Regex("[A-Za-z0-9_./:-]{1,128}")

/** 历史媒体预览的缓存容量及单张预览字节上限。 */
internal const val MAX_HISTORY_ATTACHMENT_PREVIEWS = 30
internal const val MAX_HISTORY_PREVIEW_BYTES = 256 * 1024

/** 超时后允许新旧订阅短暂重叠，由事件身份去重。 */
internal const val HANDOVER_TIMEOUT_MILLIS = 2_000L
internal const val MAX_HANDLED_EVENT_IDS = 2048

/** 创建命令作为普通消息发送，回执由原会话保留。 */
internal const val NEW_CONVERSATION_COMMAND = "/new"
internal const val NEW_CONVERSATION_NOTICE = "已创建新对话"
internal const val NEW_CONVERSATION_TIMEOUT_MILLIS = 60_000L
internal const val COMMAND_RESULT_GRACE_MILLIS = 5_000L
internal const val MAX_SETTLED_CREATIONS = 8
internal const val MAX_PARKED_CREATION_RESULTS = 8
internal const val MAX_CREATION_RECEIPTS = 8

internal const val MAX_APPROVAL_CARDS = 32
internal const val MAX_TURN_FILE_CHANGES = 512
internal const val MAX_PROVISIONAL_GENERATION_ALIASES = 512
