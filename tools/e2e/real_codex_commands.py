"""通过 Android 输入框核对原生 Codex 的菜单与只读执行回执。"""

import base64
from collections import Counter

from tools.e2e import real_targets
from tools.e2e.core import BySemantics, find_nodes

CODEX_COMMANDS = "codex_commands"
SLASH_ITEM = BySemantics(tag_prefix="chat-command-item:/", enabled=True)
SKILL_ITEM = BySemantics(tag_prefix="chat-command-item:$", enabled=True)
SKILLS_ITEM = BySemantics(tag="chat-command-item:/skills", enabled=True)
COMMAND_RESULT = BySemantics(tag="chat-command-result")
HISTORY_BUBBLE = BySemantics(tag_prefix="message-bubble:")
TRANSFER = "codex.app.transfer.commit"
MUTATIONS = (
    "thread/start", "thread/fork", "turn/start", "thread/compact/start", "review/start",
    "agent.acp.call", "agent.acp.transfer.commit",
)


def open_test_thread(chat, thread):
    chat.ensure_drawer()
    local = base64.urlsafe_b64encode(thread.encode()).decode().rstrip("=")
    key, _ = real_targets.open_workspace(chat, "打开原生 Codex 验收会话", thread=f"remote_{local}")
    chat.workspace = key
    chat.history_tag = f"workspace-thread:{key}:remote_{local}"
    chat.seed_text = "OAI 菜单验收"
    chat.wait_ready()


def assert_draft(chat, expected, label):
    chat.ctx.wait.wait_for_predicate(
        label, lambda roots: real_targets.draft_matches(chat, roots, expected, command=True),
    )
    chat.ctx.evidence.record_assertion(label)


def assert_native_calls(chat, offset, *, opening=False, require_skills=False):
    calls = Counter((row["method"], row["result"]) for row in chat.events_after(offset)
                    if "result" in row and "method" in row)
    if any(calls[method, result] for method in MUTATIONS for result in ("ok", "failed")):
        raise AssertionError("手机操作意外创建会话、发起生成或调用了 ACP")
    if calls[TRANSFER, "failed"] or calls["codex.app.call", "failed"]:
        raise AssertionError("原生 Codex 调用或分片传输失败")
    if not opening and calls[TRANSFER, "ok"]:
        raise AssertionError("菜单操作期间出现无法确认用途的分片调用")
    if calls["dsh/skills", "failed"]:
        raise AssertionError("原生 Codex 读取技能失败")
    if require_skills and not calls["dsh/skills", "ok"]:
        raise AssertionError("未观察到原生 Codex 技能读取成功")
    return calls["dsh/skills", "ok"]


def wait_for_history(chat, offset):
    # 历史必经分片通道，其外层日志没有内部方法。看到历史气泡和传输回执后再开始菜单操作。
    def loaded(roots):
        return find_nodes(roots, HISTORY_BUBBLE) and any(
            row.get("method") == TRANSFER and row.get("result") == "ok" for row in chat.events_after(offset)
        )

    chat.ctx.wait.wait_for_predicate("确认预置会话的历史与分片回执", loaded, timeout=35)
    boundary = chat.events.stat().st_size
    count = assert_native_calls(chat, offset, opening=True)
    chat.ctx.evidence.record_assertion("已打开预置会话并看到历史消息")
    return boundary, count


def choose_candidate(chat, locator, prefix, step):
    # 点选候选会直接替换输入框内容，必须逐字核对筛选词。
    chat.click(locator, step, timeout=25, guard=lambda roots: real_targets.require_draft(chat, roots, prefix))


def select_skill(chat, skill):
    tag = f"chat-command-item:${skill}"
    chat.ctx.evidence.add_secret(skill)
    chat.fill(chat.COMPOSER_INPUT, "$", "在输入框键入技能触发词", previous="/")
    chat.assert_visible(SKILL_ITEM, "技能目录实际可见", timeout=25)
    # 通过输入框缩小候选列表，避免长目录中的目标还未进入可见区域。
    prefix = f"${skill[:3]}"
    chat.fill(chat.COMPOSER_INPUT, prefix, "筛选验收技能", secret=True, previous="$")
    choose_candidate(chat, BySemantics(tag=tag, enabled=True), prefix, "点选 Host 返回的技能候选")
    assert_draft(chat, f"${skill}", "技能候选只填入草稿")


def exercise_codex_commands(chat, thread, skill, offset=None):
    offset = chat.events.stat().st_size if offset is None else offset
    open_test_thread(chat, thread)
    offset, opening_count = wait_for_history(chat, offset)
    chat.fill(chat.COMPOSER_INPUT, "/", "在输入框键入斜杠")
    chat.assert_visible(SLASH_ITEM, "斜杠目录实际可见", timeout=25)
    select_skill(chat, skill)
    if not opening_count + assert_native_calls(chat, offset):
        raise AssertionError("未观察到原生 Codex 技能读取成功")

    chat.fill(chat.COMPOSER_INPUT, "/sk", "筛选只读命令", previous=f"${skill}", candidate=True)
    choose_candidate(chat, SKILLS_ITEM, "/sk", "点选只读命令候选")
    assert_draft(chat, "/skills", "只读命令只填入草稿")
    if find_nodes(chat.ctx.driver.dump_semantics(), COMMAND_RESULT):
        raise AssertionError("手动发送前已出现命令结果")

    # 发送后返回键可能关闭刚到达的结果弹窗，提前收起键盘。
    chat.ctx.driver.hide_keyboard()
    sent = chat.events.stat().st_size
    catalog_count = opening_count + assert_native_calls(chat, offset)
    real_targets.send_draft(chat, "/skills", "手动发送只读命令", command=True)
    chat.assert_visible(BySemantics(tag=COMMAND_RESULT.tag, text_contains=f"${skill}"), "看到只读命令返回的技能", timeout=25)
    sent_count = assert_native_calls(chat, sent, require_skills=True)
    assert_native_calls(chat, offset)
    chat.ctx.evidence.record_assertion(
        "核对原生 Codex 调用记录",
        detail=f"目录 dsh/skills 成功 {catalog_count} 次，发送后成功 {sent_count} 次，失败、新建会话及生成调用均为 0 次。",
    )
