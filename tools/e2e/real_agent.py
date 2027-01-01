"""专用模拟器和真实 Host 的交互验收。只在显式指定的隔离工作区中发送测试文本。"""

from __future__ import annotations

import hashlib
import json
import os
import time
from contextlib import contextmanager
from pathlib import Path
from urllib.parse import urlsplit

from tools.e2e import real_controls
from tools.e2e.core import (
    DEFAULT_APK_REL_PATH,
    BySemantics,
    E2ERuntimeContext,
    IsolatedAuthEndpoint,
    SmartWait,
    find_nodes,
)
from tools.e2e.core.layout_pruner import prune_layout_xml
from tools.e2e.pages import ChatScreen, HomeScreen, OnboardingScreen
from tools.e2e.real_recording import RealRecordingDevice


def real_endpoint():
    """从验收环境读取独立回环服务的接入信息，拒绝猜测当前账号。"""
    source = os.environ.get("OAI_E2E_REAL_CONFIG")
    if not source:
        raise ValueError("请指定 OAI_E2E_REAL_CONFIG，使用专用的本机验收账号和工作区")
    data = json.loads(Path(source).read_text(encoding="utf-8"))
    address = urlsplit(data["origin"])
    if address.hostname != "127.0.0.1" or not address.port or address.scheme != "http":
        raise ValueError("本场景只允许独立的回环验收服务")
    return IsolatedAuthEndpoint(
        mode="real-host", origin=data["origin"], fixture_account=data["account"],
        fixture_token=data["password"], host_name=data["host"],
    ), data


def assert_unique_turn(roots, prompt, answer):
    """每个测试回合的正文均独立，不能把用户提示中的期望词当成回复。"""
    for value, role in ((prompt, "用户"), (answer, "助手")):
        bubbles = find_nodes(roots, BySemantics(tag_prefix="message-bubble:"))
        count = sum(any(n.text == value for n in row.flatten()) for row in bubbles)
        if count != 1:
            raise AssertionError(f"{role}消息应只有一份，实际显示 {count} 份")


