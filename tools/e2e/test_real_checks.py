"""真实验收必须有明确的后台设置及菜单证据，不得修改用户的实际设置。"""

from types import SimpleNamespace

import pytest

from tools.e2e import real_controls
from tools.e2e.core import SemanticNode
from tools.e2e.test_real_agent import verify_archive


def test_archive_cleanup_keeps_original_failure(tmp_path):
    failed = verify_archive(tmp_path, [], fail="both")
    assert failed.returncode == 1
    assert "真实 Host 未能就绪" in failed.stderr
    assert "关闭验收电脑失败" in failed.stderr
    assert "外部清理详情" not in failed.stderr


def node(text="", tag="", **properties):
    return SemanticNode(tag, "", text, "", (0, 0, 80, 40), (40, 20), **properties)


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
