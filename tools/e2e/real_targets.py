"""在同一帧侧栏中确认真实验收目标，禁止拼接切换前后的目录。"""

import re

from tools.e2e.core import BySemantics, find_nodes

HOSTS = BySemantics(tag="drawer-host-switcher")
AGENTS = BySemantics(tag="drawer-agent-switcher")
WORKSPACE = "workspace-group-header:"
THREADS = BySemantics(tag_prefix="workspace-thread:")


def _switcher_label(roots, selector, indicator):
    if find_nodes(roots, BySemantics(tag=indicator)):
        return None
    bars = find_nodes(roots, selector)
    if len(bars) != 1:
        return None
    # 单台电脑或单个助手的入口可能不可点击，仍然可以核实它的显示值。
    labels = {n.text.strip() for n in bars[0].flatten() if n.text.strip()}
    return labels.pop() if len(labels) == 1 else None


def active_host(roots, host):
    return _switcher_label(roots, HOSTS, "drawer-host-switching-indicator") == host


def active_agent(roots, agent):
    label = _switcher_label(roots, AGENTS, "drawer-agent-switching-indicator")
    return bool(label and label.casefold() == agent.casefold())


def require_active(chat, roots):
    if not active_host(roots, chat.host) or not active_agent(roots, chat.agent):
        raise AssertionError("未能同时确认验收电脑和助手，已阻止操作")


def project(chat, roots):
    require_active(chat, roots)
    # 标题后面可能还跟着路径、当前标记和数量，不能用这些字段冒充工作区名称。
    headers = find_nodes(roots, BySemantics(tag_prefix=WORKSPACE))
    matches = [row for row in headers if next((n.text for n in row.flatten() if n.text), None) == chat.host]
    if len(matches) > 1:
        raise AssertionError("存在同名验收工作区，已阻止操作")
    return matches[0] if matches else None


def open_workspace(chat, step, *, thread=None):
    """在目标工作区新建或打开指定会话，保留点击前的目录供历史核对。"""
    header = chat.ctx.wait.wait_for_predicate("确认独立工作区", chat.project, timeout=25)
    key = header.tag.removeprefix(WORKSPACE)
    if not key:
        raise AssertionError("验收工作区缺少编号，已阻止操作")
    tag = f"workspace-group-create:{key}" if thread is None else f"workspace-thread:{key}:{thread}"
    if thread is not None:
        chat.ctx.evidence.add_secret(tag)
    snapshot = []

    def confirm(roots):
        current = project(chat, roots)
        if not current or current.tag != header.tag:
            raise AssertionError("验收工作区已变化，已阻止操作")
        snapshot.extend(roots)

    chat.click(BySemantics(tag=tag, enabled=True), step, timeout=30, guard=confirm)
    return key, snapshot


def round_labels(row):
    # 列表可能省略说明文字，编号必须按完整数字串匹配。
    return {match[0] for n in row.flatten() if (match := re.match(r"Reply only OK[0-9]+", n.text))}


def sent_thread(chat, roots):
    require_active(chat, roots)
    return resolve_thread(chat, *thread_rows(roots))


def thread_rows(roots):
    rows = find_nodes(roots, THREADS)
    return rows, [r for r in rows if r.selected or r.checked]


def resolve_thread(chat, rows, selected):
    # 标题可能被截短，完整保留本轮编号即可。选中项也可能是助手自行命名的新会话。
    marker = chat.first_prompt.partition(".")[0]
    titles = [t for t in rows if chat.thread_rows.matches(t) and marker in round_labels(t)]
    if len(titles) > 1 or len(selected) > 1 or (titles and selected and titles[0] != selected[0]):
        raise AssertionError("会话标题或选中状态存在冲突，已阻止打开")
    if not titles and not selected:
        return None
    return sent_thread_candidate(chat, (titles or selected)[0])


def sent_thread_candidate(chat, row):
    marker = getattr(chat, "first_prompt", "").partition(".")[0]
    if round_labels(row) - {marker}:
        raise AssertionError("会话标题明确属于另一轮，已阻止打开")
    if not chat.thread_rows.matches(row) or row.tag in chat.previous:
        raise AssertionError("当前会话不属于本次验收，已阻止打开")
    return row.tag


