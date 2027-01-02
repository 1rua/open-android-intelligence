"""真实验收必须有明确的后台设置及菜单证据，不得修改用户的实际设置。"""

import json
from types import SimpleNamespace

import pytest

from tools.e2e import real_controls
from tools.e2e.core import E2ERuntimeContext, EvidenceRecorder, SemanticNode, SmartWait
from tools.e2e.real_agent import RealChat
from tools.e2e.test_real_agent import verify_archive


def test_archive_cleanup_keeps_original_failure(tmp_path):
    failed = verify_archive(tmp_path, [], fail="both")
    assert failed.returncode == 1
    assert "真实 Host 未能就绪" in failed.stderr
    assert "关闭验收电脑失败" in failed.stderr
    assert "外部清理详情" not in failed.stderr


def node(text="", tag="", **properties):
    return SemanticNode(tag, "", text, "", (0, 0, 80, 40), (40, 20), **properties)


@pytest.mark.parametrize("stop", ["end_turn", "refusal", ""])
def test_verification_notice_stops_before_reply_timeout(tmp_path, stop):
    prompt = node("本次独立测试", "message-bubble:user")
    alert = node("⚠ Verification Required", "message-bubble:reply")
    samples = iter([[prompt, alert], [prompt, alert]])
    driver = SimpleNamespace(hide_keyboard=lambda: None, dump_semantics=lambda: next(samples))
    evidence = SimpleNamespace(driver=driver)
    chat = RealChat(SimpleNamespace(driver=driver, wait=SmartWait(driver, poll_interval=0), evidence=evidence))
    chat.host = "test"
    chat.events = tmp_path / "events.jsonl"
    chat.events.write_text('{"host":"test","method":"session/prompt"}\n{"host":"test","stop":"' + stop + '"}\n')
    with pytest.raises(AssertionError, match="账号验证") as failure:
        chat.finish_turn(0, prompt.text, "OK12345678")
    assert prompt.text not in str(failure.value)
    assert evidence.driver is None


def test_reply_needs_one_request_and_a_later_stop_from_that_host(tmp_path):
    chat = RealChat(SimpleNamespace())
    chat.host = "test"
    chat.events = tmp_path / "events.jsonl"
    start = '{"host":"test","method":"session/prompt"}\n'
    end = '{"host":"test","stop":"end_turn"}\n'
    chat.events.write_text(end + start + end.replace("test", "other"))
    assert chat.prompt_stop(0) is None
    chat.events.write_text(start + end)
    assert chat.prompt_stop(0) == "end_turn"
    chat.events.write_text(start + start + end)
    with pytest.raises(AssertionError, match="多条请求"):
        chat.prompt_stop(0)


def test_verification_requires_the_current_exchange():
    prompt = node("本次问题", "message-bubble:question")
    alert = node("Verification Required", "message-bubble:alert")
    assert not real_controls.reply_available([alert, prompt], prompt.text, "OK")
    assert not real_controls.reply_available([prompt, node(alert.text, "menu")], prompt.text, "OK")
    assert real_controls.reply_available([alert, prompt, node("OK", "message-bubble:reply")], prompt.text, "OK")
    later = node("Reply only OK23456789. No tools.", "message-bubble:later")
    assert not real_controls.reply_available([prompt, later, alert], prompt.text, "OK")


def test_verification_does_not_pass_when_a_short_answer_is_also_visible():
    rows = [node(text, f"message-bubble:{index}") for index, text in
            enumerate(["本轮", "OK", "⚠️ Verification Required\n测试验证地址"])]
    with pytest.raises(AssertionError, match="账号验证") as failure:
        real_controls.reply_available(rows, "本轮", "OK")
    assert "测试验证地址" not in str(failure.value)


def background_row(*, enabled=True, checked=False, detail="手机控制 已关闭"):
    return node(clickable=True, enabled=enabled, checked=checked, children=(node("允许后台任务"), node(detail)))


def test_background_off_needs_current_account_and_consistent_state():
    assert real_controls.background_disabled([background_row()])
    for roots in ([], [node("手机控制 已关闭")], [background_row(enabled=False)],
                  [background_row(checked=True)], [background_row(detail="手机控制 已开启")],
                  [background_row(), background_row(checked=True)]):
        assert not real_controls.background_disabled(roots)