class RealChat(ChatScreen):
    MODEL = BySemantics(tag="unified_composer_model_selector", enabled=True)
    EFFORT = BySemantics(tag="unified_composer_effort_selector", enabled=True)
    PERMISSION = BySemantics(tag="session_quick_control_permission_pill", enabled=True)
    AGENTS = BySemantics(tag="drawer-agent-switcher")
    HOSTS = BySemantics(tag="drawer-host-switcher")

    def connect(self, agent: str):
        driver = self.ctx.driver
        driver.start_app(cold=False, clear_data=False)
        roots = driver.dump_semantics()
        if find_nodes(roots, BySemantics(tag="session_quick_control_permission_sheet")):
            self.press_back("返回工作台")
        elif self.popup_list(roots) and not self._drawer_opened(roots) and not find_nodes(roots, self.WORKBENCH_ROOT):
            self.press_back("关闭上次未选完的选项")
        driver.hide_keyboard()
        if self._drawer_opened(driver.dump_semantics()):
            self.switch_agent(agent)
            return
        OnboardingScreen(self.ctx).complete_if_present(timeout=25)
        home = HomeScreen(self.ctx)
        destination = BySemantics(tag=f"remote-agent-item:{agent}", enabled=True)
        login = (self.WORKBENCH_ROOT, home.LOGIN_CARD, destination, home.HOST_ANY_CLICKABLE)
        found, _ = home._wait_any_dismissing_permissions(login, timeout=35)
        if found == home.LOGIN_CARD:
            home._submit_self_hosted_login(self.ctx.auth, timeout=30)
            found, _ = home._wait_any_dismissing_permissions(
                (self.WORKBENCH_ROOT, destination, home.HOST_ANY_CLICKABLE), timeout=40,
            )
        if found == home.HOST_ANY_CLICKABLE:
            tag = self.ctx.wait.wait_for_predicate(
                "找到指定的验收电脑",
                lambda roots: real_controls.named_option(roots, home.HOST_ANY_CLICKABLE, self.host), timeout=35,
            )
            self.click(BySemantics(tag=tag, enabled=True), "连接独立测试电脑")
            found, _ = home._wait_any_dismissing_permissions((self.WORKBENCH_ROOT, destination), timeout=40)
        if found == destination:
            self.click(found, f"进入 {agent} 会话")
        home._wait_any_dismissing_permissions((self.WORKBENCH_ROOT,), timeout=45)
        self.switch_agent(agent)

    def switch_agent(self, agent):
        if not self._drawer_opened(self.ctx.driver.dump_semantics()):
            self.click(self.OPEN_DRAWER_BUTTON, "打开侧栏选择助手")
        self.wait_visible(self.AGENTS)
        if not any(child.text == self.host for child in self.wait_visible(self.HOSTS).flatten()):
            raise AssertionError("未找到指定测试电脑或工作区，已阻止发送")
        if self.active_agent(self.ctx.driver.dump_semantics(), agent):
            if find_nodes(self.ctx.driver.dump_semantics(), BySemantics(tag="drawer-agent-menu")):
                self.click(self.AGENTS, "收起已展开的助手菜单")
            self.agent = agent
            return
        menu = BySemantics(tag="drawer-agent-menu")
        if not self.is_visible(menu, timeout=0.4):
            self.click(self.AGENTS, "检查实际在线助手")
        self.wait_visible(menu)
        if agent == "hermes":
            self.scroll_node(self.wait_visible(menu))

        target = BySemantics(tag=f"drawer-agent-option:{agent}")
        option = self.assert_visible(target, f"确认 {agent} 可用")
        if not option.enabled:
            raise AssertionError(f"验收助手 {agent} 当前不可用，已阻止发送")
        if not option.selected:
            self.click(target, f"选择 {agent}")
            self.wait_visible(self.OPEN_DRAWER_BUTTON, timeout=36)
        else:
            self.click(self.AGENTS, "收起助手列表")
        self.ensure_drawer()
        self.ctx.wait.wait_for_predicate(
            f"等到已选助手变为 {agent}，禁止把测试请求发给先前的助手",
            lambda roots: self.active_agent(roots, agent), timeout=45,
        )
        self.agent = agent

    def scroll_node(self, node, upwards=True):
        left, top, right, bottom = node.bounds
        x = (left + right) // 2
        gap = (bottom - top) // 4
        start, end = (bottom - gap, top + gap) if upwards else (top + gap, bottom - gap)
        self.ctx.driver.swipe_points(x, start, x, end)

    def active_agent(self, roots, agent):
        if find_nodes(roots, BySemantics(tag="drawer-agent-switching-indicator")):
            return False
        return any(agent.casefold() in (n.text + n.desc).casefold()
                   for node in find_nodes(roots, self.AGENTS) for n in node.flatten())

    def ensure_drawer(self):
        if not self._drawer_opened(self.ctx.driver.dump_semantics()):
            self.click(self.OPEN_DRAWER_BUTTON, "打开测试会话列表")
        self.wait_visible(self.AGENTS)

    def project(self, roots):
        candidates = find_nodes(roots, BySemantics(tag_prefix="workspace-group-header:"))
        return next((node for node in candidates if any(
            child.text == self.host for child in node.flatten()
        )), None)

    def prepare(self, snapshot_name="default"):
        self.verified_answers = []
        browser = BySemantics(tag="workspace-conversation-browser")
        for _ in range(6):
            if self.project(self.ctx.driver.dump_semantics()):
                break
            self.scroll_node(self.wait_visible(browser), upwards=False)
        project = self.ctx.wait.wait_for_predicate("确认所在的独立测试工作区", self.project, timeout=22)
        self.workspace = project.tag.split(":", 1)[1]
        self.thread_rows = BySemantics(tag_prefix=f"workspace-thread:{self.workspace}:")
        self.previous = {t.tag for t in find_nodes(self.ctx.driver.dump_semantics(), self.thread_rows)}
        create = BySemantics(tag=f"workspace-group-create:{self.workspace}", enabled=True)
        self.click(create, "在隔离工作区新建测试会话")
        self.click(self.COMPOSER_INPUT, "展开原有输入工具栏")
        self.assert_visible(self.MODEL, "新会话显示可切换的模型", timeout=60)
        expected = os.environ.get("OAI_E2E_EXPECT_MODEL") if self.agent in ("pi", "opencode") else None
        real_controls.check_defaults(self, expected)
        self.snapshot(snapshot_name)

    def snapshot(self, name):
        target = self.ctx.report_dir / f"{name}.png"
        target.write_bytes(self.ctx.driver.capture_screenshot_bytes())

    def select_model(self, model):
        self.click(self.MODEL, "打开模型列表")
        self.snapshot("models")
        target = self.scroll_to_model(model)
        self.snapshot("target")
        label = real_controls.selected_label(self, target)
        self.click(target, f"选择 {model}")
        real_controls.check_selection(self, self.MODEL, label, "模型")
        self.click(self.MODEL, "重开模型列表")
        self.scroll_to_model(model)
        real_controls.verify_selected(self, target.tag, "模型")
        self.press_back("收起模型菜单")

    @staticmethod
    def popup_list(roots):
        return next((n for root in roots for n in root.flatten() if n.scrollable), None)

    def scroll_to_model(self, model):
        previous = None
        for _ in range(32):
            roots = self.ctx.driver.dump_semantics()
            target = self.model_row(roots, model)
            if target:
                return target
            node = self.popup_list(roots)
            if not node or node == previous:
                break
            self.scroll_node(node)
            previous = node
            self._settle_after_input("查看下一组模型")
        raise AssertionError("助手没有提供目标模型或其选项不可见")

    @staticmethod
    def model_row(roots, model):
        prefix = "unified_composer_model_option_"
        options = BySemantics(tag_prefix=prefix, clickable=True, enabled=True)
        rows = find_nodes(roots, options)
        # 先找完整标识，省略提供方时只接受唯一的模型或菜单名称。
        exact = [row.tag for row in rows if row.tag == prefix + model]
        matches = exact or [row.tag for row in rows if row.tag.removeprefix(prefix).endswith("/" + model)]
        if len(matches) > 1:
            raise AssertionError("模型标识有歧义，请指定提供方和模型名")
        tag = matches[0] if matches else real_controls.named_option(roots, options, model)
        return BySemantics(tag=tag, enabled=True) if tag else None

    def send_once(self):
        nonce = str(time.time_ns())[-8:]
        prompt, answer = f"Reply only OK{nonce}. No tools.", f"OK{nonce}"
        offset = self.events.stat().st_size
        self.send_message(prompt)
        return self.finish_turn(offset, prompt, answer)

    def finish_turn(self, offset, prompt, answer):
        self.ctx.driver.hide_keyboard()
        # 与真实 ACP 请求的 10 分钟期限一致。等待期间不重新点击发送。
        self.assert_visible(BySemantics(text=answer), "收到本轮助手回复", timeout=600)
        self.ctx.wait.wait_for_predicate(
            "电脑记录本轮正常结束", lambda _: self.confirm_prompt(offset), timeout=20,
        )
        self.verify_turn(prompt, answer, "reply")
        return prompt, answer

    def events_after(self, offset):
        with self.events.open("rb") as source:
            source.seek(offset)
            rows = [json.loads(line) for line in source if line.endswith(b"\n")]
        return [event for event in rows if event["host"] == self.host]

    def confirm_prompt(self, offset):
        rows = self.events_after(offset)
        calls = sum(row.get("method") == "session/prompt" for row in rows)
        if calls > 1:
            raise AssertionError("电脑为一次点击收到了多条请求")
        return calls == 1 and any(row.get("stop") == "end_turn" for row in rows)

    def verify_turn(self, prompt, answer, stage):
        self.assert_visible(BySemantics(text=answer), "核对本轮回复仍可见", timeout=45)
        real_controls.stable_turn(self, prompt, answer)
        self.snapshot(f"{stage}-{answer}")
        assert_unique_turn(real_controls.stable_turn(self, prompt, answer), prompt, answer)

    def reopen(self, turn):
        prompt, answer = turn
        self.ensure_drawer()
        target = getattr(self, "history_tag", None)
        if not target:
            target = self.locate_sent_thread()
            self.history_tag = target
        self.click(self.DRAWER_CLOSE_BUTTON, "关闭侧栏切换到空白会话")
        self.click(self.NEW_CONVERSATION_BUTTON, "离开刚才的会话")
        self.wait_visible(self.WELCOME_EMPTY, timeout=25)
        self.ensure_drawer()
        real_controls.reveal_history(self, target)
        offset = self.events.stat().st_size
        self.click(BySemantics(tag=target), "从历史列表重新打开本轮会话")
        self.ctx.wait.wait_for_predicate(
            "电脑收到历史请求", lambda _: any(row.get("method") == "dsh/sessionHistory"
                                        for row in self.events_after(offset)), timeout=30,
        )
        self.verify_turn(prompt, answer, "history")

    def locate_sent_thread(self):
        # 有些助手按最早更新时间排序。只认同一工作区中的本轮标题或刚才的选中项。
        real_controls.rewind_catalog(self)
        browser = BySemantics(tag="workspace-conversation-browser")
        for _ in range(12):
            threads = find_nodes(self.ctx.driver.dump_semantics(), self.thread_rows)
            matches = [t.tag for t in threads if any(self.first_prompt[:21] in n.text for n in t.flatten())]
            if len(matches) == 1:
                return matches[0]
            selected = [t.tag for t in threads if (t.selected or t.checked) and t.tag not in self.previous]
            if len(selected) == 1:
                return selected[0]
            self.scroll_node(self.wait_visible(browser))
        raise AssertionError("未找到本次发送的会话，禁止打开其他记录")


