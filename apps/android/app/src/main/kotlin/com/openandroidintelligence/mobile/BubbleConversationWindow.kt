package com.openandroidintelligence.mobile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.mobile.assistant.AssistantConversationWorkspace
import com.openandroidintelligence.mobile.assistant.BUBBLE_SESSION_TOKEN_PREFIX
import kotlinx.coroutines.CancellationException

internal fun ReplyNotificationTarget.bubbleSessionToken() = BUBBLE_SESSION_TOKEN_PREFIX + identityKey()

/** 由真正持有控制器的工作区复核身份，避免工作区切换时借到其他账号的会话。 */
internal fun AssistantConversationWorkspace.openBubble(target: ReplyNotificationTarget): WorkbenchController? {
    if (!matches(target.profileId, target.accountId, target.agentId) || target.conversationId.isBlank()) return null
    val controller = try {
        open(target.bubbleSessionToken())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unavailable: IllegalStateException) {
        android.util.Log.w("RemoteRuntime", "BUBBLE_OPEN_FAILED:" + unavailable.javaClass.simpleName)
        return null
    }
    controller.openThread(target.conversationId)
    return controller
}

/** 系统气泡持有独立的工作台，旋转时保留用户当前打开的会话、草稿与附件。 */
internal class BubbleConversationWindow(private val savedState: SavedStateHandle) : ViewModel() {
    var controller by mutableStateOf<WorkbenchController?>(null)
        private set
    private var owner by mutableStateOf<Any?>(null)
    private var launchTarget by mutableStateOf<ReplyNotificationTarget?>(null)
    private var release: (WorkbenchController) -> Unit = {}

    fun bind(
        session: Any?,
        target: ReplyNotificationTarget?,
        open: (ReplyNotificationTarget) -> WorkbenchController?,
        release: (WorkbenchController) -> Unit,
    ) {
        if (controller != null && isBoundTo(session, target)) return
        releaseController()
        owner = session
        launchTarget = target
        this.release = release
        if (session == null || target == null) return
        val selected = restoredSelection(target)
        controller = open(target)?.also { active ->
            if (selected != null && selected != target.conversationId) active.openThread(selected)
        }
    }

    fun isBoundTo(session: Any?, target: ReplyNotificationTarget?): Boolean =
        owner == session && launchTarget == target

    /** 同一通知再次打开时回到通知目标，普通重组和配置变化不改变抽屉中的选择。 */
    fun reopenNotification(target: ReplyNotificationTarget?) {
        savedState.remove<String>(SELECTED)
        if (target != null && launchTarget == target) controller?.openThread(target.conversationId)
    }

    fun rememberSelection(current: WorkbenchController, conversationId: String?) {
        if (controller !== current || conversationId == null) return
        val target = launchTarget ?: return
        savedState[PROFILE] = target.profileId
        savedState[ACCOUNT] = target.accountId
        savedState[CONVERSATION] = target.conversationId
        savedState[AGENT] = target.agentId
        savedState[SELECTED] = conversationId
    }

    private fun restoredSelection(target: ReplyNotificationTarget): String? {
        if (savedState.get<String>(PROFILE) != target.profileId || savedState.get<String>(ACCOUNT) != target.accountId ||
            savedState.get<String>(CONVERSATION) != target.conversationId || savedState.get<String>(AGENT) != target.agentId
        ) return null
        return savedState.get<String>(SELECTED)?.takeIf(String::isNotBlank)
    }

    private fun releaseController() {
        controller?.let(release)
        controller = null
    }

    override fun onCleared() {
        releaseController()
    }

    private companion object {
        const val SELECTED = "bubbleSelectedConversation"
        const val PROFILE = "bubbleLaunchProfile"
        const val ACCOUNT = "bubbleLaunchAccount"
        const val CONVERSATION = "bubbleLaunchConversation"
        const val AGENT = "bubbleLaunchAgent"
    }
}
