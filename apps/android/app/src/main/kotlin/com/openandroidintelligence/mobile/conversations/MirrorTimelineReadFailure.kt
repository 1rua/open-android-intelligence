package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.LocalTimelineCorruptionException
import com.openandroidintelligence.conversation.model.LocalTimelineReadException
import java.io.IOException

/** 在线回读只可跳过损坏的正文记录。删除标记的损坏须继续阻断。 */
internal inline fun <T> readLocalTimelineRecord(reportFailure: Boolean, read: () -> T): T = try {
    read()
} catch (failure: MirrorRecordCorruptionException) {
    if (reportFailure) throw LocalTimelineCorruptionException(failure)
    throw failure
}

/** 标记读取时间线及其删除标记时的 I/O 错误。 */
internal inline fun <T> readLocalTimelineIo(reportFailure: Boolean, read: () -> T): T = try {
    read()
} catch (failure: IOException) {
    if (reportFailure) throw LocalTimelineReadException(failure)
    throw failure
}