class RealDevice(RealRecordingDevice):
    """同一场景复用界面采集连接，保持语义定位和连续两次稳定才操作。"""

    def verify_package(self):
        from tools.e2e.core.device_apps import DEFAULT_APP_PACKAGE

        apk = self.repo_root / DEFAULT_APK_REL_PATH
        digest = hashlib.sha256(apk.read_bytes()).hexdigest()
        installed = self._run(["shell", "pm", "path", DEFAULT_APP_PACKAGE]).stdout.splitlines()
        path = next(row.removeprefix("package:") for row in installed if row.endswith("/base.apk"))
        actual = self._run(["shell", "sha256sum", path]).stdout.split()[0]
        if digest != actual:
            raise AssertionError("设备上安装的应用与本工作树构建的 APK 不一致")
        return actual

    def foreground_process(self):
        from tools.e2e.core.device_apps import DEFAULT_APP_PACKAGE

        result = self._run(["shell", "pidof", DEFAULT_APP_PACKAGE])
        return result.stdout.strip()

    def is_stopped(self):
        from tools.e2e.core.device_apps import DEFAULT_APP_PACKAGE

        result = self._run(["shell", "dumpsys", "activity", "activities", DEFAULT_APP_PACKAGE])
        return "state=STOPPED" in result.stdout or "mState=STOPPED" in result.stdout

    def connect_ui(self):
        import uiautomator2

        self.ui = uiautomator2.connect(self.serial)
        if not self.ui.info["screenOn"]:
            self.ui.screen_on()
            self._run(["shell", "wm", "dismiss-keyguard"])

    def dump_semantics(self):
        self.rotate_recording()
        return prune_layout_xml(self.ui.dump_hierarchy(root_in_active=True))