def test_recovery_refuses_to_send_or_toggle_when_background_is_enabled():
    visited = []

    def verify(_name, predicate, **_):
        assert predicate([background_row(checked=True, detail="手机控制 已开启")]), "没有关闭后台任务"

    chat = SimpleNamespace(
        ensure_drawer=lambda: None, click=lambda selector, _: visited.append(selector.tag or selector.text),
        ctx=SimpleNamespace(wait=SimpleNamespace(wait_for_predicate=verify)),
    )
    with pytest.raises(AssertionError, match="没有关闭后台任务"):
        real_controls.verify_background_setting(chat)
    assert visited == ["drawer-settings-button", "连接与账号"]


def test_menu_rejects_disabled_alternatives_or_wrong_initial_permission():
    prefix = "session_quick_control_permission_option_"
    current = node("build", prefix + "build", selected=True, clickable=True)
    disabled = node("plan", prefix + "plan", enabled=False, clickable=True)
    enabled = node("plan", prefix + "plan", clickable=True)
    assert not real_controls.operable_menu([current, disabled], prefix, "build", require_selection=True)
    assert not real_controls.operable_menu([current, enabled], prefix, "plan", require_selection=True)
    assert real_controls.operable_menu([current, enabled], prefix, "build", require_selection=True)
    # 长模型列表的勾选项可能在屏幕下方，已显示的冲突选中项仍然必须拒绝。
    assert not real_controls.operable_menu([current, enabled], prefix, "冲突")
    assert real_controls.operable_menu([enabled], prefix, "其他模型")


class CommandDevice:
    """通过语义树模拟测试设备，实际运行页面的点击、输入和等待。"""

    def __init__(self, events):
        self.events = events
        self.drawer = True
        self.draft = ""
        self.sent = []
        self.history = "OAI 菜单验收"
        self.skill = "isolated-test-skill"
        self.thread = "workspace-thread:test:remote_dGhyZWFk"

    def call(self, method, result="ok"):
        with self.events.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps({"host": "测试电脑", "method": method, "result": result}) + "\n")

    def dump_semantics(self):
        def node(tag, index, text="", **attrs):
            center_y = (index + 1) * 30
            return SemanticNode(tag, "", text, "", (20, center_y - 10, 80, center_y + 10), (50, center_y), **attrs)

        if self.drawer:
            return [
                node("workspace-conversation-browser", 0),
                node("workspace-group-header:test", 1, "测试电脑"),
                node(self.thread, 2, clickable=True),
                node("drawer-agent-switcher", 6, "Codex"),
                node("drawer-host-switcher", 7, "测试电脑"),
            ]
        nodes = [node("chat-workbench-root", 0), node("chat-timeline", 1),
                 node("chat-composer-input", 2, self.draft, editable=True, focused=True),
                 node("message-bubble:history", 6, self.history)]
        if self.draft == "/":
            nodes.append(node("chat-command-item:/permission", 3, clickable=True))
        if self.draft == "/sk":
            nodes.append(node("chat-command-item:/skills", 3, clickable=True))
        if self.draft == "$":
            nodes.append(node("chat-command-item:$other", 3, clickable=True))
        if self.draft == f"${self.skill[:3]}":
            nodes.append(node(f"chat-command-item:${self.skill}", 3, clickable=True))
        if self.draft:
            nodes.append(node("chat-composer-send", 4, clickable=True))
        if self.sent:
            nodes.append(node("chat-command-result", 5, f"${self.skill}"))
        return nodes

    def tap_point(self, _x, y):
        if self.drawer and y == 90:
            self.drawer = False
            self.call("codex.app.transfer.commit")
            self.call("dsh/skills")
        elif y == 120 and self.draft == f"${self.skill[:3]}":
            self.draft = f"${self.skill} "
        elif y == 120 and self.draft == "/sk":
            self.draft = "/skills "
        elif y == 150:
            self.sent.append(self.draft.strip())
            self.draft = ""
            self.call("dsh/skills")

    def input_text(self, value, *, clear_first):
        assert clear_first
        self.draft = value

    def hide_keyboard(self):
        if self.sent:
            raise AssertionError("发送后再按返回键会误关命令回执")
        return False

    def capture_screenshot_bytes(self):
        return b""


def command_chat(tmp_path):
    events = tmp_path / "events.jsonl"
    events.touch()
    device = CommandDevice(events)
    context = E2ERuntimeContext(device, SmartWait(device, poll_interval=0, include_layout_on_timeout=False), EvidenceRecorder(),
                                SimpleNamespace(), report_dir=tmp_path)
    chat = RealChat(context)
    chat.events = events
    chat.host = "测试电脑"
    chat.agent = "codex"
    return chat, device


