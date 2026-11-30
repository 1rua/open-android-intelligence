package com.openandroidintelligence.assistant

import android.content.Intent
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 交接深链的构造与校验。
 *
 * 深链沿用主 App 既有的 `oai-reply://conversation/{profile}/{account}/{conversation}[/{agent}]`
 * 形状，同时带上助手会话和本次交接的标识。主工作台用这两个字段核对相同的交接请求。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantHandoffLinkTest {

    private fun link(
        conversationId: String? = "thread-9",
        agentId: String? = "agent-1",
        handoffId: String = "attempt-1",
    ): AssistantHandoffLink? = AssistantHandoffLink.from(
        profileId = "profile-1",
        accountId = "account-1",
        conversationId = conversationId,
        agentId = agentId,
        sessionToken = "session-1",
        handoffId = handoffId,
    )

    @Test
    fun theIntentUsesTheExistingReplyDeepLinkShape() {
        val intent = requireNotNull(link()).toIntent(RuntimeEnvironment.getApplication())

        assertEquals(ASSISTANT_REPLY_ACTION, intent.action)
        assertEquals("oai-reply", intent.data?.scheme)
        assertEquals("conversation", intent.data?.host)
        assertEquals(listOf("profile-1", "account-1", "thread-9", "agent-1"), intent.data?.pathSegments)
        assertEquals(
            "session-1",
            intent.getStringExtra(AssistantHandoffLink.EXTRA_SESSION_TOKEN),
        )
        assertEquals("attempt-1", intent.getStringExtra(AssistantHandoffKey.EXTRA_HANDOFF_ID))
        // 助理会话没有 Activity 栈：必须以 NEW_TASK 启动。
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(
            "com.openandroidintelligence.mobile.MainActivity",
            intent.component?.className,
        )
    }

    @Test
    fun aLinkWithoutAConversationKeepsOnlyTheSessionIdentity() {
        val intent = requireNotNull(link(conversationId = null, agentId = null))
            .toIntent(RuntimeEnvironment.getApplication())

        // 没有会话时不构造深链：主 App 会把它当成一条真实会话并打开别人的线程。
        assertNull(intent.data)
        assertEquals(ASSISTANT_REPLY_ACTION, intent.action)
        assertEquals("session-1", intent.getStringExtra(AssistantHandoffLink.EXTRA_SESSION_TOKEN))
    }

    @Test
    fun whitespaceOrPathSeparatorsInIdentityAreRejected() {
        assertNull(link(conversationId = " "))
        assertNull(link(conversationId = "thread/9"))
        assertNull(link(agentId = "a b"))
        assertNull(link(handoffId = " "))
        assertNull(
            AssistantHandoffLink.from(
                profileId = "",
                accountId = "account-1",
                conversationId = "thread-9",
                agentId = null,
                sessionToken = "session-1",
                handoffId = "attempt-1",
            ),
        )
    }

    @Test
    fun aValidLinkCarriesTheAgentOnlyWhenPresent() {
        val withoutAgent = requireNotNull(link(agentId = null))
        val intent = withoutAgent.toIntent(RuntimeEnvironment.getApplication())

        assertEquals(listOf("profile-1", "account-1", "thread-9"), intent.data?.pathSegments)
        assertNotNull(intent.getStringExtra(AssistantHandoffLink.EXTRA_SESSION_TOKEN))
    }
}