def require_reopen(chat, roots, tag):
    require_active(chat, roots)
    rows = find_nodes(roots, BySemantics(tag=tag))
    if len(rows) != 1:
        raise AssertionError("无法唯一确认要重开的会话，已阻止操作")
    sent_thread_candidate(chat, rows[0])


def require_visible_target(chat, roots):
    # 窄屏和软键盘可能遮挡侧栏，但任何仍能看到的冲突都必须阻止操作。
    if find_nodes(roots, HOSTS) and not active_host(roots, chat.host):
        raise AssertionError("验收电脑已变化，已阻止操作")
    if find_nodes(roots, AGENTS) and not active_agent(roots, chat.agent):
        raise AssertionError("验收助手已变化，已阻止操作")
    require_workspace(chat, roots)
    require_thread(chat, roots)


def require_workspace(chat, roots):
    workspace = getattr(chat, "workspace", None)
    headers = find_nodes(roots, BySemantics(tag_prefix=WORKSPACE))
    # 标题之后才是当前工作区徽章，避免把恰好名为“当前”的工作区当成已选中。
    seen = False
    for header in headers:
        labels = [n.text for n in header.flatten() if n.text]
        expected = bool(workspace and header.tag == WORKSPACE + workspace)
        current = labels[1:2] == ["当前"]
        if (expected and seen) or (len(labels) > 1 and expected != current):
            raise AssertionError("当前工作区与验收目标冲突，已阻止操作")
        seen = seen or expected


def require_thread(chat, roots):
    rows, selected = thread_rows(roots)
    tag = getattr(chat, "history_tag", None)
    if selected and (len(selected) != 1 or (tag and selected[0].tag != tag)):
        raise AssertionError("已选会话与验收目标冲突，已阻止操作")
    if getattr(chat, "verified_answers", None) and hasattr(chat, "thread_rows"):
        candidate = resolve_thread(chat, rows, selected)
        if tag and candidate and candidate != tag:
            raise AssertionError("会话标题与已绑定的验收目标冲突，已阻止操作")
    elif selected and not tag:
        raise AssertionError("新建会话意外选中了已有会话，已阻止操作")
    require_history(chat, roots, bound_selected=bool(tag and selected))
    # 已验证的回复与选中行同时可见，后续即使列表滚动也只能继续这一条会话。
    if not tag and selected:
        chat.history_tag = selected[0].tag


def require_history(chat, roots, *, bound_selected):
    answers = getattr(chat, "verified_answers", [])
    expected = getattr(chat, "seed_text", None) or (answers[-1] if answers else None)
    bubbles = find_nodes(roots, BySemantics(tag_prefix="message-bubble:"))
    welcome = find_nodes(roots, BySemantics(tag="chat-welcome-empty"))
    if not expected and (len(welcome) != 1 or find_nodes(roots, BySemantics(tag="chat-timeline"))):
        raise AssertionError("无法确认新会话仍为空白页，已阻止操作")
    if expected and welcome:
        raise AssertionError("原会话已切换为空白页")
    if expected and not bubbles and not bound_selected:
        raise AssertionError("无法确认原会话的历史或选中状态，已阻止操作")
    if bubbles and (not expected or sum(any(n.text == expected for n in b.flatten()) for b in bubbles) != 1):
        raise AssertionError("当前会话与预期历史不符，已阻止操作")


def require_empty_session(chat):
    chat.wait_visible(chat.WELCOME_EMPTY, timeout=25)
    require_visible_target(chat, chat.ctx.driver.dump_semantics())


def require_draft(chat, roots, expected, *, command=False):
    require_visible_target(chat, roots)
    if not draft_matches(chat, roots, expected, command=command):
        raise AssertionError("无法唯一确认当前输入框原稿，已阻止操作")


def draft_matches(chat, roots, expected, *, command=False):
    inputs = find_nodes(roots, chat.COMPOSER_INPUT)
    if len(inputs) != 1:
        return False
    # 命令候选自动追加空格。普通会话必须逐字回读，不允许改写原稿。
    text = inputs[0].text
    return text == expected or (command and text == expected + " ")


def send_draft(chat, expected, step, *, command=False, timeout=25):
    """所有真实发送在点击前核对唯一输入框和发送按钮，错误信息不含原文。"""
    def confirm(roots):
        require_draft(chat, roots, expected, command=command)

    chat.click(chat.COMPOSER_SEND_ENABLED, step, guard=confirm, timeout=timeout)
