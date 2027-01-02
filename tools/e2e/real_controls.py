"""核对新会话的实际选项、当前轮回复和恢复后的界面。"""

import re

from tools.e2e import real_targets
from tools.e2e.core import BySemantics, find_nodes


class VerificationRequiredError(AssertionError):
    """验证页面可能带一次性链接，报告只写固定原因。"""


def reply_available(roots, prompt, answer):
    """只检查当前编号之后的回复，旧轮次和菜单里的验证提示不参与判定。"""
    bubbles = find_nodes(roots, BySemantics(tag_prefix="message-bubble:"))
    after_prompt = found = False
    for row in bubbles:
        texts = {n.text.strip() for n in row.flatten() if n.text}
        if prompt in texts:
            after_prompt = True
            continue
        if not after_prompt:
            continue
        if any(re.fullmatch(r"Reply only OK[0-9]+\. No tools\.", text) for text in texts):
            break
        if any(text.lstrip("⚠️ ").partition("\n")[0].strip().casefold() == "verification required" for text in texts):
            # 验证页面优先保护，不能因电脑尚未记录结束而继续截取后续验证内容。
            raise VerificationRequiredError("助手要求账号验证，本轮已停止且未重发")
        found = found or answer in texts
    return found


def wait_for_reply(chat, offset, prompt, answer):
    # 先确认响应属于当前提问。即使短句已经可见，也要在电脑结束时再核对一次。
    def current(roots):
        return reply_available(roots, prompt, answer)

    try:
        chat.ctx.wait.wait_for_predicate("等待本轮助手回复", current, timeout=600)
        chat.ctx.wait.wait_for_predicate(
            "电脑记录本轮正常结束", lambda roots: current(roots) and chat.prompt_stop(offset) == "end_turn", timeout=20,
        )
    except VerificationRequiredError:
        # 不把第三方验证页面的图片、文字或地址转存到失败报告。
        chat.ctx.evidence.driver = None
        raise


def assert_unique_turn(roots, prompt, answer):
    """每个测试回合的正文均独立，不能把用户提示中的期望词当成回复。"""
    for value, role in ((prompt, "用户"), (answer, "助手")):
        bubbles = find_nodes(roots, BySemantics(tag_prefix="message-bubble:"))
        count = sum(any(n.text == value for n in row.flatten()) for row in bubbles)
        if count != 1:
            raise AssertionError(f"{role}消息应只有一份，实际显示 {count} 份")


def confirm_previous_reply(chat):
    """前台恢复后，必须在原会话看到上轮唯一回复才可继续发送。"""
    previous = chat.verified_answers[-1]

    def present(roots):
        rows = find_nodes(roots, BySemantics(tag_prefix="message-bubble:"))
        count = sum(any(n.text == previous for n in row.flatten()) for row in rows)
        if count > 1:
            raise AssertionError("恢复连接后上一轮回复出现重复气泡")
        return count == 1

    chat.ctx.wait.wait_for_predicate("等待恢复原会话的上轮回复", present, timeout=35)
    chat.ctx.evidence.record_assertion("重连后原会话的上轮回复仍然唯一")


def stable_turn(chat, prompt, answer):
    last = None

    def stationary(roots):
        nonlocal last
        if not ordered_turn(roots, prompt, answer):
            last = None
            return False
        current = [(row.tag, row.center) for row in find_nodes(roots, BySemantics(tag_prefix="message-bubble:"))]
        previous, last = last, current
        return roots if previous == current else False

    roots = chat.ctx.wait.wait_for_predicate("核对本轮问答同屏且顺序及位置稳定", stationary, timeout=18)
    answers = getattr(chat, "verified_answers", [])
    previous = answers[:-1] if answers and answers[-1] == answer else answers
    ordered_turn(roots, prompt, answer, previous)
    chat.verified_answers = [*previous, answer]
    return roots


def ordered_turn(roots, prompt, answer, previous=()):
    # 重开历史时列表会先显示缓存，再定位到末尾。只等待移入屏幕，不允许重试掩盖重复行。
    bubbles = find_nodes(roots, BySemantics(tag_prefix="message-bubble:"))
    positions = [[row.center[1] for row in bubbles if any(n.text == text for n in row.flatten())]
                 for text in (prompt, answer)]
    if any(len(ys) > 1 for ys in positions):
        raise AssertionError("同一轮出现多个提问或回复气泡")
    if not all(positions):
        return False
    if positions[0][0] >= positions[1][0]:
        raise AssertionError("本轮提问没有排在回复之前")
    if previous:
        check_previous_reply(bubbles, previous, positions[0][0])
    return True


