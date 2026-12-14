"""按需通过统一运行器执行 Android 真机或模拟器场景。"""

import os

import pytest

from .chat_smoke import SCENARIO_NAME


@pytest.mark.skipif(
    os.environ.get("OAI_E2E_LIVE") != "1",
    reason="按需 Android E2E 场景，请使用 python3 tools/e2e/run.py --scenario chat_smoke 执行",
)
def test_chat_smoke() -> None:
    """按需真机/模拟器冒烟测试入口（仅在 OAI_E2E_LIVE=1 时执行）。"""
    from tools.e2e.run import main as e2e_main

    exit_code = e2e_main(["--scenario", SCENARIO_NAME, "--verbose"])
    assert exit_code == 0
