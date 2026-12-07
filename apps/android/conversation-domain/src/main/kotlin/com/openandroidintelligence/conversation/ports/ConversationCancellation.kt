package com.openandroidintelligence.conversation.ports

enum class CancelGenerationOutcome {
    /** 中断已派发，轮次结果等待宿主终态确认。 */
    REQUESTED,
    CANCELLED,
    ALREADY_COMPLETED,
    UNSUPPORTED,
    OUTCOME_UNKNOWN,
}

data class CancelGenerationResult(val outcome: CancelGenerationOutcome, val message: String? = null)
