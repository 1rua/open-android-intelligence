package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage

/** 后台只读投影的顺序号只在任务内部有效。 */
internal fun TimelinePage.forMirrorPrefetch(): TimelinePage = copy(
    messages = messages.filterNot { !it.isDeleted && it.id in projectionRetractions }.map { it.withoutPrefetchRevision() },
    projectionRetractions = emptyMap(),
    idleGenerationRevision = null,
)

private fun TimelineMessage.withoutPrefetchRevision() = copy(
    contentRevision = null,
    verifiedBodyRevision = null,
    executionSteps = executionSteps.map { it.copy(revision = 0) },
    timelineSteps = timelineSteps.map {
        if (it is ExecutionTimelineStep.ToolCallStep) it.copy(step = it.step.copy(revision = 0)) else it
    },
)