def background_cycle(chat, lock):
    driver = chat.ctx.driver
    pid = driver.foreground_process()
    action = "锁屏" if lock else "退到后台"
    if lock:
        driver.ui.screen_off()
    else:
        driver.ui.press("home")
    try:
        chat.ctx.wait.wait_for_predicate(
            f"{action}后应用已经停止显示", lambda _: driver.is_stopped(), timeout=16,
        )
        chat.ctx.evidence.record_assertion(f"{action}后应用已暂停")
    finally:
        if lock:
            driver.ui.screen_on()
            driver._run(["shell", "wm", "dismiss-keyguard"])
        driver.start_app(cold=False, clear_data=False)
    chat.assert_visible(BySemantics(text_contains="Relay"), f"{action}后自动恢复原连接", timeout=35)
    if not pid or pid != driver.foreground_process():
        raise AssertionError("进程发生重启，不能将本次记作前台恢复")
    chat.send_once()


@contextmanager
def temporary_outage(chat):
    driver = chat.ctx.driver
    port = urlsplit(chat.ctx.auth.origin).port
    chat.send_once()
    offset = chat.events.stat().st_size
    driver.ui.press("home")
    chat.ctx.wait.wait_for_predicate("应用进入后台", lambda _: driver.is_stopped())
    chat.ctx.wait.wait_for_predicate("电脑确认连接已释放", lambda _: any(
        r.get("code") == "CONNECTION_FAILED" for r in chat.events_after(offset)
    ), timeout=25)
    driver.remove_reverse_tcp(port)
    try:
        driver.start_app(cold=False, clear_data=False)
        status, _ = chat.wait_any((BySemantics(text_contains="离线"), BySemantics(text_contains="已断开")), timeout=35)
        chat.assert_visible(status, "暂停测试通道后明确显示离线")
        chat.snapshot("disconnected")
        yield
    finally:
        driver.reverse_tcp(port, port)


def unsent_draft(chat):
    answer = f"OK{str(time.time_ns())[-8:]}"
    prompt = f"Reply only {answer}. No tools."
    with temporary_outage(chat):
        offset = chat.events.stat().st_size
        chat.fill(chat.COMPOSER_INPUT, prompt, "在测试通道中断时输入新消息")
        send = BySemantics(tag="chat-composer-send")
        node = chat.assert_visible(send, "核对断线发送入口")
        if node.enabled:
            chat.click(send, "尝试向断开的通道发送")
        chat.ctx.driver.hide_keyboard()
        chat.assert_visible(BySemantics(tag="chat-composer-input", text=prompt), "没有投递的原文仍可编辑")
        bubbles = find_nodes(chat.ctx.driver.dump_semantics(), BySemantics(tag_prefix="message-bubble:"))
        if any(n.text == prompt for row in bubbles for n in row.flatten()):
            raise AssertionError("未发送消息不应留下本地气泡")
        chat.snapshot("draft")
    chat.assert_visible(BySemantics(text_contains="Relay"), "恢复连接后回到原会话", timeout=65)
    chat.assert_visible(BySemantics(tag="chat-composer-input", text=prompt), "重连不会擅自补发")
    if any(e.get("method") == "session/prompt" for e in chat.events_after(offset)):
        raise AssertionError("助手意外收到了不应派发的草稿")
    chat.click(BySemantics(tag="chat-composer-send", enabled=True), "手动发送保留的原稿")
    chat.finish_turn(offset, prompt, answer)


