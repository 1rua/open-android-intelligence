package com.openandroidintelligence.mobile.phone

import android.app.Notification
import android.service.notification.StatusBarNotification
import com.openandroidintelligence.notifications.OpenAndroidIntelligenceNotificationListenerService

internal fun notifications(filter: RecordFilter, approved: List<String>): RecordPage {
    val permitted = approved.filterTo(hashSetOf()) { filter.values.isEmpty() || it in filter.values }
    if (permitted.isEmpty()) return RecordPage(emptyList(), filter.limit)
    val notifications = OpenAndroidIntelligenceNotificationListenerService.active()
        ?: throw PhoneFailure("NOTIFICATION_LISTENER_UNAVAILABLE")
    val matches = notifications.asSequence().filter { it.packageName in permitted }
        .sortedByDescending { it.postTime }
        .mapNotNull { it.record(filter) }
        .take(filter.limit + 1).toList()
    return RecordPage(matches, filter.limit)
}

private fun StatusBarNotification.record(filter: RecordFilter): Map<String, Any?>? {
    val extras = notification.extras
    val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
        ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()
    if (!filter.matches(packageName, postTime, title, body)) return null
    return mapOf("id" to id.toString(), "packageName" to packageName, "title" to title,
        "text" to body, "timestamp" to postTime)
}
