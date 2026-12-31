"""真实 Host 场景绝不能误连模拟后端或清空日用机。"""

import pytest

from tools.e2e import run as cli


def test_real_agent_requires_explicit_emulator_and_host():
    name = "agent_history_and_send"
    assert cli._parse_scenarios([name]) == [name]
    for args in ([], ["--auth-mode", "real-host", "--device", "physical-device"]):
        with pytest.raises(SystemExit):
            list(cli.run_scenarios(["--scenario", name, *args]))


def test_real_chain_routes_and_repeated_bubbles_fail():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_agent import assert_unique_turn

    assert len([s for s in cli._available_scenarios() if s.startswith("agent_")]) >= 6
    turn = [SemanticNode(f"message-bubble:{text}", "", text, "", (1, 1, 80, 15), (40, 8)) for text in ("question", "answer")]
    assert_unique_turn(turn, "question", "answer")
    for index in (0, 1):
        with pytest.raises(AssertionError):
            assert_unique_turn([*turn, turn[index]], "question", "answer")
        with pytest.raises(AssertionError):
            assert_unique_turn(turn[index:], "question", "missing")


def test_available_menu_without_actual_value_is_not_ready():
    from tools.e2e.core import BySemantics, SemanticNode
    from tools.e2e.real_controls import ready_label

    def read(value):
        node = SemanticNode("picker", "", value, "", (1, 1, 80, 15), (40, 8))
        return ready_label([node], BySemantics(tag="picker"))

    assert read("跟随后端默认") is None
    assert read("Select model") is None
    assert read("思考强度") is None
    assert read("Permissions") is None
    assert read("2api/deepseek-flash") == "2api/deepseek-flash"


def test_preloaded_thread_below_footer_is_not_a_click_target():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import row_in_view

    def element(tag, top, bottom):
        return SemanticNode(tag, "", "", "", (10, top, 400, bottom), (205, (top + bottom) // 2))

    browser = element("workspace-conversation-browser", 510, 2020)
    footer = element("drawer-agent-switcher", 2021, 2160)
    assert not row_in_view(element("thread", 2017, 2149), browser, footer)
    assert row_in_view(element("thread", 1300, 1410), browser, footer)


def test_message_order_is_checked_during_list_repositioning():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import ordered_turn

    def row(text, y):
        return SemanticNode("message-bubble:" + text, "", text, "", (1, y, 90, y + 40), (45, y + 20))

    question, answer = row("question", 140), row("answer", 300)
    assert ordered_turn([answer], "question", "answer") is False
    assert ordered_turn([question, answer], "question", "answer")
    with pytest.raises(AssertionError):
        ordered_turn([row("question", 550), answer], "question", "answer")
    with pytest.raises(AssertionError):
        ordered_turn([question, row("question", 190), answer], "question", "answer")


def test_native_choice_needs_operable_row_and_keeps_current_selection():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import visible_choice

    def entry(value, **flags):
        return SemanticNode("option_" + value, "", value, "", (0, 0, 80, 40), (40, 20), **flags)

    rows = [
        entry("当前", clickable=True), entry("已选", clickable=True, checked=True),
        entry("只有文案"), entry("不可用", clickable=True, enabled=False),
    ]
    assert visible_choice(rows, "option_", "当前") is None
    target = entry("可切换", clickable=True)
    assert visible_choice([*rows, target], "option_", "当前") == (target, "可切换")


def test_older_reply_cannot_jump_to_the_bottom_when_history_pages_move():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import ordered_turn

    def row(value, y):
        return SemanticNode("message-bubble:" + value, "", value, "", (1, y, 90, y + 12), (45, y + 6))

    replies = ["OK" + str(i) for i in range(1, 10)]
    current = [row("问10", 140), row("OK10", 210)]
    assert ordered_turn(current, "问10", "OK10", replies)
    assert ordered_turn([row("OK9", 70), *current], "问10", "OK10", replies)
    with pytest.raises(AssertionError, match="上一轮"):
        ordered_turn([row("OK3", 70), *current], "问10", "OK10", replies)


def test_recording_rotates_before_emulator_deadline_and_checks_every_segment(tmp_path, monkeypatch):
    import time
    from types import SimpleNamespace

    from tools.e2e.real_agent import RealDevice

    now = [0.0]
    device = RealDevice("emulator-example")
    calls = []
    device.recording_command = lambda *args: calls.append(args)
    device.ui = SimpleNamespace(dump_hierarchy=lambda **kwargs: "<hierarchy/>")
    monkeypatch.setattr("shutil.which", lambda command: command)
    monkeypatch.setattr(time, "monotonic", lambda: now[0])
    checked = []
    monkeypatch.setattr("tools.e2e.streaming.subprocess.run", lambda args, **kwargs:
                        checked.append(args[-1]) or SimpleNamespace(stdout="2", returncode=0))
    first = tmp_path / "screen.webm"
    with device.recording(first):
        for now[0] in (4, 130, 140, 270):
            device.dump_semantics()
    assert [c[0] for c in calls] == ["start", "stop"] * 3
    names = [c[-1] for c in calls if c[0] == "start"]
    assert names[0] == str(first) and len(set(names)) == 3
    assert checked == names
