package com.openandroidintelligence.notifications

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 保留系统已登记的组件名，只在收到读取请求时获取当前活动通知。 */
class OpenAndroidIntelligenceNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        service = this
        available.value = true
    }

    override fun onListenerDisconnected() {
        disconnect()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        if (service !== this) return
        service = null
        available.value = false
    }

    companion object {
        @Volatile private var service: OpenAndroidIntelligenceNotificationListenerService? = null
        private val available = MutableStateFlow(false)
        val connected = available.asStateFlow()

        fun hasAccess(context: Context): Boolean {
            val component = ComponentName(context, OpenAndroidIntelligenceNotificationListenerService::class.java)
            return context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(component) == true
        }

        fun isReady() = service?.let(::hasAccess) == true

        fun active(): Array<StatusBarNotification>? {
            val current = service ?: return null
            return current.activeNotifications?.takeIf { service === current }
        }
    }
}