def switch_during_disconnect(chat):
    driver = chat.ctx.driver
    pid = driver.foreground_process()
    next_agent = "pi" if chat.agent != "pi" else "antigravity"
    other_host = chat.ctx.auth.host_name + "B"
    with temporary_outage(chat):
        real_controls.inspect_offline_choices(chat, next_agent, other_host)
    chat.assert_visible(BySemantics(text_contains="Relay"), "确认原电脑已重连再选择助手", timeout=65)
    chat.switch_agent(next_agent)
    real_controls.select_host(chat, other_host)
    # 第二台验收电脑只启用 Pi，切换后从界面确认其实际助手。
    chat.switch_agent("pi")
    chat.prepare("second-host-default")
    chat.send_once()
    real_controls.select_host(chat, chat.ctx.auth.host_name)
    if pid != driver.foreground_process():
        raise AssertionError("切换前后应用进程发生变化")


def exercise_chat(chat, args, scenario_name):
    if scenario_name == "agent_history_and_send":
        real_controls.inspect_menus(chat)
    if args.model:
        chat.select_model(args.model)
    if scenario_name == "agent_session_controls":
        real_controls.controls(chat)
        chat.send_once()
        return
    if scenario_name == "agent_send_failure":
        unsent_draft(chat)
        return
    if scenario_name == "agent_switch_during_disconnect":
        switch_during_disconnect(chat)
        return
    turn = chat.send_once()
    chat.first_prompt = turn[0]
    if scenario_name == "agent_foreground_recovery":
        background_cycle(chat, False)
        background_cycle(chat, True)
        return
    if scenario_name not in ("agent_history_and_send", "agent_message_identity"):
        raise AssertionError("此场景未完成，不能判定通过")
    chat.reopen(turn)
    return turn


def run_real_agent(args, evidence, report_dir, scenario_name, repo_root):
    driver = RealDevice(serial=args.device, repo_root=repo_root)
    with driver.exclusive_session():
        driver.ready_user()
        driver.connect_ui()
        evidence.driver = driver
        report_dir.mkdir(parents=True, exist_ok=True)
        video = report_dir / "screen.webm" if args.record else None
        return exercise_agent(driver, args, evidence, report_dir, scenario_name, video)


def exercise_agent(driver, args, evidence, report_dir, scenario_name, video):
    auth, config = real_endpoint()
    evidence.add_secret(auth.fixture_token)
    evidence.add_secret(auth.fixture_account)
    port = urlsplit(auth.origin).port
    driver.reverse_tcp(port, port)
    try:
        context = E2ERuntimeContext(
            driver=driver, wait=SmartWait(driver, poll_interval=0.12), evidence=evidence, auth=auth,
            repo_root=driver.repo_root, report_dir=report_dir, clear_app_state=False,
        )
        digest = driver.verify_package()
        (report_dir / "apk.sha256").write_text(digest + "\n", encoding="ascii")
        chat = RealChat(context)
        chat.events = Path(config["events"])
        chat.host = auth.host_name
        chat.connect(args.agent)
        with driver.recording(video):
            chat.prepare()
            exercise_chat(chat, args, scenario_name)
        repeat_checks(chat, args, scenario_name, video)
    finally:
        driver.remove_reverse_tcp(port)
    return auth


def repeat_checks(chat, args, scenario_name, video):
    recovery = scenario_name == "agent_foreground_recovery"
    if not recovery and scenario_name not in ("agent_history_and_send", "agent_message_identity"):
        return
    for index in range(1, args.rounds):
        segment = video.with_name(f"round-{index + 1}.webm") if video else None
        with chat.ctx.driver.recording(segment):
            if recovery:
                background_cycle(chat, False)
                background_cycle(chat, True)
            else:
                next_turn(chat, index + 1 == args.rounds)


def next_turn(chat, last):
    turn = chat.send_once()
    if last:
        chat.reopen(turn)