def check_previous_reply(bubbles, previous, top):
    # 首屏窗口向前滑动时，旧的临时回复不能重新跳到最近一问之前。
    visible = sorted((row.center[1], node.text) for row in bubbles for node in row.flatten()
                     if node.text in previous and row.bounds[3] > row.bounds[1])
    if not visible:
        return
    answers = [text for _, text in visible]
    if visible[-1][0] >= top or answers != list(previous[-len(answers):]):
        raise AssertionError("上一轮回复错位或与更早的回复重复")


def ready_label(roots, selector):
    # 菜单可能先拿到可选目录，当前会话的选中值稍后才到。
    placeholders = {"选择模型", "Select model", "思考强度", "Reasoning effort", "权限", "Permissions",
                    "跟随后端默认", "Follow backend default"}
    labels = (n.text.strip() for node in find_nodes(roots, selector) for n in node.flatten())
    return next((label for label in labels if label and label not in placeholders), None)


def named_option(roots, selector, label):
    """只点击指定列表中名称完全匹配且唯一的可用行，兼容文字在子节点上的菜单。"""
    matches = [node.tag for node in find_nodes(roots, selector)
               if node.enabled and any(child.text == label for child in node.flatten())]
    return matches[0] if len(matches) == 1 else None


def row_in_view(row, browser, footer):
    # 懒列表预加载的末行可能在助手切换按钮下方，不能只凭语义树中存在就点击。
    top = browser.bounds[1]
    bottom = min(browser.bounds[3], footer.bounds[1])
    return top <= row.center[1] < bottom


def reveal_history(chat, target):
    browser = BySemantics(tag="workspace-conversation-browser")
    locator = BySemantics(tag=target)
    # 重开或首条回复到达后排序可能变化，先回到目录开头，再按原编号查找。
    rewind_catalog(chat)
    for _ in range(12):
        frame = chat.wait_visible(browser)
        footer = chat.wait_visible(chat.AGENTS)
        roots = chat.ctx.driver.dump_semantics()
        real_targets.require_active(chat, roots)
        rows = find_nodes(roots, locator)
        if len(rows) > 1:
            raise AssertionError("会话列表中存在重复编号，已阻止打开")
        if rows and rows[0].enabled and row_in_view(rows[0], frame, footer):
            return
        chat.scroll_node(frame, upwards=not rows or rows[0].center[1] >= frame.bounds[1])
    raise AssertionError("重开目标未进入可点击列表范围")


def rewind_catalog(chat):
    browser = BySemantics(tag="workspace-conversation-browser")
    for _ in range(12):
        frame = chat.wait_visible(browser)
        if any(n.editable and frame.bounds[1] <= n.center[1] < frame.bounds[3] for n in frame.flatten()):
            return
        chat.scroll_node(frame, upwards=False)
    raise AssertionError("未能回到工作区列表开头")


def check_defaults(chat, expected_model=None):
    controls = [(chat.MODEL, "模型")]
    if chat.agent in ("hermes", "pi", "antigravity"):
        controls.append((chat.EFFORT, "思考强度"))
    if chat.agent in ("hermes", "opencode", "antigravity"):
        controls.append((chat.PERMISSION, "权限"))
    for selector, label in controls:
        if selector == chat.MODEL and expected_model:
            chat.ctx.wait.wait_for_predicate(
                "核对助手默认模型", lambda roots: ready_label(roots, selector) == expected_model, timeout=40,
            )
        value = chat.ctx.wait.wait_for_predicate(
            f"等待新会话的{label}实际值", lambda roots: ready_label(roots, selector), timeout=55,
        )
        chat.ctx.evidence.record_assertion(f"新会话{label}已选中 {value}")


def visible_choice(roots, prefix, current):
    for item in find_nodes(roots, BySemantics(tag_prefix=prefix, enabled=True, clickable=True)):
        if item.checked or item.selected:
            continue
        names = [child.text for child in item.flatten() if child.text]
        if names and names[0] != current:
            return item, names[0]
    return None


