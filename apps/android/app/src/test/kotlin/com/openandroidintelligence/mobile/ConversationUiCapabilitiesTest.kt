package com.openandroidintelligence.mobile

import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 协商能力位在界面上的呈现规则。
 *
 * 关键要求是「未声明」与「声明了但没被同意」不能混为一谈：前者是双方都没提，
 * 后者是服务端明确不支持，用户看到的结论完全不同。
 */
class ConversationUiCapabilitiesTest {

    @Test
    fun theClosedSetIsExactlyTheContractEnum() {
        assertEquals(
            listOf(
                "agent-command-catalog-v1",
                "agent-command-new-v1",
                "agent-approval-cards-v1",
                "message-batches-v1",
                "newline-v1",
                "generation-cancel-v1",
                "conversation-mirror-v1",
                "attachment-status-v1",
                "conversation-management-v1",
            ),
            ConversationUiFeature.CLOSED_SET,
        )
    }

    @Test
    fun agreementDeclarationAndSilenceStayDistinguishable() {
        val capabilities = negotiatedConversationUi(
            agreed = setOf("agent-command-catalog-v1", "generation-cancel-v1"),
            requested = setOf("agent-command-catalog-v1", "message-batches-v1", "newline-v1"),
        )

        assertEquals(ConversationUiFeature.CLOSED_SET.size, capabilities.size)
        assertEquals(true, capabilities["agent-command-catalog-v1"])
        assertEquals(true, capabilities["generation-cancel-v1"])
        assertEquals("声明了但服务端没同意，必须如实标成不支持", false, capabilities["message-batches-v1"])
        assertEquals(false, capabilities["newline-v1"])
        assertNull("双方都没声明过，不能写成不支持", capabilities["attachment-status-v1"])
        assertNull(capabilities["conversation-mirror-v1"])
    }

    @Test
    fun statusLabelsSayWhatActuallyHappened() {
        assertEquals(UiR.string.conn_cap_enabled, conversationUiStatusLabel(true))
        assertEquals(UiR.string.conn_cap_unsupported, conversationUiStatusLabel(false))
        assertEquals(UiR.string.conn_cap_undeclared, conversationUiStatusLabel(null))
    }

    @Test
    fun notificationPushIsUnavailableWhileNoPushChannelIsWired() {
        val presentation = notificationPushPresentation(
            pushChannelWired = false,
            mirrorAgreed = true,
        )

        assertFalse(presentation.enabled)
        assertEquals(UiR.string.conn_push_channel_unavailable, presentation.supporting)
    }

    @Test
    fun notificationPushIsUnavailableWhenTheGatewayDidNotAgreeToMirrorConversations() {
        val undeclared = notificationPushPresentation(pushChannelWired = true, mirrorAgreed = null)
        assertFalse(undeclared.enabled)
        assertEquals(UiR.string.conn_push_mirror_undeclared, undeclared.supporting)

        val refused = notificationPushPresentation(pushChannelWired = true, mirrorAgreed = false)
        assertFalse(refused.enabled)
        assertEquals(UiR.string.conn_push_mirror_unsupported, refused.supporting)
    }
}
