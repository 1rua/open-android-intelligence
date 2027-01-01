"""用受控的设备响应验证助手验收如何报告进程和清理故障。"""

import hashlib
import json
from asyncio import CancelledError
from subprocess import CompletedProcess, TimeoutExpired
from traceback import format_exception
from types import SimpleNamespace

import pytest

from tools.e2e import real_agent
from tools.e2e.core import DEFAULT_APK_REL_PATH, E2EDeviceError, EvidenceRecorder
from tools.e2e.real_recording import RealRecordingDevice


def process_device(after, exits=None):
    samples = iter((CompletedProcess([], 0, "17509\n", ""), after))
    device = RealRecordingDevice.__new__(RealRecordingDevice)

    def adb(args, **_kwargs):
        if args[:2] == ["shell", "pidof"]:
            result = next(samples)
        elif args[:4] == ["shell", "dumpsys", "activity", "exit-info"] and exits is not None:
            result = exits
        else:
            pytest.fail(f"未预期的设备命令 {args}")
        if isinstance(result, Exception):
            raise result
        return result

    device._run = adb
    return device


def test_process_probe_offline_preserves_original_failure():
    device = process_device(CompletedProcess([], 1, "", "设备日志私密正文"))
    original = AssertionError("等待原会话恢复超时")

    with pytest.raises(AssertionError) as failure:
        with device.require_same_process():
            raise original

    assert failure.value is original
    assert failure.value.__notes__ == ["设备通信失败，无法核对应用进程"]


@pytest.mark.parametrize("original", [
    E2EDeviceError("恢复应用失败"), TimeoutError("恢复应用超时"), TimeoutExpired(["恢复应用"], 10),
])
def test_process_exit_explains_failed_relaunch(original):
    device = process_device(
        CompletedProcess([], 0, "18000\n", ""),
        CompletedProcess([], 0, "pid=17508 reason=5\npid=17509 reason=4 description=系统日志私密正文", ""),
    )

    with pytest.raises(AssertionError, match="验收时应用崩溃，系统原因码 4，未再次发送") as failure:
        with device.require_same_process():
            raise original

    assert failure.value.__cause__ is original
    assert "系统日志私密正文" not in str(failure.value)


@pytest.mark.parametrize("exits", [
    CompletedProcess([], 1, "模拟的私密日志正文", ""), E2EDeviceError("模拟的私密日志正文"),
])
def test_exit_lookup_failure_preserves_original_failure(exits):
    device = process_device(CompletedProcess([], 1, "", ""), exits)
    original = AssertionError("等待原会话恢复超时")

    with pytest.raises(AssertionError) as failure:
        with device.require_same_process():
            raise original

    assert failure.value is original
    assert failure.value.__notes__ == ["设备通信失败，无法核对应用退出原因"]


def test_unclear_pid_does_not_confirm_a_process_exit():
    device = process_device(CompletedProcess([], 0, "17509 18000\n", ""))
    original = AssertionError("等待原会话恢复超时")

    with pytest.raises(AssertionError) as failure:
        with device.require_same_process():
            raise original

    assert failure.value is original
    assert failure.value.__notes__ == ["设备通信失败，无法核对应用进程"]


def test_cancelled_process_check_does_not_probe_again():
    device = process_device(None)
    original = CancelledError("取消验收")

    with pytest.raises(CancelledError) as failure:
        with device.require_same_process():
            raise original

    assert failure.value is original


@pytest.fixture
def exercise_with_failing_reverse_cleanup(monkeypatch, tmp_path):
    apk = tmp_path / DEFAULT_APK_REL_PATH
    apk.parent.mkdir(parents=True)
    apk.write_bytes(b"apk")
    config = tmp_path / "endpoint.json"
    config.write_text(json.dumps({
        "origin": "http://127.0.0.1:18765", "account": "测试账号", "password": "测试口令",
        "host": "隔离电脑", "events": str(tmp_path / "events.jsonl"),
    }), encoding="utf-8")
    monkeypatch.setenv("OAI_E2E_REAL_CONFIG", str(config))
    driver = real_agent.RealDevice(serial="emulator-5554", repo_root=tmp_path)

    def reply(installed, args):
        if args == ["reverse", "--remove", "tcp:18765"]:
            raise E2EDeviceError("模拟的清理私密日志正文")
        if args == ["devices"]:
            return CompletedProcess(args, 0, f"List of devices attached\n{driver.serial}\tdevice\n", "")
        if args == ["reverse", "tcp:18765", "tcp:18765"]:
            return CompletedProcess(args, 0, "", "")
        if args[:3] == ["shell", "pm", "path"]:
            return CompletedProcess(args, 0, "package:/test/base.apk\n", "")
        if args == ["shell", "sha256sum", "/test/base.apk"]:
            if isinstance(installed, BaseException):
                raise installed
            digest = hashlib.sha256(apk.read_bytes()).hexdigest() if installed else "0" * 64
            return CompletedProcess(args, 0, f"{digest}  /test/base.apk\n", "")
        if args[:2] == ["shell", "pidof"]:
            return CompletedProcess(args, 0, "17509\n", "")
        pytest.fail(f"未预期的设备命令 {args}")

    def run(installed):
        driver._run = lambda args, **_: reply(installed, args)
        args = SimpleNamespace(agent="pi", model=None, rounds=1)
        return real_agent.exercise_agent(driver, args, EvidenceRecorder(), tmp_path, "agent_message_identity", None)

    return run


def test_reverse_cleanup_failure_preserves_package_failure(exercise_with_failing_reverse_cleanup):
    with pytest.raises(AssertionError, match="APK 不一致") as failure:
        exercise_with_failing_reverse_cleanup(installed=False)

    assert failure.value.__notes__ == ["无法移除验收使用的 ADB 反向转发"]


def test_reverse_cleanup_failure_preserves_cancellation(exercise_with_failing_reverse_cleanup):
    original = CancelledError("取消验收")

    with pytest.raises(CancelledError) as failure:
        exercise_with_failing_reverse_cleanup(installed=original)

    assert failure.value is original
    assert failure.value.__notes__ == ["无法移除验收使用的 ADB 反向转发"]


def test_reverse_cleanup_failure_fails_a_successful_run(monkeypatch, exercise_with_failing_reverse_cleanup):
    chat = SimpleNamespace(
        connect=lambda _: None, prepare=lambda: None, send_once=lambda: ("测试消息", "测试回复"), reopen=lambda _: None,
    )
    monkeypatch.setattr(real_agent, "RealChat", lambda _: chat)

    with pytest.raises(E2EDeviceError, match="^无法移除验收使用的 ADB 反向转发$") as failure:
        exercise_with_failing_reverse_cleanup(installed=True)

    assert "模拟的清理私密日志正文" not in "".join(format_exception(failure.value))
