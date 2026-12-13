"""通过 ADB 驱动验证反向映射清理。"""

import signal
import subprocess
from pathlib import Path

import pytest

from tools.e2e.core import AdbAndroidDriver, E2EDeviceError


@pytest.mark.parametrize("prefix", [
    "adb: ",
    "",
    "* daemon not running; starting now at tcp:5037\n* daemon started successfully\nadb: ",
])
def test_device_reverse_removal_is_idempotent(tmp_path: Path, monkeypatch: pytest.MonkeyPatch, prefix: str) -> None:
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=tmp_path)
    responses = iter([(0, ""), (1, f"{prefix}error: listener 'tcp:18765' not found\n")])

    def fake_adb(command: list[str], **_kwargs) -> subprocess.CompletedProcess[str]:
        assert command[1:] == ["-s", "emulator-5554", "reverse", "--remove", "tcp:18765"]
        code, stderr = next(responses)
        return subprocess.CompletedProcess(command, code, stdout="", stderr=stderr)

    monkeypatch.setattr(subprocess, "run", fake_adb)
    driver.remove_reverse_tcp(18765)
    driver.remove_reverse_tcp(18765)


@pytest.mark.parametrize(
    ("remote_port", "code", "stderr"),
    [
        (18765, 1, "adb: error: device offline"),
        (18765, 1, "adb: error: listener 'tcp:18766' not found"),
        (18765, 1, "error: listener 'tcp:18765' not found\nerror: device offline"),
        (18765, 1, "* daemon not running; starting now at tcp:5037\n* failed to start daemon\n"
         "error: listener 'tcp:18765' not found"),
        (18765, -signal.SIGTERM, "error: listener 'tcp:18765' not found"),
        (None, 1, "error: listener 'tcp:18765' not found"),
    ],
)
def test_device_reverse_removal_retains_other_errors(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, remote_port: int | None, code: int, stderr: str,
) -> None:
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=tmp_path)
    args = ["--remove-all"] if remote_port is None else ["--remove", "tcp:18765"]

    def fake_adb(command: list[str], **_kwargs) -> subprocess.CompletedProcess[str]:
        assert command[1:] == ["-s", "emulator-5554", "reverse", *args]
        return subprocess.CompletedProcess(command, code, stdout="", stderr=stderr)

    monkeypatch.setattr(subprocess, "run", fake_adb)
    with pytest.raises(E2EDeviceError) as raised:
        driver.remove_reverse_tcp(remote_port)
    assert stderr in str(raised.value)


def test_device_reverse_removal_reports_errors_in_both_streams(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=tmp_path)
    missing = "adb: error: listener 'tcp:18765' not found"
    offline = "adb: error: device offline"

    def fake_adb(command: list[str], **_kwargs) -> subprocess.CompletedProcess[str]:
        assert command[1:] == ["-s", "emulator-5554", "reverse", "--remove", "tcp:18765"]
        started = "* daemon not running; starting now at tcp:5037\n* daemon started successfully\n"
        return subprocess.CompletedProcess(command, 1, stdout=offline, stderr=started + missing)

    monkeypatch.setattr(subprocess, "run", fake_adb)
    with pytest.raises(E2EDeviceError) as raised:
        driver.remove_reverse_tcp(18765)
    assert offline in str(raised.value)
    assert missing in str(raised.value)


def test_clean_launch_waits_for_system_stop_before_activity_start(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    # 还原 API 35 在清理成功返回后才处理停止消息的时序。
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=tmp_path)
    pending_stop = False
    foreground = False

    def fake_adb(command: list[str], **_kwargs) -> subprocess.CompletedProcess[str]:
        nonlocal pending_stop, foreground
        response = ""
        if "devices" in command:
            response = "emulator-5554\tdevice\n"
        if "clear" in command:
            pending_stop = True
            response = "Success"
        if "wait-for-broadcast-barrier" in command and "--flush-broadcast-loopers" in command:
            pending_stop = False
        if "start" in command:
            foreground = not pending_stop
            response = "Status: ok\nLaunchState: UNKNOWN (0)\nComplete" if pending_stop else "Status: ok"
        return subprocess.CompletedProcess(command, 0, stdout=response, stderr="")

    monkeypatch.setattr(subprocess, "run", fake_adb)
    driver.start_app(clear_data=True, user_id=0)
    assert foreground, "清理中积压的强停消息移除了刚启动的应用"


def test_clean_launch_waits_for_android_12_broadcasts_when_barrier_is_unavailable(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Android 12 和 13 只提供等待所有广播完成的命令。
    driver = AdbAndroidDriver(serial="emulator-5554", repo_root=tmp_path)
    ready = False
    launched = False

    def fake_adb(command: list[str], **_kwargs) -> subprocess.CompletedProcess[str]:
        nonlocal ready, launched
        response = "emulator-5554\tdevice\n" if "devices" in command else ""
        if "wait-for-broadcast-barrier" in command:
            return subprocess.CompletedProcess(command, 255, "Unknown command: wait-for-broadcast-barrier\n", "")
        if "wait-for-broadcast-idle" in command:
            ready = True
        if "start" in command:
            launched = ready
        return subprocess.CompletedProcess(command, 0, response, "")

    monkeypatch.setattr(subprocess, "run", fake_adb)
    driver.start_app(clear_data=True, user_id=0)
    assert launched
