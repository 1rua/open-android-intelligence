"""真实验收必须有明确的后台设置及菜单证据，不得修改用户的实际设置。"""

from types import SimpleNamespace

import pytest

from tools.e2e import real_controls
from tools.e2e.core import SemanticNode, SmartWait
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
