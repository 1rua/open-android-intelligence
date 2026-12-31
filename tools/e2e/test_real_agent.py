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
