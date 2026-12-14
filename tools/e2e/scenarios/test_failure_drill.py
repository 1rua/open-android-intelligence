"""按需通过统一运行器执行 Android 真机或模拟器场景。"""

import os

import pytest

from tools.e2e.scenarios.failure_drill import SCENARIO_NAME, IntentionalDrillTimeoutError


@pytest.mark.skipif(
    os.environ.get("OAI_E2E_LIVE") != "1",
    reason="按需 Android E2E 场景，请使用 python3 tools/e2e/run.py --scenario failure_drill 执行",
)
def test_failure_drill() -> None:
    """按需失败演练只接受首屏就绪后的故意断言超时。"""
    from tools.e2e.run import run_scenarios

    (result,) = run_scenarios(["--scenario", SCENARIO_NAME])
    assert isinstance(result.execution_error, IntentionalDrillTimeoutError), result.error_summary or "故意缺失断言未超时"
    assert result.cleanup_error is None and result.report_error is None, result.error_summary
