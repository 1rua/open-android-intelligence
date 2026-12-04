package com.openandroidintelligence.notifications

import java.util.concurrent.CancellationException
import java.util.logging.Logger

/** 主动推送观察者决定何时读取系统通知，并负责加密入队。 */
interface NotificationPushObserver {
    fun capture(packageName: String, read: () -> RawNotification?)
}

enum class NotificationPushSourceIssue { CAPTURE_FAILED }

/** 应用装配观察者，受授权的观察者才调用系统正文读取。 */
object NotificationPushSource {
    @Volatile private var observer: NotificationPushObserver? = null
    private val sourceLock = Any()
    private var activeSource: Pair<Any, () -> Unit>? = null
    @Volatile var lastIssue: NotificationPushSourceIssue? = null
        private set

    fun install(value: NotificationPushObserver) { observer = value }
    fun clear(value: NotificationPushObserver) { if (observer === value) observer = null }

    internal fun connected(owner: Any, capture: () -> Unit) = synchronized(sourceLock) { activeSource = owner to capture }
    internal fun disconnected(owner: Any) = synchronized(sourceLock) {
        if (activeSource?.first === owner) activeSource = null
    }

    /** Reconcile currently active OS notifications after login/configuration/process recovery. */
    fun captureActive() {
        val capture = synchronized(sourceLock) { activeSource?.second } ?: return
        captureWithDiagnostics { NotificationCollectionAccess.capture(capture) }
    }

    internal fun posted(packageName: String, raw: () -> RawNotification) {
        val target = observer ?: return
        captureWithDiagnostics {
            target.capture(packageName) {
                if (observer !== target) return@capture null
                raw().takeIf { observer === target }
            }
        }
    }

    private fun captureWithDiagnostics(capture: () -> Unit) {
        try {
            capture()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            recordFailure(failure)
        } catch (failure: IllegalArgumentException) {
            recordFailure(failure)
        } catch (failure: SecurityException) {
            recordFailure(failure)
        }
    }

    private fun recordFailure(failure: RuntimeException) {
        lastIssue = NotificationPushSourceIssue.CAPTURE_FAILED
        Logger.getLogger(NotificationPushSource::class.java.name).fine("PUSH_CAPTURE_FAILED:${failure.javaClass.simpleName}")
    }
}
