"""验证 Android E2E 的 CLI 报告、场景结果及 ADB 清理。"""

import base64
import io
import json
import runpy
import shutil
import signal
import subprocess
import sys
from asyncio import CancelledError as AsyncCancelledError
from concurrent.futures import Future
from functools import partial
from pathlib import Path
from types import SimpleNamespace

import pytest

from tools.e2e import core, streaming
from tools.e2e import run as cli
from tools.e2e.core import (
    AdbAndroidDriver,
    E2EDeviceError,
    E2ERuntimeContext,
    SemanticNode,
    auth_env,
    resolve_toolchains_root,
    smart_wait,
)
from tools.e2e.scenarios import SCENARIOS, failure_drill
from tools.e2e.scenarios.test_failure_drill import test_failure_drill as run_live_failure_drill


def _node(tag: str) -> SemanticNode:
    return SemanticNode(tag=tag, desc="", text="", cls="", bounds=(0, 0, 100, 100), center=(50, 50))


class _SnapshotDevice(AdbAndroidDriver):
    """用固定的设备状态模拟 Android 和模拟器进程边界。"""

    def __init__(self, repo_root: Path) -> None:
        super().__init__(repo_root=repo_root)
        self.online = True
        self.nodes = [_node("chat-workbench-root")]
        self.stop_error: Exception | None = None
        self.screenshot_error: Exception | None = None

    def list_connected_devices(self) -> list[str]:
        return ["emulator-5554"] if self.online else []

    def start_emulator_snapshot(self, *args, **kwargs) -> object:
        self.online = True
        return object()

    def stop_emulator(self, proc: object) -> None:
        if self.stop_error is not None:
            raise self.stop_error
        self.online = False

    def emu_command(self, *args, **kwargs) -> str:
        return "oai_authenticated"

    def wait_for_device(self, *args, **kwargs) -> str:
        return self.ensure_device_connected()

    def start_app(self, *args, **kwargs) -> None:
        self.ensure_device_connected()

    def capture_screenshot_bytes(self) -> bytes:
        if self.screenshot_error is not None:
            raise self.screenshot_error
        return b""

    def dump_semantics(self) -> list[SemanticNode]:
        return self.nodes

    def recent_crash_log(self) -> str:
        return ""


