package com.openandroidintelligence.mobile

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class NativeNotificationRoundsTest : NativeConversationNotificationFixture() {
    @Test fun `主动对账或新进展之后旧快照不能消耗下一次对账机会`() {
        val target = ReplyNotificationTarget("profile", "account", "conversation")
        accept(status("delivered", 1))
        coordinator.requestReconciliation()
        val beforeRequest = requireNotNull(coordinator.captureTimelineReconciliationFence(target))
        coordinator.requestReconciliation()
        assertFalse(coordinator.reconcileWithFence(beforeRequest, null, emptyList()))
        assertTrue(coordinator.hasPendingReconciliation())

        // 只推进会话修订，不再发主动请求。用可控时钟等到下次核对时间。
        val beforeEvent = requireNotNull(coordinator.captureTimelineReconciliationFence(target))
        accept(message("conversation.message.delta", "仍在生成", 2))
        clock += 15_000L
        assertTrue(coordinator.hasPendingReconciliation())
        assertFalse(coordinator.reconcileWithFence(beforeEvent, null, emptyList()))
        assertTrue(coordinator.hasPendingReconciliation())
        val session = coordinator.sessions.value.single()
        assertTrue(session.isRunning)
        assertEquals(NativeConversationStatus.RUNNING, session.status)

        // 同期有效快照可以领取机会，旧快照的拒绝不应影响它。
        val current = requireNotNull(coordinator.captureTimelineReconciliationFence(target))
        coordinator.reconcileWithFence(current, null, emptyList(), activityKnown = false)
        assertFalse(coordinator.hasPendingReconciliation())
    }

    @Test fun t3_01_DualEventStandardAndOutOfOrderCompleteCleanlyWithoutStuckRunning() {
        coordinator = coordinator()
        coordinator.bind("profile", "account")
        val target = ReplyNotificationTarget("profile", "account", "conversation")

        // 标准双事件顺序：delta -> completed -> status(COMPLETED)
        accept(status("delivered", 1, "gen-std"))
        clock += 50
        accept(message("conversation.message.delta", "流式生成中...", 1, "gen-std"))
        assertEquals(NativeConversationStatus.RUNNING, coordinator.sessions.value.single().status)

        clock += 50
        accept(message("conversation.message.completed", "标准顺序最终回复", 2, "gen-std"))
        clock += 10
        accept(status("completed", 3, "gen-std"))

        val afterStd = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.COMPLETED, afterStd.status)
        assertEquals("标准顺序最终回复", afterStd.latestReply)
        val stdAlerts = publications.filter { it.first.target == target && it.first.status == NativeConversationStatus.COMPLETED && it.second }
        assertEquals(1, stdAlerts.size)
        assertEquals("标准顺序最终回复", stdAlerts.single().first.latestReply)

        // 乱序到达：status(COMPLETED) 先到，completed 后到
        publications.clear()
        clock += 100
        accept(status("delivered", 10, "gen-ooo"))
        clock += 50
        accept(status("completed", 11, "gen-ooo"))
        clock += 10
        accept(message("conversation.message.completed", "乱序完整最终回复", 12, "gen-ooo"))

        val afterOoo = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.COMPLETED, afterOoo.status)
        assertEquals("乱序完整最终回复", afterOoo.latestReply)
        val oooAlerts = publications.filter { it.first.target == target && it.first.status == NativeConversationStatus.COMPLETED && it.second }
        assertEquals(1, oooAlerts.size)
        assertEquals("乱序完整最终回复", oooAlerts.single().first.latestReply)
    }

    @Test fun t3_02_MissingOrMismatchedGenerationIdsNeverLeaveGhostEmptyRounds() {
        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 场景 A：后端完全省略 generationId，且 DELIVERED 与 COMPLETED 携带的后端 messageId 不同（通过 clientMessageId 对齐）
        accept(status("delivered", 1, generation = null, messageId = "tmp-u1", clientMessageId = "cid-missing"))
        accept(message("conversation.message.delta", "流式碎片", 1, generation = null))
        accept(message("conversation.message.completed", "缺失generationId的最终回复", 2, generation = null))
        accept(status("completed", 3, generation = null, messageId = "srv-u1", clientMessageId = "cid-missing"))

        val afterMissing = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.COMPLETED, afterMissing.status)
        assertEquals("缺失generationId的最终回复", afterMissing.latestReply)
        assertEquals(1, publications.count { it.first.status == NativeConversationStatus.COMPLETED && it.second })

        // 场景 B：仅回复缺失 generationId（status 带 gen-only，reply 省略 generationId）
        publications.clear()
        clock += 50
        accept(status("delivered", 10, generation = "gen-only", messageId = "u2", clientMessageId = "cid-half"))
        accept(message("conversation.message.completed", "单边省略generationId最终回复", 11, generation = null))
        accept(status("completed", 12, generation = "gen-only", messageId = "u2", clientMessageId = "cid-half"))

        val afterHalfMissing = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.COMPLETED, afterHalfMissing.status)
        assertEquals("单边省略generationId最终回复", afterHalfMissing.latestReply)
        assertEquals(1, publications.count { it.first.status == NativeConversationStatus.COMPLETED && it.second })

        // 场景 C：两类事件携带不同的 generationId（如本地预生成 req-turn 与服务端 turn-real）
        publications.clear()
        clock += 50
        accept(status("queued", 20, generation = "req-turn", messageId = "u3", clientMessageId = "cid-mismatch"))
        accept(message("conversation.message.delta", "跨ID流式片段", 21, generation = "turn-real")
            ?.copy(resolvedGenerationId = "req-turn"))
        accept(message("conversation.message.completed", "跨generationId最终回复", 22, generation = "turn-real")
            ?.copy(resolvedGenerationId = "req-turn"))
        accept(status("completed", 23, generation = "turn-real", messageId = "srv-u3", clientMessageId = "cid-mismatch"))

        val afterMismatch = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.COMPLETED, afterMismatch.status)
        assertEquals("跨generationId最终回复", afterMismatch.latestReply)
        assertEquals(1, publications.count { it.first.status == NativeConversationStatus.COMPLETED && it.second })

        // 场景 D：无 resolvedGenerationId 提示时，queued(req-raw) -> completed(turn-raw) -> status(completed, req-raw)
        publications.clear()
        clock += 50
        accept(status("delivered", 30, generation = "req-raw", messageId = "u4", clientMessageId = "cid-raw"))
        accept(message("conversation.message.completed", "未带别名的跨ID最终回复", 31, generation = "turn-raw"))
        accept(status("completed", 32, generation = "req-raw", messageId = "srv-u4", clientMessageId = "cid-raw"))

        val afterRawMismatch = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.COMPLETED, afterRawMismatch.status)
        assertEquals("未带别名的跨ID最终回复", afterRawMismatch.latestReply)
        assertEquals(1, publications.count { it.first.status == NativeConversationStatus.COMPLETED && it.second })
    }

    @Test fun t3_03_TerminalBarrierBlocksLaggingReconcileAndReconnectReplay() {
        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 先在 RUNNING 状态抓取一个尚未过期的 reconcile 请求
        accept(status("queued", 1, generation = "gen-barrier", messageId = "u1", clientMessageId = "cid-barrier"))
        coordinator.requestReconciliation()
        val staleRequest = coordinator.reconciliationRequests().single()

        // 对话完成并持久化终态
        clock += 50
        accept(message("conversation.message.completed", "已终结的最终答案", 2, generation = "gen-barrier"))
        accept(status("completed", 3, generation = "gen-barrier", messageId = "u1", clientMessageId = "cid-barrier"))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)
        val completedPubCount = publications.size

        // 1. 滞后的 reconcile 带着 running 快照返回：必须被单调终态屏障拦截
        assertFalse(coordinator.reconcile(staleRequest, "gen-barrier" to "running", emptyList()))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)
        assertEquals("已终结的最终答案", coordinator.sessions.value.single().latestReply)
        assertEquals(completedPubCount, publications.size)

        // 2. 重连回放同一轮次的旧事件（delta / queued / delivered）：绝不可复活进度态或清空回复
        clock += 50
        accept(message("conversation.message.delta", "旧流式重放", 1, generation = "gen-barrier"))
        accept(status("queued", 1, generation = "gen-barrier", messageId = "u1", clientMessageId = "cid-barrier"))
        accept(status("delivered", 2, generation = "gen-barrier", messageId = "u1", clientMessageId = "cid-barrier"))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)
        assertEquals("已终结的最终答案", coordinator.sessions.value.single().latestReply)
        assertEquals(completedPubCount, publications.size)

        // 3. 即使期间断线标记也不会把已终结会话拉回 DISCONNECTED，且重连后未知旧 running 快照不复活已终结会话
        coordinator.disconnect()
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)
    }

    @Test fun t3_04_DisconnectionFollowedByLaggingReconcileCannotResurrectTerminalRound() {
        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 先启动轮次，断线后收到 DISCONNECTED 态下的 reconcile 请求，接着终态补齐
        accept(status("queued", 1, generation = "gen-disc", messageId = "u1", clientMessageId = "cid-disc"))
        coordinator.disconnect()
        assertEquals(NativeConversationStatus.DISCONNECTED, coordinator.sessions.value.single().status)

        // 轮次已拿到终态消息与完成事件（比如恢复窗口内到达）
        accept(message("conversation.message.completed", "断线前完成的回答", 2, generation = "gen-disc"))
        accept(status("completed", 3, generation = "gen-disc", messageId = "u1", clientMessageId = "cid-disc"))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)

        // 若构造对同一轮次仍声称 running 的滞后快照请求，也绝不可覆盖终态
        val fakeLaggingRequest = NotificationReconciliationRequest(
            session = coordinator.sessions.value.single().copy(status = NativeConversationStatus.DISCONNECTED),
            revision = 999L,
        )
        assertFalse(coordinator.reconcile(fakeLaggingRequest, "gen-disc" to "running", emptyList()))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)
        assertEquals("断线前完成的回答", coordinator.sessions.value.single().latestReply)
    }

    @Test fun t3_05_ConsecutiveTurnsCleanlyRestartAndExitWithoutLeakingPreviousReply() {
        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 第 1 轮完成
        accept(status("delivered", 1, "gen-turn-1", messageId = "u1", clientMessageId = "cid-1"))
        accept(message("conversation.message.completed", "第一轮结果", 2, "gen-turn-1", messageId = "r1"))
        accept(status("completed", 3, "gen-turn-1", messageId = "u1", clientMessageId = "cid-1"))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)
        assertEquals("第一轮结果", coordinator.sessions.value.single().latestReply)

        // 同一会话发起第 2 轮提问：必须以新轮次重新进入 QUEUED/RUNNING 且清空上一轮文本残留
        clock += 100
        accept(status("queued", 10, "gen-turn-2", messageId = "u2", clientMessageId = "cid-2"))
        val turn2Queued = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.QUEUED, turn2Queued.status)
        assertEquals("gen-turn-2", turn2Queued.generationId)
        assertEquals("", turn2Queued.latestReply)

        // 第 2 轮流式与终态
        accept(message("conversation.message.delta", "第二轮流式", 11, "gen-turn-2", messageId = "r2"))
        assertEquals(NativeConversationStatus.RUNNING, coordinator.sessions.value.single().status)
        assertEquals("第二轮流式", coordinator.sessions.value.single().latestReply)

        accept(message("conversation.message.completed", "第二轮最终答案", 12, "gen-turn-2", messageId = "r2"))
        accept(status("completed", 13, "gen-turn-2", messageId = "u2", clientMessageId = "cid-2"))
        val turn2Completed = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.COMPLETED, turn2Completed.status)
        assertEquals("第二轮最终答案", turn2Completed.latestReply)
        assertEquals(2, publications.count { it.first.status == NativeConversationStatus.COMPLETED && it.second })
    }

    @Test fun t3_06_CrossKeyDeltaThenStateFirstCompletedDoesNotResurrectRunningWhenFinalBodyArrives() {
        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 1. status(delivered, req) -> delta(req) -> status(completed, req) -> completed(turn)
        accept(status("delivered", 1, generation = "req-cross", messageId = "u1", clientMessageId = "cid-cross"))
        accept(message("conversation.message.delta", "流式半截文本", 1, generation = "req-cross", messageId = "r-cross"))
        accept(status("completed", 2, generation = "req-cross", messageId = "u1", clientMessageId = "cid-cross"))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)

        accept(message("conversation.message.completed", "迟到不同key最终回复", 3, generation = "turn-cross", messageId = "r-cross"))
        val afterCross = coordinator.sessions.value.single()
        assertEquals("跨key终稿绝不能复活成 RUNNING", NativeConversationStatus.COMPLETED, afterCross.status)
        assertFalse(afterCross.isRunning)
        assertEquals("迟到不同key最终回复", afterCross.latestReply)
        assertEquals(1, publications.count { it.first.status == NativeConversationStatus.COMPLETED && it.second })

        // 2. delta(req2) -> completed(turn2,同messageId) -> status(completed, req2)
        publications.clear()
        clock += 50
        accept(message("conversation.message.delta", "无状态流式片段", 10, generation = "req-same-msg", messageId = "r-same"))
        accept(message("conversation.message.completed", "同消息跨key最终正文", 11, generation = "turn-same-msg", messageId = "r-same"))
        accept(status("completed", 12, generation = "req-same-msg", messageId = "u2", clientMessageId = "cid-same-msg"))
        val afterSameMsg = coordinator.sessions.value.single()
        assertEquals(NativeConversationStatus.COMPLETED, afterSameMsg.status)
        assertEquals("同消息跨key最终正文", afterSameMsg.latestReply)
        assertEquals(1, publications.count { it.first.status == NativeConversationStatus.COMPLETED && it.second })
    }

    @Test fun t3_07_ClockSkewAndSameMillisecondConcurrentRoundArePreserved() {
        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 第 1 轮在本地较大时间戳完成
        val serverBase = clock - 1_000L
        accept(notificationFact("profile", "account", "ev-clk-1", clock, "conversation.message.status",
            """{"conversationId":"conversation","messageId":"u1","clientMessageId":"c1","generationId":"g1","status":"delivered","revision":1}"""))
        accept(notificationFact("profile", "account", "ev-clk-2", clock + 50, "conversation.message.completed",
            """{"conversationId":"conversation","messageId":"r1","generationId":"g1","sender":"assistant","parts":[{"type":"text","text":"轮1结果"}],"revision":2}"""))
        accept(notificationFact("profile", "account", "ev-clk-3", clock + 100, "conversation.message.status",
            """{"conversationId":"conversation","messageId":"u1","clientMessageId":"c1","generationId":"g1","status":"completed","revision":3}"""))

        // 第 2 轮来自远端服务端较早时钟的新轮次，绝不能被 staleUnknownRound / staleReopen 误丢
        accept(notificationFact("profile", "account", "ev-clk-4", serverBase, "conversation.message.status",
            """{"conversationId":"conversation","messageId":"u2","clientMessageId":"c2","generationId":"g2-skew","status":"queued","revision":1}"""))
        assertEquals(NativeConversationStatus.QUEUED, coordinator.sessions.value.single().status)
        assertEquals("g2-skew", coordinator.sessions.value.single().generationId)

        // 同毫秒并发新轮次在旧轮完成时绝不能被 withRemainingRounds 误删
        val concurrentTs = clock + 200
        accept(notificationFact("profile", "account", "ev-clk-4b", concurrentTs, "conversation.message.delta",
            """{"conversationId":"conversation","messageId":"r2","generationId":"g2-skew","sender":"assistant","parts":[{"type":"text","text":"轮2进行中"}],"revision":1}"""))
        accept(notificationFact("profile", "account", "ev-clk-5", concurrentTs, "conversation.message.delta",
            """{"conversationId":"conversation","messageId":"r3","generationId":"g3-same-ms","sender":"assistant","parts":[{"type":"text","text":"同毫秒并发正文"}],"revision":1}"""))
        accept(notificationFact("profile", "account", "ev-clk-6", concurrentTs, "conversation.message.status",
            """{"conversationId":"conversation","messageId":"u2","clientMessageId":"c2","generationId":"g2-skew","status":"completed","revision":2}"""))
        val remaining = coordinator.sessions.value.single()
        assertEquals("g3-same-ms", remaining.generationId)
        assertEquals(NativeConversationStatus.RUNNING, remaining.status)
        assertEquals("同毫秒并发正文", remaining.latestReply)
    }

    @Test fun t3_08_EmptyPreviousCompletionDoesNotSwallowNewTurnStartingWithBodyAndUpgradedFenceHolds() {
        val prefs = replyCompletionPreferences(context, "profile", "account")
        val target = ReplyNotificationTarget("profile", "account", "conversation")
        val legacyOldDigest = replyDigest("legacy\u0000${target.identityKey()}\u0000u-legacy-old\u0000cid-legacy-old")
        prefs.edit().putLong("realtime.terminal.$legacyOldDigest", clock - 1_000L).commit()

        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 1. 升级前已终结的 legacy 轮次在重放时不得重新进入 RUNNING
        accept(status("delivered", 1, generation = null, messageId = "u-legacy-old", clientMessageId = "cid-legacy-old"))
        assertTrue(coordinator.sessions.value.isEmpty())

        // 2. 第 1 轮以无正文终态结束，随后第 2 轮直接先来 REPLY_COMPLETED 再来 status(COMPLETED)：不得并入第 1 轮
        accept(status("delivered", 2, generation = "turn-empty", messageId = "u1", clientMessageId = "cid-1"))
        accept(status("completed", 3, generation = "turn-empty", messageId = "u1", clientMessageId = "cid-1"))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)

        clock += 50
        accept(message("conversation.message.completed", "新轮次直达正文", 4, generation = "turn-new", messageId = "r-new"))
        assertEquals("turn-new", coordinator.sessions.value.single().generationId)
        accept(status("completed", 5, generation = "turn-new", messageId = "u2", clientMessageId = "cid-2"))
        val finalSession = coordinator.sessions.value.single()
        assertEquals("turn-new", finalSession.generationId)
        assertEquals(NativeConversationStatus.COMPLETED, finalSession.status)
        assertEquals("新轮次直达正文", finalSession.latestReply)
        assertEquals(1, publications.count { it.first.generationId == "turn-new" && it.second })
    }

    @Test fun unmatchedLegacyCompletionStaysOnOwnRoundAndDoesNotCloseActiveLegacyTurn() {
        val target = ReplyNotificationTarget("profile", "account", "conversation")
        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 先发起 Turn B（尚未流式输出正文）
        accept(status("queued", 10, generation = null, messageId = "user-B", clientMessageId = "client-B"))
        assertTrue(coordinator.sessions.value.single().isRunning)

        // Turn A 迟到的未匹配 COMPLETED（无 generationId 且消息标识完全不属于 B）绝不能关闭 B 或落盘 B 的终态围栏
        accept(status("completed", 11, generation = null, messageId = "user-A", clientMessageId = "client-A"))
        val afterTurnA = coordinator.sessions.value.single()
        assertTrue("未匹配的旧轮次 COMPLETED 不得终止当前活跃 Turn B", afterTurnA.isRunning)
        assertEquals(0, publications.count { it.second })

        // 再发带明确正文与 clientMessageId 的 Turn B-2，验证有正文与不同 clientMessageId 场景同样不被 Turn A-2 提前终结
        accept(status("delivered", 20, generation = null, messageId = "user-B2", clientMessageId = "client-B2"))
        accept(message("conversation.message.delta", "Turn B2 流式思考", 21, generation = null))
        accept(status("completed", 22, generation = null, messageId = "user-A2", clientMessageId = "client-A2"))
        val stillRunningB2 = coordinator.sessions.value.single()
        assertTrue(stillRunningB2.isRunning)
        assertEquals("Turn B2 流式思考", stillRunningB2.latestReply)
        assertEquals(0, publications.count { it.second })

        // Turn B2 自身完成正文与匹配 COMPLETED 到达后，应干净退出并触发 1 次通知
        accept(message("conversation.message.completed", "Turn B2 最终回复", 23, generation = null))
        accept(status("completed", 24, generation = null, messageId = "user-B2", clientMessageId = "client-B2"))
        val done = coordinator.sessions.value.single()
        assertFalse(done.isRunning)
        assertEquals(NativeConversationStatus.COMPLETED, done.status)
        assertEquals("Turn B2 最终回复", done.latestReply)
        assertEquals(1, publications.count { it.first.status == NativeConversationStatus.COMPLETED && it.second })
        assertTrue(replyCompletionPreferences(context, "profile", "account").contains(
            "realtime.terminal." + replyDigest("legacy\u0000${target.identityKey()}\u0000client-B2")))
    }

    @Test fun reconciliationRequestsFilterByAgentBeforeBatchAndUnknownActivityPreservesRunning() {
        coordinator = NativeConversationNotifications(
            context,
            scope,
            { session, alert -> publications += session to alert },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        // 先在其他端点制造 10 个已到期的 RUNNING 会话（超过单批 8 条上限），再到选中端点创建 1 个会话
        for (i in 1..10) {
            accept(notificationFact("profile", "account", "other-ev-$i", clock, "conversation.message.status",
                """{"agentId":"other-agent","conversationId":"conv-other-$i","messageId":"u-$i","clientMessageId":"c-$i","generationId":"g-$i","status":"delivered","revision":1,"errorCode":null}"""))
        }
        accept(notificationFact("profile", "account", "sel-ev", clock, "conversation.message.status",
            """{"agentId":"selected-agent","conversationId":"conv-selected","messageId":"u-sel","clientMessageId":"c-sel","generationId":"g-sel","status":"delivered","revision":1,"errorCode":null}"""))

        clock += 20_000L
        val selectedBatch = coordinator.reconciliationRequests("selected-agent")
        assertEquals(1, selectedBatch.size)
        assertEquals("conv-selected", selectedBatch.single().session.target.conversationId)

        // 其他端点的配额/下次重试时间未被 selected-agent 的批次消耗
        val otherBatch = coordinator.reconciliationRequests("other-agent")
        assertEquals(8, otherBatch.size)

        // 当快照缺少活跃轮次元数据（activityKnown=false）且仅传 null 时，进行中会话必须保持 RUNNING 且不落盘终态围栏
        val req = selectedBatch.single()
        assertTrue(coordinator.reconcile(req, null, emptyList(), activityKnown = false))
        val selectedSession = coordinator.sessions.value.first { it.target.conversationId == "conv-selected" }
        assertTrue(selectedSession.isRunning)
        assertEquals(NativeConversationStatus.RUNNING, selectedSession.status)
        val durable = replyDigest("${selectedSession.target.identityKey()}\u0000g-sel")
        assertFalse(replyCompletionPreferences(context, "profile", "account").contains("realtime.terminal.$durable"))
    }

    @Test fun `超慢时间线快照跨周期返回时因对账尝试序号推进不得误吞下一周期配额`() {
        accept(status("delivered", 1, generation = "slow-turn"))
        val target = coordinator.sessions.value.single().target
        // 第 1 个 15s 周期到期：捕获非消耗性时间线围栏（attemptSequence = 0），但不推进 requestEpoch 或 revision。
        clock += 15_000L
        val staleFence = requireNotNull(coordinator.captureTimelineReconciliationFence(target))

        // 期间另一路径执行了一轮对账（attemptSequence 推进至 1），远端返回 activityKnown=false 未改 revision。
        val midReq = coordinator.reconciliationRequests().single()
        assertTrue(coordinator.reconcile(midReq, currentGeneration = null, messages = emptyList(), activityKnown = false))

        // 又过 15s 进入下一对账周期：未调 requestReconciliation（requestEpoch 未变）且 revision 未变，
        // 迟到的旧快照仍必须被 attemptSequence 围栏拒绝，且保留本周期对账资格。
        clock += 15_000L
        assertTrue(coordinator.hasPendingReconciliation())
        assertFalse(coordinator.reconcileWithFence(staleFence, currentGeneration = null, messages = emptyList(), activityKnown = true))
        assertTrue("旧快照被拒绝后不得消耗下一周期对账配额", coordinator.hasPendingReconciliation())
        assertEquals(NativeConversationStatus.RUNNING, coordinator.sessions.value.single().status)
    }
}
