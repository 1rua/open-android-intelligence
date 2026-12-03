"""通过 CLI、公开场景结果和按需 pytest 入口验证 Android E2E 的反馈。"""

import json
from pathlib import Path
from types import SimpleNamespace

import pytest

from tools.e2e import run as cli
from tools.e2e.core import AdbAndroidDriver, E2EDeviceError, E2ERuntimeContext, SemanticNode, smart_wait
from tools.e2e.scenarios import test_failure_drill as failure_drill


def _node(tag: str) -> SemanticNode:
    return SemanticNode(tag=tag, desc="", text="", cls="", bounds=(0, 0, 100, 100), center=(50, 50))


class _SnapshotDevice(AdbAndroidDriver):
    """用固定的设备状态模拟 Android 和模拟器进程边界。"""

    def __init__(self, repo_root: Path) -> None:
        super().__init__(repo_root=repo_root)
        self.online = True
        self.nodes = [_node("chat-workbench-root")]
        self.stop_error: E2EDeviceError | None = None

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


def _passing_scenario(ctx: E2ERuntimeContext) -> None:
    ctx.evidence.record_assertion("测试场景已执行", passed=True)


def _read_report(report_dir: Path) -> dict:
    return json.loads((report_dir / "report.json").read_text(encoding="utf-8"))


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
        failure_drill.test_failure_drill()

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
    failure_drill.test_failure_drill()


def test_live_failure_drill_rejects_timeout_before_first_screen(device: _SnapshotDevice) -> None:
    device.nodes = []
    with pytest.raises(AssertionError, match="等待语义条件超时.*chat-workbench-root"):
        failure_drill.test_failure_drill()


def test_live_failure_drill_rejects_present_drill_tag(device: _SnapshotDevice) -> None:
    device.nodes.append(_node("intentional-missing-tag-drill"))
    with pytest.raises(AssertionError, match="界面上已找到"):
        failure_drill.test_failure_drill()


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
