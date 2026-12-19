package com.openandroidintelligence.mobile.phone

import android.content.ContentResolver
import android.provider.Telephony.Sms

internal suspend fun ContentResolver.sms(filter: RecordFilter): List<Map<String, Any?>> {
    val projection = arrayOf(Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.READ)
    return queryRecords(Sms.Inbox.CONTENT_URI, projection, filter) { cursor ->
        val sender = cursor.getString(1)
        val text = cursor.getString(2)
        val timestamp = cursor.getLong(3)
        if (!filter.matches(sender, timestamp, text)) return@queryRecords null
        mapOf("id" to cursor.getString(0), "sender" to sender, "text" to text,
            "timestamp" to timestamp, "read" to (cursor.getInt(4) != 0))
    }
}
