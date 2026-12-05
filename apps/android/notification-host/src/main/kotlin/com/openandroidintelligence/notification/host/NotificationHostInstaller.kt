package com.openandroidintelligence.notification.host

import android.content.Context
import com.openandroidintelligence.notification.control.NotificationBindingPort
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.notification.control.NotificationPolicyPort
import com.openandroidintelligence.notifications.AndroidNotificationCollector
import com.openandroidintelligence.notifications.NotificationRuntime
import com.openandroidintelligence.notifications.NotificationRuntimeFactory
import com.openandroidintelligence.notifications.NotificationRuntimeFactoryRegistry
import com.openandroidintelligence.policy.FileNotificationPolicyPersistence
import com.openandroidintelligence.policy.PersistentNotificationPolicyAuthority
import java.io.File

/** 通知读取与系统绑定共用进程内的策略权威。 */
class NotificationHostComposition internal constructor(
    context: Context,
    val authority: PersistentNotificationPolicyAuthority,
) {
    val policyPort: NotificationPolicyPort = PersistentNotificationPolicyPort(authority)
    val bindingPort: NotificationBindingPort = HostNotificationBindingPort(context)

    val runtimeFactory: NotificationRuntimeFactory = NotificationRuntimeFactory {
        NotificationRuntime(
            initialCollector = AndroidNotificationCollector(authorization = authority),
            policyAuthority = authority,
        )
    }
}

/**
 * 进程装配入口。库内 ContentProvider（[NotificationControlBootstrapProvider]）
 * 在 app 进程启动时调用 [install]；install 幂等，第一次装配胜出，
 * 同时向 [NotificationControlRegistry] 与 [NotificationRuntimeFactoryRegistry] 注册。
 */
object NotificationHostInstaller {

    @Volatile
    private var installed: NotificationHostComposition? = null

    fun install(context: Context): NotificationHostComposition {
        installed?.let { return it }
        return synchronized(this) {
            installed?.let { return it }
            val appContext = context.applicationContext
            val composition = build(
                context = appContext,
                persistenceFile = File(appContext.noBackupFilesDir, DEFAULT_POLICY_FILE),
            )
            NotificationControlRegistry.install(composition.policyPort, composition.bindingPort)
            NotificationRuntimeFactoryRegistry.install(composition.runtimeFactory)
            installed = composition
            composition
        }
    }

    /**
     * 显式构建（测试与自定义接线）。不经进程缓存；调用方自行决定是否注册。
     */
    fun build(
        context: Context,
        persistenceFile: File,
    ): NotificationHostComposition {
        val appContext = context.applicationContext
        val authority = PersistentNotificationPolicyAuthority(FileNotificationPolicyPersistence(persistenceFile))
        return NotificationHostComposition(appContext, authority)
    }

    /** 测试隔离用：清空进程装配缓存。 */
    fun resetForTest() {
        synchronized(this) { installed = null }
    }

    private const val DEFAULT_POLICY_FILE = "notification-read-policy.bin"
}
