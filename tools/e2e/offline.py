"""本地和 CI 共用的离线验收入口。设备场景由独立模拟器任务显式运行。"""

import os

import pytest

if __name__ == "__main__":
    # 本机可能留有真机验收的环境开关，离线进程及其子进程都不应继承。
    os.environ.pop("OAI_E2E_LIVE", None)
    raise SystemExit(pytest.main(["-q", "-p", "no:cacheprovider", "tools/e2e", "--ignore=tools/e2e/scenarios"]))
