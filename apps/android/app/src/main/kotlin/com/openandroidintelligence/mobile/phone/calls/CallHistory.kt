package com.openandroidintelligence.mobile.phone

import android.content.ContentResolver
import android.provider.CallLog.Calls

internal suspend fun ContentResolver.calls(filter: RecordFilter): List<Map<String, Any?>> {
    val projection = arrayOf(Calls._ID, Calls.TYPE, Calls.DATE, Calls.DURATION, Calls.NUMBER, Calls.NUMBER_PRESENTATION)
    return queryRecords(Calls.CONTENT_URI, projection, filter) { cursor ->
        val direction = when (cursor.getInt(1)) {
            Calls.INCOMING_TYPE -> "incoming"
            Calls.OUTGOING_TYPE -> "outgoing"
            Calls.MISSED_TYPE -> "missed"
            else -> return@queryRecords null
        }
        // 隐藏、未知或不可用的号码既不返回也不用于关键词匹配。
        val shown = cursor.getInt(5) == Calls.PRESENTATION_ALLOWED
        val number = if (shown) cursor.getString(4) else null
        val timestamp = cursor.getLong(2)
        if (!filter.matches(direction, timestamp, number)) return@queryRecords null
        mapOf("id" to cursor.getString(0), "direction" to direction, "timestamp" to timestamp,
            "durationSeconds" to cursor.getLong(3), "number" to number, "numberHidden" to !shown)
    }
}