def background_disabled(roots):
    # 账号尚未装载时开关也会显示为关。只接受已就绪的同一行给出的开关和说明。
    rows = [row for row in find_nodes(roots, BySemantics(clickable=True))
            if any(item.text == "允许后台任务" for item in row.flatten())]
    if len(rows) != 1 or not rows[0].enabled or rows[0].checked:
        return False
    return any(item.text == "手机控制 已关闭" for item in rows[0].flatten())


def verify_background_setting(chat):
    """只读核对当前测试账号，不切换开关或修改设备权限。"""
    chat.ensure_drawer()
    chat.click(BySemantics(tag="drawer-settings-button"), "打开设置核对后台任务")
    chat.click(BySemantics(text="连接与账号"), "查看测试账号的连接设置")
    chat.ctx.wait.wait_for_predicate("请确认当前账号的允许后台任务已关闭", background_disabled, timeout=12)
    chat.snapshot("background-off")
    chat.ctx.evidence.record_assertion("当前账号的允许后台任务已关闭")
    chat.press_back("返回设置首页")
    chat.press_back("返回会话工作台")
    chat.ensure_drawer()
    chat.ctx.wait.wait_for_predicate("确认仍使用原助手", lambda roots: chat.active_agent(roots, chat.agent))


def operable_menu(roots, prefix, current, require_selection=False):
    # 这组专用验收助手有多个可选项。长模型列表的默认项可能尚未滚进屏幕。
    rows = find_nodes(roots, BySemantics(tag_prefix=prefix))
    selected = [row for row in rows if row.checked or row.selected]
    if selected or require_selection:
        if len(selected) != 1 or not any(item.text == current for item in selected[0].flatten()):
            return False
    return visible_choice(roots, prefix, current) is not None


def inspect_menus(chat):
    """只展开原生菜单，随后保持真实默认值发送。权限不得因查看选项而更改。"""
    menus = [(chat.MODEL, "unified_composer_model_option_", "模型")]
    if chat.agent in ("pi", "hermes"):
        menus.append((chat.EFFORT, "unified_composer_effort_option_", "强度"))
    if chat.agent in ("opencode", "hermes"):
        menus.append((chat.PERMISSION, "session_quick_control_permission_option_", "权限"))
    for selector, prefix, name in menus:
        initial = selected_label(chat, selector)
        chat.click(selector, f"打开助手的{name}菜单")
        options = BySemantics(tag_prefix=prefix)
        chat.assert_visible(options, f"{name}菜单包含助手的真实选项")
        chat.ctx.wait.wait_for_predicate(
            f"核对{name}选中项与可用备选项",
            lambda roots: operable_menu(roots, prefix, initial, require_selection=name != "模型"),
        )
        chat.ctx.evidence.record_assertion(f"可点选其他{name}")
        chat.snapshot(f"{name}列表")
        chat.press_back(f"收起{name}菜单")
        chat.ctx.wait.wait_for_predicate(
            f"查看后保留初始{name}", lambda roots: ready_label(roots, selector) == initial,
        )


def selected_label(chat, selector):
    return next((n.text for n in chat.wait_visible(selector).flatten() if n.text), None)


def switch_choice(chat, selector, prefix, name, restore=True):
    current = selected_label(chat, selector)
    chat.click(selector, f"打开{name}菜单")
    try:
        item, label = chat.ctx.wait.wait_for_predicate(
            f"可选的其他{name}", lambda roots: visible_choice(roots, prefix, current), timeout=7,
        )
    finally:
        chat.snapshot(f"{name}列表")
    chat.click(BySemantics(tag=item.tag), f"点选{name} {label}")
    check_selection(chat, selector, label, name)
    chat.click(selector, f"重开{name}列表")
    verify_selected(chat, item.tag, name)
    if restore:
        options = BySemantics(tag_prefix=prefix, clickable=True)
        original = chat.ctx.wait.wait_for_predicate(
            f"找到初始{name}选项", lambda roots: named_option(roots, options, current),
        )
        chat.click(BySemantics(tag=original, enabled=True), f"切回初始{name}")
        check_selection(chat, selector, current, name)
        chat.click(selector, f"确认恢复初始{name}")
        verify_selected(chat, original, name)
    chat.press_back(f"收起{name}列表")


