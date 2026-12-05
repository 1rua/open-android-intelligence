package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.LocalTimelineCorruptionException
import com.openandroidintelligence.conversation.model.LocalTimelineReadException
import java.io.IOException

/** 只标记时间线记录的直接读取失败。发送记录与后续事务沿用各自的错误。 */
internal inline fun <T> readLocalTimelineRecord(reportFailure: Boolean, read: () -> T): T = try {
    read()
} catch (failure: MirrorRecordCorruptionException) {
    if (reportFailure) throw LocalTimelineCorruptionException(failure)
    throw failure
} catch (failure: IOException) {
    if (reportFailure) throw LocalTimelineReadException(failure)
    throw failure
}
