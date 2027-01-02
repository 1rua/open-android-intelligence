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

# 确保直接调用 `pytest tools/e2e/test_emulator_snapshot.py` 时也能按相对路径找到仓库根目录
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from tools.e2e.core import (
    AdbAndroidDriver,
    AuthEnvironmentManager,
    E2EDeviceError,
    resolve_repo_root,
)


class SnapshotProbe:
    snapshot_loaded = False
    post_load_device_probes = 0
    post_load_boot_probes = 0

    def __call__(self, cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        if "devices" in cmd:
            if self.snapshot_loaded:
                self.post_load_device_probes += 1
                # 模拟 snapshot load 后前两次轮询 adbd 处于 offline/断连窗口，第 3 次起恢复 online
                if self.post_load_device_probes == 1:
                    return subprocess.CompletedProcess(
                        cmd, 0, stdout="List of devices attached\nemulator-5554\toffline\n", stderr=""
                    )
                if self.post_load_device_probes == 2:
                    return subprocess.CompletedProcess(
                        cmd, 0, stdout="List of devices attached\n", stderr=""
                    )
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
            )
        if "emu" in cmd and "list" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="Id\tTag\n1\toai_authenticated\nOK\n", stderr=""
            )
        if "emu" in cmd and "load" in cmd:
            self.snapshot_loaded = True
            return subprocess.CompletedProcess(cmd, 0, stdout="OK\n", stderr="")
        if "getprop" in cmd and "sys.boot_completed" in cmd:
            self.post_load_boot_probes += 1
            if self.post_load_boot_probes == 1:
                return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="error: device offline")
            if self.post_load_boot_probes == 2:
                return subprocess.CompletedProcess(cmd, 0, stdout="0\n", stderr="")
            return subprocess.CompletedProcess(cmd, 0, stdout="1\n", stderr="")
        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")


def test_snapshot_load_waits_for_adbd_reconnect() -> None:
    """验证加载黄金快照后 adbd 短暂 offline/断连时 wait_for_device 与 snapshot 模式可自动恢复重连。"""
    repo_root = resolve_repo_root()
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=repo_root, command_timeout=3.0)
    probe = SnapshotProbe()
    mgr = AuthEnvironmentManager(
        mode="snapshot",
        driver=driver,
        repo_root=repo_root,
        snapshot_name="oai_authenticated",
        startup_timeout=2.0,
    )
    with patch("subprocess.run", side_effect=probe), patch("time.sleep"):
        endpoint = mgr.start()
        # 紧接着模拟 run.py 调用 ensure_device_connected() 必须直接成功
        assert driver.ensure_device_connected() == "emulator-5554"

    assert endpoint.mode == "snapshot"
    assert probe.post_load_device_probes >= 3
    assert probe.post_load_boot_probes == 3

    # 验证持续离线时 wait_for_device 应在超时后抛出 E2EDeviceError
    def always_offline_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        if "devices" in cmd:
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\nemulator-5554\toffline\n", stderr=""
            )
        return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="offline")

    with patch("subprocess.run", side_effect=always_offline_run):
        with pytest.raises(E2EDeviceError, match="等待设备上线超时"):
            driver.wait_for_device(timeout=0.05, poll_interval=0.01)


class _FakeEmulatorProc:
    returncode = 0

    def __init__(self) -> None:
        self.alive = True
        self.waited = False

    def poll(self) -> int | None:
        return None if self.alive else 0

    def wait(self, timeout: float | None = None) -> int:
        self.waited = True
        self.alive = False
        return 0

    def terminate(self) -> None:
        self.alive = False

    def kill(self) -> None:
        self.alive = False


class BootProbe:
    def __init__(self):
        self.booted = False
        self.killed = False
        self.popen_calls = []
        self.fake_proc = _FakeEmulatorProc()

    def fake_popen(self, cmd: list[str], **kwargs: Any) -> _FakeEmulatorProc:
        self.popen_calls.append((cmd, kwargs))
        self.booted = True
        return self.fake_proc

    def fake_run(self, cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[Any]:
        if "devices" in cmd:
            if self.booted and not self.killed:
                return subprocess.CompletedProcess(
                    cmd, 0, stdout="List of devices attached\nemulator-5554\tdevice\n", stderr=""
                )
            return subprocess.CompletedProcess(
                cmd, 0, stdout="List of devices attached\n", stderr=""
            )
        if "getprop" in cmd and "sys.boot_completed" in cmd:
            return subprocess.CompletedProcess(cmd, 0, stdout="1\n", stderr="")
        if "emu" in cmd and "kill" in cmd:
            self.killed = True
            self.fake_proc.alive = False
            return subprocess.CompletedProcess(cmd, 0, stdout="OK\n", stderr="")
        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")


def test_cold_boot_emulator_snapshot_and_close(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """验证未运行模拟器且传入 avd_name 时支持冷启黄金快照，并在 close() 安全停机。"""
    repo_root = resolve_repo_root()
    fake_tc = tmp_path / "toolchains"
    fake_emu = fake_tc / "android-sdk" / "emulator" / "emulator"
    fake_emu.parent.mkdir(parents=True)
    fake_emu.write_text("#!/bin/sh\n", encoding="utf-8")
    fake_emu.chmod(0o755)
    (fake_tc / "avd-home" / ".android" / "avd").mkdir(parents=True)
    monkeypatch.setenv("OAI_TOOLCHAINS_ROOT", str(fake_tc))
    # 本用例检查未配置 AVD 时项目目录的回退规则，不继承开发机正在使用的模拟器目录。
    monkeypatch.delenv("ANDROID_AVD_HOME", raising=False)

    driver = AdbAndroidDriver(serial=None, repo_root=repo_root, command_timeout=3.0)
    probe = BootProbe()
    mgr = AuthEnvironmentManager(
        mode="snapshot",
        driver=driver,
        repo_root=repo_root,
        snapshot_name="oai_authenticated",
        avd_name="medium_phone",
        startup_timeout=5.0,
    )
    with patch("subprocess.Popen", side_effect=probe.fake_popen), patch(
        "subprocess.run", side_effect=probe.fake_run
    ):
        endpoint = mgr.start()
        assert endpoint.mode == "snapshot"
        assert driver.serial == "emulator-5554"
        assert mgr._emulator_proc is probe.fake_proc
        mgr.close()

    check_boot_arguments(probe, fake_emu, fake_tc)

    trash_dir = repo_root / ".worktrees" / "trash"
    trash_dir.mkdir(parents=True, exist_ok=True)
    shutil.move(str(fake_tc), str(trash_dir / f"ut-tc-{int(time.time() * 1000)}"))


def check_boot_arguments(probe, fake_emu, fake_tc):
    assert len(probe.popen_calls) == 1
    emu_cmd, popen_kwargs = probe.popen_calls[0]
    assert emu_cmd == [
        str(fake_emu),
        "@medium_phone",
        "-snapshot",
        "oai_authenticated",
        "-no-snapshot-save",
        "-no-window",
        "-no-audio",
        "-no-boot-anim",
        "-no-metrics",
        "-gpu",
        "swiftshader_indirect",
    ]
    assert popen_kwargs["env"]["ANDROID_AVD_HOME"] == str(
        fake_tc / "avd-home" / ".android" / "avd"
    )
    assert probe.killed is True
    assert probe.fake_proc.waited is True