def verify_selected(chat, tag, name):
    # 即使两个提供方显示同名模型，也必须是刚才点击的那一项被勾选。
    def matches(roots):
        rows = find_nodes(roots, BySemantics(tag=tag))
        return len(rows) == 1 and (rows[0].selected or rows[0].checked)

    chat.ctx.wait.wait_for_predicate(f"核对{name}菜单的选中项", matches)
    chat.assert_visible(BySemantics(tag=tag), f"{name}菜单已选中目标项")


def check_selection(chat, selector, expected, name):
    chat.ctx.wait.wait_for_predicate(f"{name}应显示 {expected}", lambda roots: ready_label(roots, selector) == expected)
    chat.assert_visible(selector, f"确认{name}已切换到 {expected}")
    chat.snapshot(f"{name}已切换")


def controls(chat):
    switch_choice(chat, chat.MODEL, "unified_composer_model_option_", "模型")
    switch_choice(chat, chat.EFFORT, "unified_composer_effort_option_", "强度", restore=False)
    select_plan(chat)


def select_plan(chat):
    chat.click(chat.PERMISSION, "查看真实权限选项")
    target = BySemantics(tag="session_quick_control_permission_option_plan")
    initial = chat.assert_visible(target, "核对计划模式的初始状态")
    chat.snapshot("permissions")
    if initial.selected or initial.checked or not initial.enabled or not initial.clickable:
        raise AssertionError("计划模式已选中或不可点击，无法验证权限切换")
    chat.click(target, "切换至计划模式")
    selected = chat.wait_visible(target)
    if not (selected.selected or selected.checked):
        raise AssertionError("计划模式未选中")
    chat.snapshot("permission-selected")
    chat.press_back("关闭权限列表")
    chat.assert_visible(chat.PERMISSION, "权限选项已收起")
    if (selected_label(chat, chat.PERMISSION) or "").casefold() != "plan":
        raise AssertionError("权限入口未显示计划模式")
    chat.snapshot("controls")


def choose_host(chat, selector, host, step, timeout):
    tag = chat.ctx.wait.wait_for_predicate(
        "等到指定验收电脑在线", lambda roots: named_option(roots, selector, host), timeout=timeout,
    )

    def confirm(roots):
        if named_option(roots, selector, host) != tag:
            raise AssertionError("验收电脑列表已变化，已阻止连接")

    chat.click(BySemantics(tag=tag, enabled=True), step, guard=confirm)


def select_host(chat, host):
    chat.ensure_drawer()
    chat.click(chat.HOSTS, "展开电脑列表")
    chat.click(BySemantics(tag="drawer-host-refresh"), "刷新电脑列表")

    options = BySemantics(tag_prefix="drawer-host-option:")
    choose_host(chat, options, host, f"切换到 {host}", 18)
    chat.wait_visible(chat.OPEN_DRAWER_BUTTON, timeout=35)
    chat.ensure_drawer()
    chat.ctx.wait.wait_for_predicate(
        f"确认已切到 {host}", lambda roots: real_targets.active_host(roots, host), timeout=30,
    )
    chat.host = host


def inspect_offline_choices(chat, next_agent, other_host):
    chat.ensure_drawer()
    chat.click(chat.AGENTS, "在通道中断时展开助手菜单")
    chat.assert_visible(BySemantics(tag=f"drawer-agent-option:{next_agent}", enabled=True), "目标助手仍可点选")
    chat.snapshot("offline-agents")
    chat.click(chat.AGENTS, "收起助手菜单")
    chat.click(chat.HOSTS, "在通道中断时展开电脑菜单")
    chat.assert_visible(BySemantics(text=other_host, enabled=True), "第二台验收电脑仍在列表中")
    chat.ctx.wait.wait_for_predicate("目标电脑可以点选", lambda roots: any(
        child.text == other_host for item in find_nodes(
            roots, BySemantics(tag_prefix="drawer-host-option:", enabled=True)
        ) for child in item.flatten()
    ))
    chat.snapshot("offline-hosts")
    chat.click(chat.HOSTS, "收起电脑菜单")
    chat.click(chat.DRAWER_CLOSE_BUTTON, "收起侧栏查看连接状态")
