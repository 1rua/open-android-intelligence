package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineReconciliationTest {
    private val thread = ConversationId("chat")
    private val question = listOf(MessagePart.Text("Question"))
    private val read = NativeExecutionStep("read", "start", "read", "{}")

    @Test fun `迟到的播报或无标记快照独立补证附件和工具但保留已确认的终答`() {
        val answer = reply("Answer", "turn", 2).copy(replyPhase = ReplyPhase.FINAL)
        val attachment = MessagePart.Attachment(AttachmentDraftId("photo"), "photo.png", "image/png")
        for (phase in listOf(ReplyPhase.PROGRESS, ReplyPhase.UNKNOWN)) {
            val snapshot = answer.copy(parts = listOf(MessagePart.Text("Progress"), attachment),
                executionSteps = listOf(read), historySequence = 9, replyPhase = phase)
            val updated = snapshot.retainingReplyEvidence(answer)
            assertEquals(answer.parts + attachment, updated.parts)
            assertEquals(listOf(read), updated.executionSteps)
            assertEquals(9L, updated.historySequence)
            assertEquals(ReplyPhase.FINAL, updated.replyPhase)
            val redacted = snapshot.copy(parts = listOf(attachment), hasHiddenBodyBlocks = true).retainingReplyEvidence(answer)
            assertEquals(listOf(attachment), redacted.parts)
            val late = snapshot.copy(parts = listOf(MessagePart.Text("Progress"))).retainingReplyEvidence(redacted)
            assertEquals(listOf(attachment), late.parts)
        }
    }

    @Test fun `流式终答接收无标记续文且显式终答仍能更新已确认正文`() {
        val partial = reply("First", "turn", 2).copy(replyPhase = ReplyPhase.FINAL, state = "STREAMING")
        val completed = partial.copy(parts = listOf(MessagePart.Text("First part")), replyPhase = ReplyPhase.UNKNOWN,
            state = "CONFIRMED").retainingReplyEvidence(partial)
        assertEquals(listOf(MessagePart.Text("First part")), completed.parts)
        assertEquals(ReplyPhase.FINAL, completed.replyPhase)
        val correction = completed.copy(parts = listOf(MessagePart.Text("Corrected")))
        assertEquals(correction, correction.retainingReplyEvidence(completed))
    }

    @Test fun `归档序号优先于墙钟且实时增量跟在该轮最后一行`() {
        val start = reply("start", "a", 4).copy(historySequence = 1, timestamp = 0)
        val tail = reply("tail", "a", 5).copy(historySequence = 4, timestamp = 300)
        val next = reply("next", "b", 6).copy(historySequence = 7, timestamp = 10)
        val live = reply("live", "a", 1)
        val fresh = reply("fresh", "c", 2)
        val mixed = listOf(next, fresh, tail, live, start)
        val ordered = mixed.inTimelineOrder()
        assertEquals(listOf(start, tail, live, next, fresh), ordered)
        assertEquals(ordered, ordered.inTimelineOrder())
        val later = fresh.copy(id = "later", timestamp = 3, orderSequence = 1)
        val same = fresh.copy(id = "same", orderSequence = 3)
        assertEquals(listOf(fresh, same, later), listOf(later, same, fresh).inTimelineOrder())
    }

    @Test fun `模拟宿主仅归档回复时本机时钟领先的提问仍排在回复前`() {
        val sent = atom("cm_e2e").copy(generationId = "turn-1", parts = listOf(MessagePart.Text("Hello OAI E2E")))
        val answer = reply("E2E_PONG: <device_context>...</device_context>\n\nHello OAI E2E", "turn-1", 3).copy(
            id = "assistant-e2e-session-1-1", historySequence = 3, localPlaceholder = false,
        )
        val ordered = mergeLocalSendAtoms(listOf(answer), listOf(sent))
        assertEquals(listOf("cm_e2e", answer.id), ordered.map { it.id })
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `归档缺少到达序号或仅有占位序号时带序号的提问排在本轮开头`() {
        val previous = reply("previous", "old", 1).saved(1, "old")
        val prompt = archivedUser(2).copy(sender = "human", historySequence = null, orderSequence = 2)
        val progress = reply("progress", "saved", 1).copy(historySequence = 3)
        val answer = reply("answer", "saved", 4).saved(4).copy(orderSequence = null)
        val ordered = listOf(answer, prompt, previous, progress).inTimelineOrder()
        assertEquals(listOf(previous, prompt, progress, answer), ordered)
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `已有归档提问时按到达序插入引导且无序号引导留在轮尾`() {
        val prompt = archivedUser(1).copy(sender = "client", orderSequence = 1)
        val answer = reply("answer", "saved", 3).saved(3)
        val steer = archivedUser(2).copy(historySequence = null, orderSequence = 2)
        val tail = archivedUser(4).copy(historySequence = null)
        val ordered = listOf(tail, answer, steer, prompt).inTimelineOrder()
        assertEquals(listOf(prompt, steer, answer, tail), ordered)
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `同轮两次本地发送只把首次提问放到归档回复之前`() {
        val prompt = archivedUser(1).copy(historySequence = null, timestamp = 100)
        val steer = archivedUser(3).copy(historySequence = null, timestamp = 101)
        val answer = reply("answer", "saved", 2).saved(2)
        val ordered = listOf(steer, answer, prompt).inTimelineOrder()
        assertEquals(listOf(prompt, answer, steer), ordered)
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `已知归档进展先于用户引导时不能把引导当作首问`() {
        val progress = reply("progress", "saved", 1).saved(1)
        val steer = archivedUser(2).copy(historySequence = null, orderSequence = 2)
        val answer = reply("answer", "saved", 3).saved(3)
        val ordered = listOf(answer, steer, progress).inTimelineOrder()
        assertEquals(listOf(progress, steer, answer), ordered)
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `共享归档间隙先接上轮尾行再放本轮提问和实时进展`() {
        val previous = reply("previous", "old", 1).saved(1, "old")
        val tail = reply("tail", "old", 2).copy(timestamp = 300)
        val prompt = archivedUser(2).copy(historySequence = null, timestamp = 100)
        val progress = reply("progress", "saved", 3)
        val answer = reply("answer", "saved", 4).saved(4)
        val ordered = listOf(previous, tail, prompt, progress, answer).inTimelineOrder()
        assertEquals(listOf(previous, tail, prompt, progress, answer), ordered)
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `同轮按序交换实时行后同一时间的无序号行不再漂移`() {
        val answer = reply("answer", "live", 3).copy(timestamp = 1, localPlaceholder = false)
        val note = reply("note", "live", 1).copy(orderSequence = null)
        val prompt = archivedUser(1, "live").copy(historySequence = null, orderSequence = 1)
        val ordered = listOf(answer, note, prompt).inTimelineOrder()
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `同轮同序同时间的提问移至归档前后其余实时行顺序稳定`() {
        val note = reply("note", "saved", 2).copy(orderSequence = null)
        val progress = reply("progress", "saved", 2).copy(orderSequence = 0)
        val steer = archivedUser(2).copy(historySequence = null, timestamp = 1, orderSequence = 1, localPlaceholder = true)
        val prompt = archivedUser(1).copy(historySequence = null, timestamp = 2, orderSequence = 0)
        val answer = reply("answer", "saved", 1).copy(historySequence = 2)
        val ordered = listOf(note, progress, steer, prompt, answer).inTimelineOrder()
        assertEquals(listOf(prompt, answer), ordered.take(2))
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `空白轮次不能认领归档位置且同时间不同轮次保留输入顺序`() {
        val first = reply("first", "z", 1)
        val second = reply("second", "a", 1)
        val unknown = archivedUser(2, "").copy(historySequence = null)
        val history = reply("archive", "", 3).saved(3, "")
        val ordered = listOf(first, second, unknown, history).inTimelineOrder()
        assertEquals(listOf(history, first, second, unknown), ordered)
        assertEquals(ordered, ordered.inTimelineOrder())
    }

    @Test fun `旧轮补页不能越过已有归档行拆散同轮实时增量`() {
        val first = reply("first", "current", 1).copy(historySequence = 10)
        val tail = reply("tail", "current", 2)
        val old = reply("old", "previous", 3).copy(historySequence = 2)
        val olderTail = reply("older-tail", "previous", 4).copy(historySequence = 7)
        val rows = listOf(first, tail, old, olderTail).inTimelineOrder()
        assertEquals(listOf("old", "older-tail", "first", "tail"), rows.map { it.id })
        assertEquals(rows, rows.inTimelineOrder())
    }

    @Test fun `纯文字播报在归档时保留提问前的位置及后续终答附件`() {
        val before = reply("progress", "live", 1).copy(replyPhase = ReplyPhase.PROGRESS, endsExecutionSegment = true)
        val answer = reply("result", "live", 2).copy(executionSteps = listOf(read))
        val attachment = MessagePart.Attachment(AttachmentDraftId("image"), "result.png", "image/png")
        val archive = listOf(
            archivedUser(1),
            before.saved(2),
            reply("tool", "saved", 3).copy(parts = emptyList(), executionSteps = listOf(read)).saved(3),
            answer.saved(4).copy(executionSteps = emptyList(), replyPhase = ReplyPhase.FINAL, parts = answer.parts + attachment),
        )
        val rows = mergeLocalSendAtoms(listOf(before, answer) + archive, listOf(atom("live")), completeHistory = true)
        assertEquals(listOf("live", "progress", "result"), rows.map { it.id })
        assertEquals(listOf(false, true, false), rows.map { it.endsExecutionSegment })
        assertEquals(listOf(read.stepId), rows.last().executionSteps.map { it.stepId })
        assertEquals(answer.parts + attachment, rows.last().parts)
        assertEquals(ReplyPhase.FINAL, rows.last().replyPhase)
    }

    @Test fun `同一历史边界下先后派发的相同输入分别对应各自归档`() {
        val one = reply("first", "a", 1)
        val two = reply("second", "b", 2)
        val archive = listOf(archivedUser(1), one.saved(2), archivedUser(5, "next"), two.saved(6, "next"))
        val rows = mergeLocalSendAtoms(listOf(one, two) + archive, listOf(atom("a"), atom("b")), completeHistory = true)
        assertEquals(listOf("a", "first", "b", "second"), rows.map { it.id })
        assertEquals(listOf(1L, 2L, 5L, 6L), rows.map { it.historySequence })
        val overlap = mergeLocalSendAtoms(rows + archive, listOf(atom("a"), atom("b")), completeHistory = true)
        assertEquals(rows, overlap)
    }

    @Test fun `多端出现同文同答或发送边界缺失时不猜测归属`() {
        val live = reply("same", "a", 1)
        val archive = listOf(archivedUser(1), live.saved(2), archivedUser(5, "next"), live.saved(6, "next"))
        val conflicts = mergeLocalSendAtoms(listOf(live) + archive, listOf(atom("a")), completeHistory = true)
        assertEquals(3, conflicts.count { it.sender == "user" })
        val unknown = mergeLocalSendAtoms(listOf(live) + archive.take(2), listOf(atom("a").copy(sentAfterSequence = null)))
        assertEquals(2, unknown.count { it.sender == "user" })
    }

    @Test fun `前一轮已对账的回复仍是跨页续发的可见边界`() {
        val first = atom("first").copy(submissionState = LocalSubmissionState.ACCEPTED)
        val one = reply("答", "first", 1).copy(id = "remote-acp-stream:first")
        val prior = archivedUser(2, "1").copy(id = "antigravity-history:chat:2")
        val mirror = mergeLocalSendAtoms(listOf(prior, one.saved(3, "1"), one), listOf(first), completeHistory = true)
        assertEquals(listOf(prior.id, one.id), mirror.map { it.id })
        val second = atom("second").copy(submissionState = LocalSubmissionState.ACCEPTED, sentAfterSequence = 3)
        val two = one.copy(id = "remote-acp-stream:second", generationId = "second")
        val prompt = archivedUser(8, "2").copy(id = "antigravity-history:chat:8")
        val sent = listOf(first, second)
        val workbench = mergeLocalSendAtoms(mirror + listOf(prompt, two.saved(9, "2"), two), sent)
        assertEquals(listOf(prior.id, one.id, prompt.id, two.id), workbench.map { it.id })
        assertEquals(listOf(2L, 3L, 8L, 9L), workbench.map { it.historySequence })
        assertEquals(sent.map { it.clientMessageId }, workbench.filter { it.sender == "user" }.map { it.clientMessageId })
        val again = mergeLocalSendAtoms(workbench, sent)
        assertEquals(listOf(prior.id, one.id, prompt.id, two.id), again.map { it.id })
        assertEquals(listOf(2L, 3L, 8L, 9L), again.map { it.historySequence })
    }

    @Test fun `已保存空历史之后的不完整归档保留其他设备同文末尾提问`() {
        val sent = atom("a").copy(submissionState = LocalSubmissionState.ACCEPTED)
        val live = reply("样例回答", "a", 1).copy(id = "remote-acp-stream:reply", state = "CONFIRMED")
        val other = archivedUser(13, "another-turn").copy(id = "opencode-history:chat:13")
        val rows = mergeLocalSendAtoms(listOf(live, other), listOf(sent), completeHistory = false)
        assertEquals(setOf(sent.clientMessageId.value, other.id), rows.filter { it.sender == "user" }.map { it.id }.toSet())
        assertEquals(null, rows.single { it.id == other.id }.clientMessageId)
        val onlyPrompt = mergeLocalSendAtoms(listOf(other), listOf(sent.copy(generationId = "request:a")), completeHistory = false)
        assertEquals(setOf(sent.clientMessageId.value, other.id), onlyPrompt.map { it.id }.toSet())
        assertEquals(null, onlyPrompt.single { it.id == other.id }.clientMessageId)
    }

    @Test fun `空历史已过期时以当前回复派发前的可见归档尾序核对末轮提问`() {
        val sent = atom("b").copy(submissionState = LocalSubmissionState.ACCEPTED)
        val prior = reply("上轮答", "1", 1).saved(3, "1")
        val prompt = archivedUser(8, "2").copy(id = "opencode-history:chat:8")
        val live = reply("本轮答", "b", 1).copy(id = "remote-acp-stream:b", state = "CONFIRMED", sentAfterSequence = 3)
        val rows = mergeLocalSendAtoms(listOf(prior, prompt, live), listOf(sent))
        assertEquals(listOf(prior.id, prompt.id, live.id), rows.map { it.id })
        assertEquals(sent.clientMessageId, rows[1].clientMessageId)
        val missing = mergeLocalSendAtoms(listOf(prompt, live), listOf(sent))
        assertEquals(2, missing.count { it.sender == "user" })
    }

    @Test fun `重复对账时迟到的归档答复跟随已认领的同轮提问`() {
        val request = atom("b").copy(submissionState = LocalSubmissionState.ACCEPTED, sentAfterSequence = 3)
        val prior = reply("上轮答", "1", 1).saved(3, "1")
        val prompt = archivedUser(8, "2").copy(id = "antigravity-history:chat:8")
        val live = reply("本轮答", "b", 1).copy(id = "remote-acp-stream:b")
        val sent = listOf(request)
        val opened = mergeLocalSendAtoms(listOf(prior, prompt, live), sent)
        assertEquals(listOf("1", "2", "2"), opened.map { it.generationId })
        assertEquals(listOf(3L, 8L, null), opened.map { it.historySequence })
        val saved = live.saved(9, "2")
        val completed = mergeLocalSendAtoms(opened + saved, sent)
        assertEquals(listOf(prior.id, prompt.id, live.id), completed.map { it.id })
        assertEquals(listOf(3L, 8L, 9L), completed.map { it.historySequence })
        assertEquals(completed, mergeLocalSendAtoms(completed + saved, sent))
    }

    @Test fun `已知是其他原生轮次或请求的同文末轮不能抢占续发`() {
        val request = atom("b").copy(generationId = "host-turn-b", submissionState = LocalSubmissionState.ACCEPTED,
            sentAfterSequence = 3)
        val prior = reply("上轮答", "1", 1).saved(3, "1")
        val live = reply("本轮答", "host-turn-b", 1).copy(id = "remote-acp-stream:b")
        val prompt = archivedUser(8, "2").copy(id = "antigravity-history:chat:8")
        for (foreign in listOf(prompt.copy(archiveRequestIds = setOf("other")), prompt.copy(generationId = "other-host-turn"),
            prompt.copy(clientMessageId = ClientMessageId("other")))) {
            val rows = mergeLocalSendAtoms(listOf(prior, foreign, live), listOf(request))
            assertEquals(setOf(foreign.id, "b"), rows.filter { it.sender == "user" }.map { it.id }.toSet())
            assertEquals(foreign, rows.single { it.id == foreign.id })
            // 他端恰好给出同一答案，也不能使冲突的请求或原生轮次获得本机身份。
            val answer = live.saved(9, requireNotNull(foreign.generationId))
            val completed = mergeLocalSendAtoms(listOf(prior, foreign, answer, live), listOf(request))
            assertEquals(setOf(foreign.id, "b"), completed.filter { it.sender == "user" }.map { it.id }.toSet())
            assertEquals(setOf(prior.id, answer.id, live.id), completed.filter { it.sender == "assistant" }.map { it.id }.toSet())
        }
    }

    @Test fun `部分页只有明确指向本机请求的提问时无需猜测发送边界`() {
        val sent = atom("b").copy(submissionState = LocalSubmissionState.ACCEPTED, sentAfterSequence = null)
        val prompt = archivedUser(8, "2").copy(id = "opencode-history:chat:8", archiveRequestIds = setOf("b"))
        val live = reply("本轮答", "b", 1).copy(id = "remote-acp-stream:b", state = "CONFIRMED")
        val rows = mergeLocalSendAtoms(listOf(prompt, live), listOf(sent))
        assertEquals(listOf(prompt.id, live.id), rows.map { it.id })
        assertEquals(sent.clientMessageId, rows.first().clientMessageId)
        val conflict = prompt.copy(archiveRequestIds = setOf("b", "other"))
        assertEquals(2, mergeLocalSendAtoms(listOf(conflict, live), listOf(sent)).count { it.sender == "user" })
    }

    @Test fun `重连后已认领的四个归档提问与各自临时回复交替排列`() {
        val sent = (1..4).map { atom("client-$it").copy(submissionState = LocalSubmissionState.ACCEPTED) }
        val records = sent.flatMapIndexed { index, request ->
            val n = index + 1
            val seq = 6L * index + 2
            val user = archivedUser(seq, "saved-$n").copy(
                id = "antigravity-history:chat:$seq", clientMessageId = request.clientMessageId)
            val live = reply("回复$n", "client-$n", 1).copy(id = "remote-acp-stream:$n", state = "CONFIRMED")
            listOf(user, live)
        }
        val rows = mergeLocalSendAtoms(records, sent)
        assertEquals(records.map { it.id }, rows.map { it.id })
        assertEquals(listOf(null, null, null, null), rows.filter { it.sender == "assistant" }.map { it.historySequence })
        assertEquals(rows, rows.inTimelineOrder())
    }

    @Test fun `旧本机占位与同请求的已认领归档并存时只呈现归档`() {
        val sent = atom("client").copy(submissionState = LocalSubmissionState.ACCEPTED)
        val local = mergeLocalSendAtoms(emptyList(), listOf(sent)).single()
        val user = archivedUser(2).copy(id = "opencode-history:chat:2", clientMessageId = sent.clientMessageId)
        val rows = mergeLocalSendAtoms(listOf(local, user), listOf(sent))
        assertEquals(listOf(user.id), rows.map { it.id })
    }

    @Test fun `两次本机同文同答之间保留另一设备的真实插话`() {
        val first = reply("same", "a", 1)
        val second = first.copy(id = "same-again", generationId = "b")
        val archive = listOf(
            archivedUser(1), first.saved(2),
            archivedUser(3, "other").copy(parts = listOf(MessagePart.Text("Another question"))),
            reply("interruption", "other", 4).saved(4, "other"),
            archivedUser(5, "next"), second.saved(6, "next"),
        )
        val rows = mergeLocalSendAtoms(listOf(first, second) + archive, listOf(atom("a"), atom("b")), completeHistory = true)
        assertEquals(listOf("a", "same", "user-3", "archive-4", "b", "same-again"), rows.map { it.id })
    }

    @Test fun `聚合播报工具终答遇到只含七次工具的归档仍保留九次与终答附件`() {
        val tools = (1..9).map { read.copy(stepId = "call-$it") }
        val live = reply("progressanswer", "a", 1).copy(
            executionSteps = tools,
            timelineSteps = tools.mapIndexed { i, tool -> ExecutionTimelineStep.ToolCallStep(tool, 8, i) },
        )
        val attachment = MessagePart.Attachment(AttachmentDraftId("photo"), "photo.png", "image/png")
        val answer = reply("answer", "saved", 4)
        val archive = listOf(
            archivedUser(1), reply("progress", "saved", 2).saved(2),
            reply("calls", "saved", 3).copy(parts = emptyList(),
                executionSteps = tools.takeLast(7).map { it.copy(output = "ok") }).saved(3),
            answer.saved(4).copy(parts = answer.parts + attachment, replyPhase = ReplyPhase.FINAL),
        )
        val rows = mergeLocalSendAtoms(listOf(live) + archive, listOf(atom("a")), completeHistory = true)
        assertEquals(listOf("a", live.id), rows.map { it.id })
        assertEquals(live.parts + attachment, rows.last().parts)
        assertEquals(ReplyPhase.UNKNOWN, rows.last().replyPhase)
        assertEquals(tools.map { it.stepId }, rows.last().executionSteps.map { it.stepId })
        assertEquals(7, rows.last().executionSteps.count { it.output == "ok" })
    }

    @Test fun `已绑定临时回显的发送记录在发送窗口内只认领一次归档原文`() {
        val echo = "remote-acp-user:message:u"
        val sent = atom("a").copy(generationId = "request:a", messageId = echo, sentAfterSequence = 3)
        val prior = archivedUser(1, "old").copy(id = "pi-history:chat:1")
        val user = archivedUser(4, "2").copy(id = "pi-history:chat:4")
        val live = user.copy(id = echo, generationId = sent.generationId, clientMessageId = sent.clientMessageId,
            historySequence = null, localPlaceholder = true)
        val rows = mergeLocalSendAtoms(listOf(prior, live, user), listOf(sent))
        assertEquals(listOf(prior.id, user.id), rows.map { it.id })
        assertEquals(sent.clientMessageId, rows.last().clientMessageId)
        assertEquals(echo, sent.reconcileTimelineBody(rows.last()).messageId)
        assertEquals(rows, mergeLocalSendAtoms(rows + live, listOf(sent)))
        val other = user.copy(id = "pi-history:chat:6", generationId = "3", historySequence = 6L)
        assertEquals(3, mergeLocalSendAtoms(listOf(live, user, other), listOf(sent)).size)
    }

    @Test fun `旧 ACP 回执没有发送边界时用用户来源和完整回复核验唯一归档`() {
        val echo = "remote-acp-user:message:u"
        val sent = atom("a").copy(generationId = "request:a", messageId = echo, sentAfterSequence = null)
        val prefix = """<oai-device-context>{"deviceId":"p","deviceName":"m","source":"oai-android"}</oai-device-context>"""
        val user = archivedUser(2).copy(id = "antigravity-history:chat:2",
            parts = listOf(MessagePart.Text(prefix), MessagePart.Text("Question")))
        val live = reply("answer", "request:a", 2).copy(id = "remote-acp-stream:reply")
        val rows = mergeLocalSendAtoms(listOf(live, user, live.saved(3)), listOf(sent))
        assertEquals(listOf(user.id, live.id), rows.map { it.id })
        assertEquals(sent.parts, rows.first().parts)
        assertEquals(listOf(2L, 3L), rows.map { it.historySequence })
        assertEquals(1, rows.map { it.generationId }.distinct().size)
        val conflict = user.copy(clientMessageId = ClientMessageId("foreign"))
        val separate = mergeLocalSendAtoms(listOf(live, conflict, live.saved(3)), listOf(sent))
        assertEquals(2, separate.count { it.sender == "user" })
    }

    @Test fun `已认领归档用户的旧连接仍能按原始轮次保留缺失的思考与过程分界`() {
        val sent = atom("sent").copy(generationId = "request:sent", messageId = "remote-acp-user:message:u")
        val user = archivedUser(2, "1").copy(id = "claude-history:chat:2", clientMessageId = sent.clientMessageId)
        val thought = MessageReasoning("t", "inspect", 0, true)
        val live = reply("progressanswer", "request:sent", 1).copy(
            id = "remote-acp-stream:live", reasoning = listOf(thought), executionSteps = listOf(read),
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(read, 8, 0)))
        val archive = listOf(user, reply("progress", "1", 3).saved(3, "1"),
            reply("tool", "1", 4).copy(parts = emptyList(), executionSteps = listOf(read.copy(output = "result"))).saved(4, "1"),
            reply("answer", "1", 5).saved(5, "1").copy(replyPhase = ReplyPhase.FINAL))
        val rows = mergeLocalSendAtoms(archive + live, listOf(sent))
        assertEquals(listOf(user.id, live.id), rows.map { it.id })
        assertEquals(listOf(thought), rows.last().reasoning)
        assertEquals("result", rows.last().executionSteps.single().output)
        assertEquals(8, rows.last().timelineSteps.single().bodyOffset)
    }

    @Test fun `无请求号的同轮临时回显也只跟唯一已派发原稿合并`() {
        val sent = atom("a").copy(generationId = "request:a")
        val echo = archivedUser(2, "request:a").copy(id = "remote-acp-user:echo", historySequence = null,
            localPlaceholder = true)
        val archive = archivedUser(3, "1").copy(id = "antigravity-history:chat:3")
        val rows = mergeLocalSendAtoms(listOf(echo, archive), listOf(sent), completeHistory = true)
        assertEquals(listOf(archive.id), rows.map { it.id })
        assertEquals(sent.clientMessageId, rows.single().clientMessageId)
        val another = echo.copy(generationId = "request:other")
        assertEquals(2, mergeLocalSendAtoms(listOf(another, archive), listOf(sent), completeHistory = true).size)
        val queued = sent.copy(status = AgentMessageStatus.QUEUED)
        assertEquals(3, mergeLocalSendAtoms(listOf(echo, archive), listOf(queued), completeHistory = true).size)
    }

    @Test fun `冲突归档请求号和仅翻页所见的旧输入不能按内容认领或替换当前轮`() {
        val atom = atom("sent").copy(generationId = "request:sent")
        val prompt = archivedUser(2).copy(id = "pi-history:thread:2")
        val live = reply("answer", "request:sent", 1)
        for (foreign in listOf(prompt.copy(archiveRequestIds = setOf("other")),
            prompt.copy(archiveRequestIds = setOf("sent", "other")), prompt.copy(olderHistoryOnly = true))) {
            val merged = mergeLocalSendAtoms(listOf(foreign, live.saved(3), live), listOf(atom))
            assertEquals(2, merged.count { it.sender == "user" })
            assertEquals(2, merged.count { it.sender == "assistant" })
            assertEquals(null, merged.single { it.id == foreign.id }.clientMessageId)
            assertEquals(merged, mergeLocalSendAtoms(merged, listOf(atom)))
        }
    }

    @Test fun `本地接收序只在同一来源内可比且重复排序稳定`() {
        val answer = reply("answer", "turn", 1).copy(localPlaceholder = false, localOrderSource = "live")
        val question = archivedUser(5, "turn").copy(orderSequence = 5)
        val progress = reply("progress", "turn", 6).saved(6, "turn")
        val sorted = listOf(answer, question, progress).inTimelineOrder()
        assertEquals(listOf(question, progress, answer), sorted)
        assertEquals(sorted, sorted.inTimelineOrder())
        val sameSource = progress.copy(localOrderSource = "live")
        assertEquals(listOf(answer, sameSource), listOf(sameSource, answer).inTimelineOrder())
    }

    @Test fun `只有独立的本机开场公告排在归档之前且不改变同文外部消息的位置`() {
        val id = "remote-acp-startup:local:1"
        val opening = reply("开场", "remote-turn:$id", 8).copy(
            id = id, localOrderSource = "local", localPlaceholder = false,
        )
        val prompt = archivedUser(1)
        val answer = reply("开场", "saved", 2).saved(2)
        val ordered = listOf(answer, opening, prompt).inTimelineOrder()
        assertEquals(listOf(opening, prompt, answer), ordered)
        assertEquals(ordered, ordered.inTimelineOrder())

        // 外部消息可能沿用相似的名称，归档已经给出位置时也应尊重原序。
        val similar = "remote-acp-startup:local:extra:1"
        for (other in listOf(
            opening.copy(localOrderSource = null), opening.copy(localOrderSource = "other"),
            opening.copy(generationId = "external"), opening.copy(sender = "user"),
            opening.copy(id = similar, generationId = "remote-turn:$similar"), opening.copy(historySequence = 3),
        )) {
            assertEquals(listOf(prompt, answer, other), listOf(other, answer, prompt).inTimelineOrder())
        }
    }

    private fun atom(turn: String) = LocalSendAtom(
        thread, ClientMessageId(turn), question, 100, messageId = turn, generationId = turn,
        status = AgentMessageStatus.COMPLETED, sentAfterSequence = -1L, bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
    )

    private fun archivedUser(seq: Long, turn: String = "saved") = TimelineMessage(
        "user-$seq", "user", question, 10, conversationId = thread, generationId = turn,
        historySequence = seq, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
    )

    private fun reply(text: String, turn: String, order: Long) = TimelineMessage(
        text, "assistant", listOf(MessagePart.Text(text)), order, conversationId = thread, generationId = turn,
        orderSequence = order, localPlaceholder = true, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
    )

    private fun TimelineMessage.saved(seq: Long, turn: String = "saved") =
        copy(id = "archive-$seq", generationId = turn, historySequence = seq, localPlaceholder = false)
}