@pytest.fixture
def device(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> _SnapshotDevice:
    driver = _SnapshotDevice(tmp_path)
    monkeypatch.setattr(cli, "AdbAndroidDriver", lambda **kwargs: driver)
    monkeypatch.setattr(cli, "resolve_repo_root", lambda: tmp_path)

    clock = 0.0

    def advance(seconds: float) -> None:
        nonlocal clock
        clock += seconds

    monkeypatch.setattr(smart_wait, "time", SimpleNamespace(monotonic=lambda: clock, sleep=advance))
    return driver


def test_quality_cache_does_not_hide_shared_toolchains(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    main = tmp_path / "main"
    feature = tmp_path / "feature"
    main.mkdir()
    subprocess.run(["git", "init", "-q"], cwd=main, check=True)
    subprocess.run(
        ["git", "-c", "user.email=test@example.invalid", "-c", "user.name=Test", "commit", "--allow-empty", "-m", "基线"],
        cwd=main, check=True, capture_output=True,
    )
    subprocess.run(["git", "worktree", "add", "--detach", str(feature)], cwd=main, check=True, capture_output=True)
    (main / ".toolchains/android-sdk").mkdir(parents=True)
    (feature / ".toolchains/code-quality").mkdir(parents=True)
    monkeypatch.delenv("OAI_TOOLCHAINS_ROOT", raising=False)

    assert resolve_toolchains_root(feature) == main / ".toolchains"
    node = feature / ".toolchains/node-v24.18.0-linux-x64/bin/node"
    node.parent.mkdir(parents=True)
    node.touch(mode=0o700)
    assert resolve_toolchains_root(feature) == main / ".toolchains"
    assert auth_env._resolve_node_binary(feature) == str(node)
    _check_streaming_tools(main, feature, monkeypatch)


def _check_streaming_tools(main: Path, feature: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    # SDK 来自主仓库时，验包也要复用工作树里单独安装的 JDK。
    java = feature / ".toolchains/jdk-21-extract/local/bin/java"
    java.parent.mkdir(parents=True)
    java.touch(mode=0o700)
    sdk = main / ".toolchains/android-sdk"
    analyzer = sdk / "cmdline-tools/latest/bin/apkanalyzer"
    analyzer.parent.mkdir(parents=True)
    analyzer.write_text('#!/bin/sh\nprintf "%s" "$JAVA_HOME" > java-home\necho "<manifest/>"\n', encoding="utf-8")
    analyzer.chmod(0o700)
    monkeypatch.delenv("JAVA_HOME", raising=False)
    monkeypatch.setenv("ANDROID_HOME", str(sdk))
    with pytest.raises(ValueError, match="构建产物"):
        streaming.verify_pair(streaming.StreamingDevice(repo_root=feature))
    assert (feature / "java-home").read_text() == str(java.parents[1])

    # 流式构建不得把自动发现的 SDK 当作显式锁目录。
    if shutil.which("flock"):
        monkeypatch.delenv("ANDROID_HOME", raising=False)
        (feature / ".toolchains/android-sdk").symlink_to(sdk)
        for path in ("tools/run-smart-test.sh", "tools/e2e/core/project_paths.py"):
            (feature / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(Path(__file__).resolve().parents[2] / path, feature / path)
        wrapper = feature / "apps/android/gradlew"
        wrapper.parent.mkdir(parents=True)
        wrapper.symlink_to(shutil.which("true"))
        streaming.build_isolated(streaming.StreamingDevice(repo_root=feature), feature)
        assert (main / ".toolchains/android-gradle-validation.lock").exists()
        assert not (feature / ".toolchains/android-gradle-validation.lock").exists()


def _passing_scenario(ctx: E2ERuntimeContext) -> None:
    ctx.evidence.record_assertion("测试场景已执行", passed=True)


def _read_report(report_dir: Path) -> dict:
    return json.loads((report_dir / "report.json").read_text(encoding="utf-8"))


def _unexpected_scenario_error(_ctx: E2ERuntimeContext) -> None:
    raise TypeError("invalid scenario payload")


def _unexpected_execution_and_cleanup_errors(ctx: E2ERuntimeContext) -> None:
    ctx.driver.stop_error = AttributeError("emulator cleanup lost process info")
    _unexpected_scenario_error(ctx)


def _interrupt_scenario(ctx: E2ERuntimeContext) -> None:
    # 模拟中断前已有的报告步骤。
    ctx.evidence.record_assertion("收到中断前完成的步骤", passed=True)
    signal.raise_signal(signal.SIGINT)


def _interrupt_with_cleanup_error(ctx: E2ERuntimeContext) -> None:
    ctx.driver.stop_error = AttributeError("emulator cleanup lost process info")
    _interrupt_scenario(ctx)


def _raise_control_signal_with_cleanup_error(ctx: E2ERuntimeContext, error: BaseException) -> None:
    ctx.driver.stop_error = AttributeError("emulator cleanup lost process info")
    raise error


def _cancelled_dependency_scenario(_ctx: E2ERuntimeContext) -> None:
    dependency: Future[None] = Future()
    dependency.cancel()
    dependency.result()


def _unexpected_scenario_and_screenshot_errors(ctx: E2ERuntimeContext) -> None:
    ctx.driver.screenshot_error = TypeError("invalid screenshot payload")
    _unexpected_scenario_error(ctx)


def _fixture_cli() -> None:
    """在子进程中注入场景和模拟器设备，运行生产 CLI 脚本。"""
    def snapshot_device(serial: str | None, repo_root: Path) -> _SnapshotDevice:
        driver = _SnapshotDevice(repo_root)
        driver.serial = serial
        driver.online = False
        return driver

    core.AdbAndroidDriver = snapshot_device
    SCENARIOS.update(
        broken=SimpleNamespace(run=_unexpected_scenario_error),
        broken_with_cleanup=SimpleNamespace(run=_unexpected_execution_and_cleanup_errors),
        broken_with_screenshot=SimpleNamespace(run=_unexpected_scenario_and_screenshot_errors),
        cancelled_dependency=SimpleNamespace(run=_cancelled_dependency_scenario),
        interrupted=SimpleNamespace(run=_interrupt_scenario),
        interrupted_with_cleanup=SimpleNamespace(run=_interrupt_with_cleanup_error),
        passing=SimpleNamespace(run=_passing_scenario),
    )
    runpy.run_path("tools/e2e/run.py", run_name="__main__")


def _run_cli_process(report_dir: Path, *scenarios: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [
            sys.executable, "-c", "from tools.e2e.test_e2e_results import _fixture_cli; _fixture_cli()",
            "--scenario", *scenarios, "--auth-mode", "snapshot", "--avd", "test-avd", "--report-dir", str(report_dir),
        ],
        cwd=Path(__file__).resolve().parents[2], capture_output=True, encoding="utf-8", timeout=15, check=False,
    )


def test_cli_reports_unexpected_scenario_error_and_continues_batch(tmp_path: Path) -> None:
    result = _run_cli_process(tmp_path, "broken", "passing")

    assert result.returncode == 1, result.stderr
    report_dir = tmp_path / "broken"
    report = _read_report(report_dir)
    assert report["passed"] is False
    (failure,) = report["steps"]
    assert "TypeError: invalid scenario payload" in failure["error_summary"]
    assert "in _unexpected_scenario_error" in failure["traceback_text"]
    assert "invalid scenario payload" in (report_dir / "report.html").read_text(encoding="utf-8")
    assert _read_report(tmp_path / "passing")["passed"] is True
    failed, passed = result.stdout.splitlines()
    assert failed.startswith("FAIL | scenario=broken | ") and "invalid scenario payload" in failed
    assert passed.startswith("PASS | scenario=passing | ")


def test_cli_keeps_scenario_error_when_cleanup_also_raises(tmp_path: Path) -> None:
    result = _run_cli_process(tmp_path, "broken_with_cleanup", "passing")

    assert result.returncode == 1, result.stderr
    report_dir = tmp_path / "broken_with_cleanup"
    report = _read_report(report_dir)
    assert report["passed"] is False and report["failed_count"] == 2
    execution, cleanup = report["steps"]
    assert "TypeError: invalid scenario payload" in execution["error_summary"]
    assert "AttributeError: emulator cleanup lost process info" in cleanup["error_summary"]
    assert "in _unexpected_scenario_error" in execution["traceback_text"]
    assert "in stop_emulator" in cleanup["traceback_text"]
    html = (report_dir / "report.html").read_text(encoding="utf-8")
    assert "invalid scenario payload" in html and "emulator cleanup lost process info" in html
    failed, passed = result.stdout.splitlines()
    assert "invalid scenario payload" in failed and "emulator cleanup lost process info" in failed
    assert passed.startswith("PASS | scenario=passing | ")
    assert _read_report(tmp_path / "passing")["passed"] is True


def test_cli_writes_reports_when_failure_screenshot_raises(tmp_path: Path) -> None:
    result = _run_cli_process(tmp_path, "broken_with_screenshot", "passing")

    assert result.returncode == 1, result.stderr
    report_dir = tmp_path / "broken_with_screenshot"
    report = _read_report(report_dir)
    assert report["passed"] is False
    execution, screenshot = report["steps"]
    assert "TypeError: invalid scenario payload" in execution["error_summary"]
    assert "TypeError: invalid screenshot payload" in screenshot["error_summary"]
    assert "in capture_screenshot_bytes" in screenshot["traceback_text"]
    html = (report_dir / "report.html").read_text(encoding="utf-8")
    assert "invalid scenario payload" in html and "invalid screenshot payload" in html
    assert _read_report(tmp_path / "passing")["passed"] is True


@pytest.mark.parametrize("scenario", ["interrupted", "interrupted_with_cleanup"])
def test_cli_writes_reports_and_propagates_user_interrupt(tmp_path: Path, scenario: str) -> None:
    result = _run_cli_process(tmp_path, scenario, "passing")

    assert result.returncode in (-signal.SIGINT, 130), result.stderr
    assert "KeyboardInterrupt" in result.stderr
    assert result.stdout == ""
    assert not (tmp_path / "passing/report.json").exists()
    report_dir = tmp_path / scenario
    report = _read_report(report_dir)
    assert report["passed"] is False
    progress, interrupted, *cleanup = report["steps"]
    assert progress["status"] == "PASS" and "收到中断前完成的步骤" in progress["name"]
    assert "KeyboardInterrupt" in interrupted["error_summary"]
    html = (report_dir / "report.html").read_text(encoding="utf-8")
    assert "收到中断前完成的步骤" in html and "KeyboardInterrupt" in html
    if scenario == "interrupted_with_cleanup":
        (failure,) = cleanup
        detail = "emulator cleanup lost process info"
        assert detail in failure["error_summary"] and detail in html and detail in result.stderr
    else:
        assert not cleanup


def test_cli_reports_cancelled_dependency_and_continues_batch(tmp_path: Path) -> None:
    result = _run_cli_process(tmp_path, "cancelled_dependency", "passing")

    assert result.returncode == 1, result.stderr
    summaries = result.stdout.splitlines()
    assert len(summaries) == 2, result.stderr
    failed, passed = summaries
    assert failed.startswith("FAIL | scenario=cancelled_dependency | ") and "CancelledError" in failed
    assert passed.startswith("PASS | scenario=passing | ")
    report_dir = tmp_path / "cancelled_dependency"
    report = _read_report(report_dir)
    (failure,) = report["steps"]
    assert report["passed"] is False and "CancelledError" in failure["error_summary"]
    assert "CancelledError" in (report_dir / "report.html").read_text(encoding="utf-8")
    assert _read_report(tmp_path / "passing")["passed"] is True


@pytest.mark.parametrize("error", [AsyncCancelledError("scenario cancelled"), SystemExit(17)])
def test_cli_reports_and_propagates_control_signal(
    device: _SnapshotDevice, monkeypatch: pytest.MonkeyPatch, tmp_path: Path, error: BaseException,
) -> None:
    device.online = False
    scenario = SimpleNamespace(run=partial(_raise_control_signal_with_cleanup_error, error=error))
    monkeypatch.setitem(SCENARIOS, "stopped", scenario)
    monkeypatch.setitem(SCENARIOS, "passing", SimpleNamespace(run=_passing_scenario))

    with pytest.raises(type(error)) as raised:
        cli.main([
            "--scenario", "stopped", "passing", "--auth-mode", "snapshot", "--avd", "test-avd", "--report-dir", "report",
        ])

    assert raised.value is error
    assert any("emulator cleanup lost process info" in note for note in raised.value.__notes__)
    report_dir = tmp_path / "report/stopped"
    report = _read_report(report_dir)
    interrupted, cleanup = report["steps"]
    assert report["passed"] is False and type(error).__name__ in interrupted["error_summary"]
    assert "emulator cleanup lost process info" in cleanup["error_summary"]
    assert type(error).__name__ in (report_dir / "report.html").read_text(encoding="utf-8")
    assert not (tmp_path / "report/passing/report.json").exists()


def test_cli_reports_cleanup_failure(
    device: _SnapshotDevice, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str], tmp_path: Path,
) -> None:
    device.online = False
    device.stop_error = E2EDeviceError("模拟器未退出")
    monkeypatch.setitem(cli.SCENARIOS, "fixture", SimpleNamespace(run=_passing_scenario))

    exit_code = cli.main([
        "--scenario", "fixture", "--auth-mode", "snapshot", "--avd", "test-avd", "--report-dir", "report",
    ])

    (summary,) = capsys.readouterr().out.splitlines()
    assert exit_code == 1 and summary.startswith("FAIL | scenario=fixture | steps=2 | ")
    assert "模拟器未退出" in summary
    report = _read_report(tmp_path / "report")
    assert report["passed"] is False and report["failed_count"] == 1
    assert [step["status"] for step in report["steps"]] == ["PASS", "FAIL"]
    html = (tmp_path / "report/report.html").read_text(encoding="utf-8")
    assert "失败诊断置顶" in html and "模拟器未退出" in html


def test_live_failure_drill_rejects_missing_device(device: _SnapshotDevice, tmp_path: Path) -> None:
    device.online = False

    with pytest.raises(AssertionError, match="未发现可用在线 Android 设备"):
        run_live_failure_drill()

    report = _read_report(tmp_path / "build/reports/e2e")
    assert report["passed"] is False
    assert "未发现可用在线 Android 设备" in report["steps"][0]["error_summary"]


def test_cli_local_sim_still_requires_device(
    device: _SnapshotDevice, capsys: pytest.CaptureFixture[str], tmp_path: Path,
) -> None:
    device.online = False
    exit_code = cli.main(["--scenario", "failure_drill", "--auth-mode", "local-sim", "--report-dir", "report"])

    (summary,) = capsys.readouterr().out.splitlines()
    assert exit_code == 1 and summary.startswith("FAIL | scenario=failure_drill | ")
    assert "未发现可用在线 Android 设备" in summary
    assert _read_report(tmp_path / "report")["passed"] is False


def test_cli_keeps_device_evidence_when_auth_reverse_fails(
    device: _SnapshotDevice, tmp_path: Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    for relative in ("tools/remote-server/fixed-server.mjs", "tools/e2e/core/sim_remote_host.mjs"):
        script = tmp_path / relative
        script.parent.mkdir(parents=True, exist_ok=True)
        script.touch()
    ready = {"origin": "http://127.0.0.1:18765", "account": "fixture@example.test", "password": "fixture-pass"}
    server = SimpleNamespace(stdin=io.StringIO(), stdout=io.StringIO(json.dumps(ready) + "\n"), stderr=None, poll=lambda: 0)

    def fake_node(command: list[str], **_kwargs) -> SimpleNamespace:
        assert Path(command[-1]).name == "fixed-server.mjs"
        return server

    def fake_adb(command: list[str], **_kwargs) -> subprocess.CompletedProcess[str]:
        assert command[1:] == ["-s", "emulator-5554", "reverse", "tcp:18765", "tcp:18765"]
        return subprocess.CompletedProcess(command, 1, stdout="", stderr="error: cannot bind listener")

    # 使用固定的 1×1 PNG 模拟在线设备截图。
    screenshot = base64.b64decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNgYGAAAAAEAAH2FzhVAAAAAElFTkSuQmCC"
    )
    monkeypatch.setattr(device, "capture_screenshot_bytes", lambda: screenshot)
    monkeypatch.setattr(auth_env, "_resolve_node_binary", lambda _: "fixture-node")
    monkeypatch.setattr(auth_env, "_discover_fallback_node_modules", lambda _: [])
    monkeypatch.setattr(subprocess, "Popen", fake_node)
    monkeypatch.setattr(subprocess, "run", fake_adb)

    assert cli.main(["--scenario", "failure_drill", "--auth-mode", "local-sim", "--report-dir", "report"]) == 1

    report_dir = tmp_path / "report"
    report = _read_report(report_dir)
    (failure,) = report["steps"]
    assert report["passed"] is False and "cannot bind listener" in failure["error_summary"]
    assert failure["has_after_image"] and "chat-workbench-root" in failure["pruned_layout"]
    html = (report_dir / "report.html").read_text(encoding="utf-8")
    assert 'src="data:image/' in html and "chat-workbench-root" in html


def test_intentional_timeout_is_failed_cli_evidence_and_successful_live_drill(
    device: _SnapshotDevice, capsys: pytest.CaptureFixture[str], tmp_path: Path,
) -> None:
    exit_code = cli.main(["--scenario", "failure_drill", "--report-dir", "report"])

    (summary,) = capsys.readouterr().out.splitlines()
    assert exit_code == 1 and summary.startswith("FAIL | scenario=failure_drill | steps=2 | ")
    assert "intentional-missing-tag-drill" in summary
    report = _read_report(tmp_path / "report")
    assert report["passed"] is False
    assert [step["status"] for step in report["steps"]] == ["PASS", "FAIL"]
    assert "intentional-missing-tag-drill" in report["steps"][1]["error_summary"]
    run_live_failure_drill()


def test_live_failure_drill_rejects_timeout_before_first_screen(device: _SnapshotDevice) -> None:
    device.nodes = []
    with pytest.raises(AssertionError, match="等待语义条件超时.*chat-workbench-root"):
        run_live_failure_drill()


def test_live_failure_drill_rejects_present_drill_tag(device: _SnapshotDevice) -> None:
    device.nodes.append(_node("intentional-missing-tag-drill"))
    with pytest.raises(AssertionError, match="界面上已找到"):
        run_live_failure_drill()


def test_public_result_retains_execution_and_cleanup_failures(device: _SnapshotDevice) -> None:
    device.online = False
    device.stop_error = E2EDeviceError("模拟器未退出")
    (result,) = cli.run_scenarios(["--scenario", "failure_drill", "--auth-mode", "snapshot", "--avd", "test-avd"])

    assert not result.passed
    assert isinstance(result.execution_error, failure_drill.IntentionalDrillTimeoutError)
    assert result.cleanup_error is device.stop_error
    assert result.report_error is None
    report = _read_report(result.report_path.parent)
    assert report["passed"] is False and report["failed_count"] == 2


def test_public_result_exposes_report_write_error(device: _SnapshotDevice, tmp_path: Path) -> None:
    (tmp_path / "blocked").write_text("阻断目录创建", encoding="utf-8")
    (result,) = cli.run_scenarios(["--scenario", "failure_drill", "--report-dir", "blocked"])

    assert not result.passed
    assert isinstance(result.execution_error, failure_drill.IntentionalDrillTimeoutError)
    assert isinstance(result.report_error, OSError)
    assert result.report_size_bytes == 0 and "报告生成失败" in result.error_summary


def test_chat_start_timeout_preserves_error_and_only_reports_app_crash_types(
    device: _SnapshotDevice, capsys: pytest.CaptureFixture[str], monkeypatch: pytest.MonkeyPatch,
) -> None:
    # 还原安装后停在系统桌面的末次语义树，并混入其它进程的崩溃信息。
    device.nodes = [_node("launcher"), _node("workspace")]
    crash = (
        "E AndroidRuntime: Process: example.unrelated, PID: 101\n"
        "E AndroidRuntime: java.io.IOException: other-device-content\n"
        "E AndroidRuntime: Process: com.openandroidintelligence.mobile, PID: 202\n"
        "E AndroidRuntime: java.lang.RuntimeException: private-content\n"
        "E AndroidRuntime: Caused by: java.lang.IllegalArgumentException: private-content\n"
    )
    monkeypatch.setattr(device, "recent_crash_log", lambda: crash)

    (result,) = cli.run_scenarios(["--scenario", "chat_smoke", "--verbose"])

    assert isinstance(result.execution_error, core.SmartWaitTimeoutError)
    assert "onboarding-welcome-start" in result.execution_error.locator_desc
    assert "tag=launcher" in result.execution_error.last_layout_summary
    diagnostic = capsys.readouterr().err
    assert "java.lang.RuntimeException" in diagnostic and "java.lang.IllegalArgumentException" in diagnostic
    assert "java.io.IOException" not in diagnostic and "content" not in diagnostic