def test_codex_acceptance_uses_the_existing_thread_and_sends_only_the_readonly_command(tmp_path):
    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)

    exercise_codex_commands(chat, "thread", device.skill)

    assert device.sent == ["/skills"]
    assert chat.ctx.evidence.steps
    assert device.skill not in json.dumps([step.to_json_dict() for step in chat.ctx.evidence.steps])


@pytest.mark.parametrize("method,result", [
    ("codex.app.transfer.commit", "ok"), ("turn/start", "ok"), ("thread/start", "failed"),
])
def test_codex_acceptance_rejects_unexpected_calls_after_opening(tmp_path, method, result):
    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)
    original = device.input_text

    def type_and_dispatch(value, *, clear_first):
        original(value, clear_first=clear_first)
        if value == "$":
            device.call(method, result)

    device.input_text = type_and_dispatch
    with pytest.raises(AssertionError, match="分片调用|创建会话"):
        exercise_codex_commands(chat, "thread", device.skill)
    assert not device.sent


def test_codex_refuses_to_open_an_ambiguous_workspace(tmp_path):
    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)
    original = device.dump_semantics

    def duplicate_workspace():
        return [*original(), node("测试电脑", "workspace-group-header:other")]

    device.dump_semantics = duplicate_workspace
    with pytest.raises(AssertionError, match="工作区"):
        exercise_codex_commands(chat, "thread", device.skill)
    assert device.drawer and not device.sent


def test_codex_rechecks_the_draft_after_dismissing_the_keyboard(tmp_path):
    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)
    device.hide_keyboard = lambda: setattr(device, "draft", "其他原稿")
    with pytest.raises(AssertionError, match="原稿") as failure:
        exercise_codex_commands(chat, "thread", device.skill)
    assert not device.sent
    assert "其他原稿" not in str(failure.value)


def test_codex_does_not_replace_an_unexpected_draft(tmp_path):
    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)
    device.draft = "原有输入"
    with pytest.raises(AssertionError, match="原稿"):
        exercise_codex_commands(chat, "thread", device.skill)
    assert device.draft == "原有输入" and not device.sent


def test_codex_rechecks_history_before_sending_the_command(tmp_path):
    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)
    device.hide_keyboard = lambda: setattr(device, "history", "其他会话")
    with pytest.raises(AssertionError, match="会话"):
        exercise_codex_commands(chat, "thread", device.skill)
    assert not device.sent


@pytest.mark.parametrize("prefix", ["$iso", "/sk"])
def test_codex_candidate_cannot_overwrite_an_edited_prefix(tmp_path, prefix):
    from dataclasses import replace

    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)
    original = device.dump_semantics
    captures = 0

    def capture():
        nonlocal captures
        if device.draft == prefix:
            captures += 1
        return b""

    def sample():
        # 前缀发生变化，屏幕上仍然显示同一个候选项。
        roots = original()
        if device.draft == prefix and captures >= 2:
            roots[2] = replace(roots[2], text=prefix + "i")
        return roots

    device.capture_screenshot_bytes = capture
    device.dump_semantics = sample
    with pytest.raises(AssertionError, match="原稿"):
        exercise_codex_commands(chat, "thread", device.skill)
    assert device.draft == prefix and not device.sent


def test_codex_send_needs_positive_thread_evidence(tmp_path):
    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)
    original = device.dump_semantics
    device.hide_keyboard = lambda: setattr(device, "dump_semantics", lambda: [
        n for n in original() if not n.tag.startswith("message-bubble:")
    ])
    with pytest.raises(AssertionError, match="会话"):
        exercise_codex_commands(chat, "thread", device.skill)
    assert not device.sent


@pytest.mark.parametrize("extra", ["  ", "\n", "\t"])
def test_codex_rejects_added_whitespace_before_send(tmp_path, extra):
    from tools.e2e.real_codex_commands import exercise_codex_commands

    chat, device = command_chat(tmp_path)
    device.hide_keyboard = lambda: setattr(device, "draft", "/skills" + extra)
    with pytest.raises(AssertionError, match="原稿"):
        exercise_codex_commands(chat, "thread", device.skill)
    assert device.draft == "/skills" + extra and not device.sent


@pytest.mark.parametrize("prefix", ["/", "$"])
def test_codex_cannot_replace_an_edited_trigger(tmp_path, prefix):
    chat, device = command_chat(tmp_path)
    device.drawer = False
    device.draft = prefix + " "
    chat.seed_text = device.history
    with pytest.raises(AssertionError, match="原稿"):
        chat.fill(chat.COMPOSER_INPUT, prefix + "x", "筛选候选", previous=prefix)
    assert device.draft == prefix + " "
