package com.openandroidintelligence.mobile

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.openandroidintelligence.core.model.AssistantHandoffDecision
import com.openandroidintelligence.core.model.AssistantHandoffDenialReason
import com.openandroidintelligence.core.model.AssistantHandoffGate
import com.openandroidintelligence.core.model.AssistantHandoffRequest
import com.openandroidintelligence.core.model.DefaultAssistantHandoffGate
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.mobile.assistant.handoffKey
import com.openandroidintelligence.mobile.assistant.isAssistantHandoffIntent

/**
 * 宿主主入口 Activity。
 *
 * 遵循严格的平台架构准则：
 * 1. 彻底清除任何假数据与死界面占位；
 * 2. 状态全量交由 RemoteRuntime 与领域层驱动；
 * 3. 严格遵循 Material Design 3 规范与品牌设计令牌（外观偏好含深浅、动态取色、减少动态）；
 * 4. 接入原生相机快照、系统图片选择器与 SAF 文档选择器，走真实三步附件上传链路。
 *
 * 系统栏：图标明暗不再由 `themes.xml` 写死，而是在 [setContent] 里按应用内 `isDark`
 * 交给 [applySystemBarContrast]；这样「应用内深色 + 系统浅色」时状态栏图标仍然可读。
 */
/** 交接导航的重试次数与间隔：覆盖 Agent 切换后工作台发布的那一小段空窗。 */
private const val HANDOFF_NAVIGATION_ATTEMPTS = 6
private const val HANDOFF_NAVIGATION_RETRY_MILLIS = 500L

class MainActivity : ComponentActivity() {
    private val sharedAttachments: SharedConversationAttachments by viewModels()
    private val pendingReply = androidx.compose.runtime.mutableStateOf<ReplyNotificationTarget?>(null)

    /** 助手上滑时，主工作台按会话和请求编号确认接管。 */
    private val pendingHandoff = androidx.compose.runtime.mutableStateOf<AssistantHandoffKey?>(null)
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveSharedConversationAttachments(this, sharedAttachments, intent)
        receiveConversationNavigation(intent)
    }

    private fun receiveConversationNavigation(intent: Intent) {
        // 两种入口共用深链格式，交接字段存在时只按交接请求路由。
        if (intent.isAssistantHandoffIntent()) {
            intent.handoffKey()?.let { pendingHandoff.value = it }
        } else {
            ReplyNotificationTarget.from(intent)?.let { pendingReply.value = it }
        }
    }

    private val handoffGate: AssistantHandoffGate = DefaultAssistantHandoffGate()
    private var lastHandoffDecision: AssistantHandoffDecision =
        AssistantHandoffDecision.Denied(AssistantHandoffDenialReason.DEFAULT_DENY)

    fun evaluateAssistantHandoff(request: AssistantHandoffRequest): AssistantHandoffDecision =
        handoffGate.evaluate(request).also { lastHandoffDecision = it }

    fun currentAssistantHandoffDecision(): AssistantHandoffDecision = lastHandoffDecision

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receiveSharedConversationAttachments(this, sharedAttachments, intent)
        receiveConversationNavigation(intent)
        val app = application as OpenAndroidIntelligenceApplication
        applySystemBarContrast(appearanceIsDark(app.appearancePreferences.settings.value))
        setContent { RemoteWorkbenchRoot(app, sharedAttachments, pendingReply, pendingHandoff) }
    }

}
