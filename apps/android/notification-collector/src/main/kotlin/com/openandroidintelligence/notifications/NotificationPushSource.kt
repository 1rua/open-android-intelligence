package com.openandroidintelligence.notifications

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.logging.Logger

/** 主动推送观察者决定何时读取系统通知，并负责加密入队。 */
interface NotificationPushObserver {
    fun canCaptureActiveNotifications(): Boolean
    fun capture(packageName: String, read: () -> RawNotification?)
}

enum class NotificationPushSourceIssue { CAPTURE_FAILED }

internal typealias ActiveNotificationConsumer = (String, () -> RawNotification) -> Unit

/** 应用装配观察者，受授权的观察者才调用系统正文读取。 */
object NotificationPushSource {
    @Volatile private var observer: NotificationPushObserver? = null
    private val sourceLock = Any()
    @Volatile private var activeSource: Pair<Any, (ActiveNotificationConsumer) -> Unit>? = null
    @Volatile var lastIssue: NotificationPushSourceIssue? = null
        private set

    fun install(value: NotificationPushObserver) { observer = value }
    fun clear(value: NotificationPushObserver) { if (observer === value) observer = null }

    internal fun connected(owner: Any, capture: (ActiveNotificationConsumer) -> Unit) = synchronized(sourceLock) {
        activeSource = owner to capture
    }
    internal fun disconnected(owner: Any) = synchronized(sourceLock) {
        if (activeSource?.first === owner) activeSource = null
    }

    /** 恢复采集时先核验推送资格，再按每条通知的推送许可提取正文。 */
    fun captureActive() {
        val source = activeSource ?: return
        val target = observer ?: return
        captureWithDiagnostics {
            if (!target.canCaptureActiveNotifications() || observer !== target || activeSource !== source) {
                return@captureWithDiagnostics
            }
            source.second { packageName, raw -> capture(target, packageName, raw) { activeSource === source } }
        }
    }

    internal fun posted(packageName: String, raw: () -> RawNotification) {
        val target = observer ?: return
        capture(target, packageName, raw)
    }

    private fun capture(
        target: NotificationPushObserver,
        packageName: String,
        raw: () -> RawNotification,
        sourceCurrent: () -> Boolean = { true },
    ) {
        fun isCurrent() = observer === target && sourceCurrent()
        if (!isCurrent()) return
        captureWithDiagnostics {
            target.capture(packageName) readNotification@{
                if (!isCurrent()) return@readNotification null
                raw().takeIf { isCurrent() }
            }
        }
    }

    private fun captureWithDiagnostics(capture: () -> Unit) {
        try {
            capture()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            recordFailure(failure)
        } catch (failure: IllegalStateException) {
            recordFailure(failure)
        } catch (failure: IllegalArgumentException) {
            recordFailure(failure)
        } catch (failure: SecurityException) {
            recordFailure(failure)
        }
    }

    private fun recordFailure(failure: Exception) {
        lastIssue = NotificationPushSourceIssue.CAPTURE_FAILED
        Logger.getLogger(NotificationPushSource::class.java.name).fine("PUSH_CAPTURE_FAILED:${failure.javaClass.simpleName}")
    }
}
