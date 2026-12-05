package com.openandroidintelligence.notifications

import com.openandroidintelligence.core.model.NotificationFieldAccess
import java.util.logging.Logger

/** 系统回调先提供包名，正文在命中读取白名单后才提取。 */
internal class PassiveNotification(val packageName: String, val read: (includeContent: Boolean) -> RawNotification)

/** 串行处理系统快照与监听回调，重新连接和授予权限后都读取当前记录。 */
internal class NotificationListenerSession(
    private val collector: AndroidNotificationCollector,
    private val activeNotifications: () -> List<PassiveNotification>?,
) {
    private val lock = Any()
    private var connected = false

    fun connect() = synchronized(lock) { connected = true }

    fun isConnected(): Boolean = synchronized(lock) { connected }

    fun disconnect() = synchronized(lock) {
        connected = false
        collector.clearActive()
    }

    fun refresh(): AndroidNotificationCollector? = synchronized(lock) {
        if (!canCollect()) return@synchronized null
        if (!collector.collectsAnyPackage()) {
            collector.clearActive()
            return@synchronized collector
        }
        val snapshot = readActiveSnapshot()
        if (snapshot == null || !canCollect()) {
            collector.clearActive()
            return@synchronized null
        }
        val selected = snapshot.mapNotNull(::readAllowed)
        if (!canCollect()) return@synchronized null
        collector.reconcileActive(selected)
        if (!canCollect()) return@synchronized null
        collector
    }

    private fun readActiveSnapshot(): List<PassiveNotification>? = try {
        NotificationCollectionAccess.capture(activeNotifications)
    } catch (failure: SecurityException) {
        Logger.getLogger("NotificationListenerSession").warning("NOTIFICATION_ACCESS_REVOKED:${failure.javaClass.simpleName}")
        null
    }

    fun posted(notification: PassiveNotification): Boolean = synchronized(lock) {
        if (!canCollect()) return@synchronized false
        val raw = readAllowed(notification)
        if (!canCollect() || raw == null) return@synchronized false
        collector.onPosted(raw)
    }

    private fun readAllowed(notification: PassiveNotification): RawNotification? {
        val access = collector.acceptedFieldAccess(notification.packageName) ?: return null
        val raw = NotificationCollectionAccess.capture { notification.read(access == NotificationFieldAccess.CONTENT) }
        return raw?.takeIf { it.packageName == notification.packageName }
    }

    fun removed(key: String): Boolean = synchronized(lock) {
        if (!canCollect()) return@synchronized false
        collector.onRemoved(key)
    }

    private fun canCollect(): Boolean {
        if (connected && NotificationCollectionAccess.isAllowed()) return true
        collector.clearActive()
        return false
    }
}
