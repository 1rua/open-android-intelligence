"""Android E2E 测试框架核心底座单元测试套件。"""

from __future__ import annotations

import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any
from unittest.mock import patch

import pytest

# 确保直接调用 `pytest tools/e2e/test_e2e_framework.py` 时也能按相对路径找到仓库根目录
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from tools.e2e.core import (
    AdbAndroidDriver,
    E2EDeviceError,
    resolve_repo_root,
    resolve_toolchains_root,
)


def test_resolve_roots_and_driver_fallbacks(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """验证相对路径工具链解析、adb 超时、语义树多级回退及安全输入转义。"""
    repo_root = resolve_repo_root()
    assert (repo_root / "apps/android").is_dir()

    custom_tc = tmp_path / "custom_tc"
    custom_tc.mkdir()
    monkeypatch.setenv("OAI_TOOLCHAINS_ROOT", str(custom_tc))
    assert resolve_toolchains_root(repo_root) == custom_tc
    monkeypatch.delenv("OAI_TOOLCHAINS_ROOT", raising=False)
    tc_resolved = resolve_toolchains_root(repo_root)
    assert tc_resolved.name == ".toolchains"

    check_layout_fallback(repo_root)
    check_command_timeout(repo_root)


def check_layout_fallback(repo_root):
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=repo_root, command_timeout=3.0)
    calls: list[list[str]] = []

    def fake_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        calls.append(cmd)
        assert "timeout" in kwargs and kwargs["timeout"] > 0
        if "devices" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
            )
        if "/dev/tty" in cmd:
            # 模拟 /dev/tty 失败
            return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="permission denied")
        if "/sdcard/window_dump.xml" in cmd and "dump" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="UI dumped", stderr="")
        if "cat" in cmd and "/sdcard/window_dump.xml" in cmd:
            return subprocess.CompletedProcess(
                cmd,
                0,
                stdout='<hierarchy><node text="FallbackOk" resource-id="fb-tag" bounds="[0,0][100,100]" clickable="true" enabled="true"/></hierarchy>',
                stderr="",
            )
        if "dumpsys" in cmd and "input_method" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="mInputShown=false\n", stderr="")
        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

    with patch("subprocess.run", side_effect=fake_run):
        nodes = driver.dump_semantics()
        assert len(nodes) == 1
        assert nodes[0].tag == "fb-tag"

        # 键盘未弹出时 hide_keyboard 不应误发送 KEYCODE_BACK
        assert driver.hide_keyboard() is False
        assert not any("keyevent" in c and "4" in c for c in calls)

        # 验证 input_text 会转义空格为 %s 且加单引号保护特殊字符
        driver.input_text("http://127.0.0.1:8080/a b&c")
        shell_cmds = [c[-1] for c in calls if "shell" in c and "input text" in c[-1]]
        assert shell_cmds
        assert "%s" in shell_cmds[-1]
        assert "'" in shell_cmds[-1]



def check_command_timeout(repo_root):
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=repo_root, command_timeout=3.0)
    # 验证命令超时抛出 E2EDeviceError
    def timeout_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        if "devices" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
            )
        raise subprocess.TimeoutExpired(cmd=cmd, timeout=kwargs["timeout"])

    with patch("subprocess.run", side_effect=timeout_run):
        with pytest.raises(E2EDeviceError, match="超时"):
            driver.tap_point(10, 20)


def test_start_app_resolves_active_launcher_alias_and_fallbacks() -> None:
    """验证 MainActivityThemed 被禁用时 start_app 自动解析并拉起活跃 LAUNCHER 组件及兜底回退。"""
    repo_root = resolve_repo_root()
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=repo_root, command_timeout=3.0)
    started_components: list[list[str]] = []

    def fake_classic_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        if "devices" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
            )
        if "resolve-activity" in cmd:
            return subprocess.CompletedProcess(
                cmd,
                0,
                stdout="priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\ncom.openandroidintelligence.mobile/.MainActivityClassic\n",
                stderr="",
            )
        if "am" in cmd and "start" in cmd:
            started_components.append(cmd)
            return subprocess.CompletedProcess(cmd, 0, stdout="Status: ok\nComplete\n", stderr="")
        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

    with patch("subprocess.run", side_effect=fake_classic_run):
        driver.start_app(clear_data=True)
    assert len(started_components) == 1
    assert "com.openandroidintelligence.mobile/.MainActivityClassic" in started_components[0]

    check_missing_alias(driver)


