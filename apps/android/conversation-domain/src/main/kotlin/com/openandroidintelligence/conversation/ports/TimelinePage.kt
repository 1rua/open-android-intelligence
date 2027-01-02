package com.openandroidintelligence.conversation.ports

import com.openandroidintelligence.conversation.model.TurnFileChangeSummary

data class TimelinePage(
    val messages: List<TimelineMessage>, val nextCursor: String?, val snapshotRevision: Long? = null,
    /** 内部删除身份来自明确的宿主行；正文合并后仍需通知已显示的时间线。 */
    val deletedMessageIds: Set<String> = emptySet(),
    /** Local fence for a verified idle-generation receipt; distinct from the Gateway history revision. */
    val idleGenerationRevision: Long? = null,
    /** 已确认不应展示的行，保留原档和附件。 */
    val projectionRetractions: Map<String, Long> = emptyMap(),
    /** 历史从可信起点到本页边界连续覆盖。 */
    val hasCompleteHistory: Boolean = true,
    /** 轮次级文件变动权威快照（键为 generationId），供冷启动、离线镜像与历史同步回填。 */
    val turnFileChanges: Map<String, TurnFileChangeSummary> = emptyMap(),
    /** 最近历史已读取，可独立于更早历史就绪。 */
    val hasRecentHistory: Boolean = hasCompleteHistory,
    val recentTurnStartId: String? = null,
    /** 同页可用来补足首屏的轮次起点，按时间正序排列。 */
    val earlierTurnStartIds: List<String> = emptyList(),
    /** 独立于消息版本推进的可见工具事实。 */
    val executionEvents: List<VerifiedConversationEvent.ExecutionStepsUpdated> = emptyList(),
    /** 本机镜像已收录、但属于最近窗口以外的发送消息编号。只随读取结果传递。 */
    val olderSendMessageIds: Set<String> = emptySet(),
)
