"""在真实验收流程中验证恢复失败不会替换先前的异常。"""

from asyncio import CancelledError
from traceback import format_exception

import pytest

from tools.e2e import real_agent
from tools.e2e.core import E2EDeviceError
from tools.e2e.test_real_agent import outage_screen


def unavailable(*args, **kwargs):
    raise E2EDeviceError("设备私密详情")


@pytest.mark.parametrize("failure", [AssertionError, CancelledError])
def test_reverse_failure_does_not_replace_original(failure):
    chat, _ = outage_screen()
    chat.ctx.driver.reverse_tcp = unavailable
    original = failure("断线验收中止")
    with pytest.raises(failure) as caught, real_agent.temporary_outage(chat):
        raise original
    assert caught.value is original
    assert original.__notes__ == ["无法恢复验收使用的 ADB 反向转发"]
    assert "设备私密详情" not in "".join(format_exception(original))


@pytest.mark.parametrize("failure", [AssertionError, CancelledError])
@pytest.mark.parametrize("lock", [True, False])
def test_background_cleanup_continues_and_preserves_original(failure, lock):
    chat, actions = outage_screen()
    original = failure("验收中止")

    def abort(*args, **kwargs):
        raise original

    def restore(**options):
        actions.append(options)
        unavailable()

    driver = chat.ctx.driver
    driver.ui.screen_off = lambda: None
    driver.ui.screen_on = unavailable
    driver._run = unavailable
    driver.start_app = restore
    chat.ctx.wait.wait_for_predicate = abort
    with pytest.raises(failure) as caught:
        real_agent.background_cycle(chat, lock)
    assert caught.value is original
    assert actions == [{"cold": False, "clear_data": False}]
    expected = ["无法点亮验收设备", "无法解除验收设备锁屏"] if lock else []
    assert original.__notes__ == [*expected, "无法恢复验收应用前台"]
    assert "设备私密详情" not in "".join(format_exception(original))
