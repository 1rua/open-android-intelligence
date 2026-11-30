package com.openandroidintelligence.mobile.assistant

import org.junit.Assert.*
import org.junit.Test

class AssistantClientScopeTest {
    @Test fun anAvailableAccountBindsWithoutAnyConsentStep() {
        val client = AssistantClientScope(null)
        assertFalse(client.canShare(null))
        assertFalse(client.canShare("account-a"))
        assertTrue(client.bind("account-a"))
        assertEquals("account-a",client.accountId)
        assertTrue(client.canShare("account-a"))
    }

    @Test fun anInitiallyUnboundClientBindsOnceTheSessionRestores() {
        val client = AssistantClientScope(null)
        assertFalse(client.bind(null))
        assertNull(client.accountId)
        assertFalse(client.canShare(null))
        assertTrue(client.bind("restored-account"))
        assertEquals("restored-account",client.accountId)
        assertTrue(client.canShare("restored-account"))
    }

    @Test fun anInitialAccountIdAloneGrantsNothingUntilTheClientBinds() {
        val client = AssistantClientScope("account-a")
        assertFalse(client.canShare("account-a"))
        assertTrue(client.bind("account-a"))
        assertTrue(client.canShare("account-a"))
    }

    @Test fun switchingAccountsInvalidatesTheBindingImmediately() {
        val client = AssistantClientScope(null)
        assertTrue(client.bind("account-a"))
        assertTrue(client.canShare("account-a"))
        assertTrue(client.accountChanged("account-b"))
        assertEquals("account-a",client.accountId)
        assertFalse(client.canShare("account-b"))
        // 失效之后旧账号也不能再复用，必须重新绑定。
        assertFalse(client.accountChanged("account-b"))
        assertFalse(client.canShare("account-a"))
        assertTrue(client.bind("account-b"))
        assertTrue(client.canShare("account-b"))
        assertFalse(client.canShare("account-a"))
    }

    @Test fun aCrossAccountRequestFailsClosedForEveryLaterCheck() {
        val client = AssistantClientScope(null)
        assertTrue(client.bind("account-a"))
        assertFalse(client.canShare("account-b"))
        assertFalse(client.canShare("account-a"))
        assertEquals("account-a",client.accountId)
        assertTrue(client.bind("account-a"))
        assertTrue(client.canShare("account-a"))
    }

    @Test fun aDisconnectedClientCannotReuseItsOldBinding() {
        val client = AssistantClientScope(null)
        assertTrue(client.bind("account-a"))
        assertTrue(client.canShare("account-a"))
        assertFalse(client.canShare(null))
        assertFalse(client.canShare("account-a"))
        assertFalse(client.accountChanged(null))
        assertTrue(client.bind("account-a"))
        assertTrue(client.canShare("account-a"))
    }

    @Test fun 身份暂缺保留会话且恢复同身份不轮换() {
        assertEquals(AssistantIdentityAction.WAIT, assistantIdentityAction("工作区甲", null))
        assertEquals(AssistantIdentityAction.KEEP, assistantIdentityAction("工作区甲", "工作区甲"))
        assertEquals(AssistantIdentityAction.KEEP, assistantIdentityAction(null, "工作区甲"))
    }

    @Test fun 已确认切换工作区必须轮换会话和指令凭据() {
        assertEquals(AssistantIdentityAction.ROTATE, assistantIdentityAction("工作区甲", "工作区乙"))
        assertFalse(assistantCommandAllowed("旧凭据", "新凭据"))
        assertTrue(assistantCommandAllowed("新凭据", "新凭据"))
        assertFalse(assistantCommandAllowed(null, "新凭据"))
    }

    @Test fun 交接回执只接受同一会话和同一次请求() {
        assertTrue(assistantHandoffMatches("会话甲", "请求甲", "会话甲", "请求甲"))
        assertFalse(assistantHandoffMatches("会话乙", "请求甲", "会话甲", "请求甲"))
        assertFalse(assistantHandoffMatches("会话甲", "请求乙", "会话甲", "请求甲"))
        assertFalse(assistantHandoffMatches(null, "请求甲", "会话甲", "请求甲"))
    }

}
