package com.openandroidintelligence.capability

/** Native event values contain only fields supplied by Android. */
data class DevicePushNotification(val notificationKey: String, val packageName: String, val postedAtEpochMs: Long,
    val title: String?, val body: String?, val appLabel: String?, val channelId: String?)
data class DevicePushSms(val providerId: Long, val receivedAtEpochMs: Long, val senderAddress: String?,
    val body: String?, val threadId: String?, val subscriptionId: Int?, val matchedKeywords: Set<String> = emptySet())
data class DevicePushSmsQuery(val fromEpochMs: Long, val afterId: Long?, val afterEpochMs: Long?,
    val senders: Set<String>, val allSenders: Boolean, val includeContent: Boolean, val maxRecords: Int = 128,
    val keywords: Set<String> = emptySet())

interface DevicePushNotificationObserver {
    /** 打开系统活动通知快照前核验本轮主动采集资格。 */
    fun canCaptureActiveNotifications(): Boolean

    /** 在授权有效时调用系统读取，直到入队前都使用同一次授权。 */
    fun capture(packageName: String, read: () -> DevicePushNotification?)
}

/** Host-owned policy crosses this port; collector implementations stay outside the App dependency surface. */
interface DevicePushSources {
    fun installNotificationObserver(observer: DevicePushNotificationObserver)
    fun clearNotificationObserver(observer: DevicePushNotificationObserver)
    /** 仅装配共享通知读取的生命周期门槛。 */
    fun setNotificationCollectionAccess(allowed: () -> Boolean)
    fun captureActiveNotifications()
    /** Returns true when another bounded page may remain. Cursor persistence belongs to the App queue. */
    fun captureSms(query: DevicePushSmsQuery, isCurrent: () -> Boolean, enqueueDurably: (DevicePushSms) -> Boolean): Boolean =
        captureSms(query, isCurrent, { _, _ -> false }, enqueueDurably)
    fun captureSms(query: DevicePushSmsQuery, isCurrent: () -> Boolean,
        advanceSkippedCursor: (Long, Long) -> Boolean, enqueueDurably: (DevicePushSms) -> Boolean): Boolean
}

object DevicePushSourcesRegistry {
    @Volatile var current: DevicePushSources? = null
}