def check_missing_alias(driver):
    # 场景 2：resolve-activity 失败且 .MainActivityThemed 报 Error type 3 时，应回退到 .MainActivity
    fallback_cmds: list[list[str]] = []

    def fake_fallback_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        if "devices" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
            )
        if "resolve-activity" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="No activity found\n", stderr="")
        if "am" in cmd and "start" in cmd:
            fallback_cmds.append(cmd)
            if any("MainActivityThemed" in arg for arg in cmd):
                return subprocess.CompletedProcess(
                    cmd,
                    0,
                    stdout="Error type 3\nError: Activity class {com.openandroidintelligence.mobile/com.openandroidintelligence.mobile.MainActivityThemed} does not exist.\n",
                    stderr="",
                )
            return subprocess.CompletedProcess(cmd, 0, stdout="Status: ok\n", stderr="")
        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

    with patch("subprocess.run", side_effect=fake_fallback_run):
        driver.start_app(cold=True, clear_data=False)
    assert len(fallback_cmds) == 2
    assert any("MainActivityThemed" in arg for arg in fallback_cmds[0])
    assert any(arg.endswith("/.MainActivity") for arg in fallback_cmds[1])


def test_driver_multiuser_propagation_and_pm_clear_failure(tmp_path: Path) -> None:
    """验证多用户环境下（如 User 10）各 pm/am 命令均自动携带 `--user 10` 及清理失败报错。"""
    repo_root = resolve_repo_root()
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=repo_root, command_timeout=3.0)
    recorded_cmds: list[list[str]] = []

    def fake_user10_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        recorded_cmds.append(cmd)
        if "devices" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
            )
        if "get-current-user" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="10\n", stderr="")
        if "pm" in cmd and "path" in cmd:
            if "--user" in cmd and "10" in cmd:
                return subprocess.CompletedProcess(
                    cmd, 0, stdout="package:/data/app/mock/base.apk\n", stderr=""
                )
            return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="")
        if "pm" in cmd and "clear" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="Success\n", stderr="")
        if "resolve-activity" in cmd:
            return subprocess.CompletedProcess(
                cmd,
                0,
                stdout="com.openandroidintelligence.mobile/.MainActivityThemed\n",
                stderr="",
            )
        if "am" in cmd and "start" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="Status: ok\nComplete\n", stderr="")
        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

    with patch("subprocess.run", side_effect=fake_user10_run):
        assert driver.get_current_user_id() == 10
        assert driver.is_package_installed() is True
        driver.start_app(clear_data=True)
        driver.start_app(cold=True, clear_data=False)

    assert any(cmd[-4:] == ["path", "--user", "10", "com.openandroidintelligence.mobile"] for cmd in recorded_cmds)
    assert any(cmd[-4:] == ["clear", "--user", "10", "com.openandroidintelligence.mobile"] for cmd in recorded_cmds)
    assert any(cmd[-4:] == ["force-stop", "--user", "10", "com.openandroidintelligence.mobile"] for cmd in recorded_cmds)
    resolve_cmds = [cmd for cmd in recorded_cmds if "resolve-activity" in cmd]
    assert resolve_cmds and all("--user" in c and "10" in c for c in resolve_cmds)
    start_cmds = [cmd for cmd in recorded_cmds if "am" in cmd and "start" in cmd]
    assert len(start_cmds) == 2 and all("--user" in c and "10" in c for c in start_cmds)
    check_existing_install(driver, tmp_path)
    check_clear_failure(driver)


def check_existing_install(driver, tmp_path):
    # 验证若某用户尚未启用设备上已安装 APK，install_apk_if_needed 会调用 pm install-existing --user 10
    existing_calls: list[list[str]] = []
    fake_apk = tmp_path / "dummy.apk"
    fake_apk.write_bytes(b"PK\x03\x04dummy")
    user10_installed = False

    def fake_install_existing_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        nonlocal user10_installed
        existing_calls.append(cmd)
        if "devices" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
            )
        if "get-current-user" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="10\n", stderr="")
        if "pm" in cmd and "path" in cmd:
            if "--user" in cmd and "10" in cmd and not user10_installed:
                return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="")
            return subprocess.CompletedProcess(
                cmd, 0, stdout="package:/data/app/mock/base.apk\n", stderr=""
            )
        if "install-existing" in cmd:
            user10_installed = True
            return subprocess.CompletedProcess(
                cmd, 0, stdout="Package com.openandroidintelligence.mobile installed for user: 10\n", stderr=""
            )
        return subprocess.CompletedProcess(cmd, 0, stdout="Success\n", stderr="")

    with patch("subprocess.run", side_effect=fake_install_existing_run):
        assert driver.install_apk_if_needed(apk_path=fake_apk) is True
    assert any("install-existing" in c and "--user" in c and "10" in c for c in existing_calls)

    trash_dir = resolve_repo_root() / ".worktrees" / "trash"
    trash_dir.mkdir(parents=True, exist_ok=True)
    shutil.move(str(fake_apk), str(trash_dir / f"ut-dummy-apk-{int(time.time() * 1000)}.apk"))


def check_clear_failure(driver):
    # 验证 pm clear --user 10 输出 Failed 时明确抛出 E2EDeviceError
    def fake_clear_failed_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        if "devices" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
            )
        if "get-current-user" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="10\n", stderr="")
        if "pm" in cmd and "clear" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="Failed\n", stderr="")
        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

    with patch("subprocess.run", side_effect=fake_clear_failed_run):
        with pytest.raises(E2EDeviceError, match="清理应用数据失败"):
            driver.start_app(clear_data=True)
