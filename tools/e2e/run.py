#!/usr/bin/env python3
"""Android 视觉留痕端到端测试单指令 CLI 入口。"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
import time
import traceback
from collections.abc import Iterator, Sequence
from dataclasses import dataclass
from pathlib import Path

# 保证以 `python3 tools/e2e/run.py` 方式直接执行时能解析 `tools.e2e.*` 包
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from tools.e2e.core import (
    MAX_REPORT_BYTES,
    AdbAndroidDriver,
    AuthEnvironmentManager,
    E2ERuntimeContext,
    EvidenceRecorder,
    IsolatedAuthEndpoint,
    SmartWait,
    resolve_repo_root,
    write_html_report,
)
from tools.e2e.scenarios import SCENARIOS


@dataclass(frozen=True)
class ScenarioResult:
    """场景结果，分别保留执行、清理和报告生成的异常。"""

    scenario: str
    step_count: int
    duration_seconds: float
    report_path: Path
    report_size_bytes: int
    execution_error: Exception | None
    cleanup_error: Exception | None
    report_error: Exception | None
    error_summary: str

    @property
    def passed(self) -> bool:
        return all(error is None for error in (self.execution_error, self.cleanup_error, self.report_error))


def _parse_scenarios(raw_items: Sequence[str]) -> list[str]:
    """解析逗号分隔或多参数传入的场景名称并校验合法性。"""
    names: list[str] = []
    for item in raw_items:
        for part in item.split(","):
            name = part.strip()
            if name and name not in names:
                names.append(name)
    if not names:
        raise ValueError("必须至少指定一个 --scenario 场景名称。")
    unknown = [name for name in names if name not in SCENARIOS]
    if unknown:
        available = ", ".join(sorted(SCENARIOS))
        raise ValueError(f"未知 E2E 场景: {', '.join(unknown)}；可选场景: {available}")
    return names


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="运行 Android 视觉留痕 E2E 测试场景并输出单行摘要与 report.html。",
    )
    parser.add_argument(
        "--scenario",
        nargs="+",
        required=True,
        help=f"要执行的场景名（可选: {', '.join(sorted(SCENARIOS))}）",
    )
    parser.add_argument(
        "--device",
        default=None,
        help="目标 Android 设备序列号（默认自动选择唯一在线设备）",
    )
    parser.add_argument(
        "--auth-mode",
        choices=("auto", "snapshot", "local-sim"),
        default="auto",
        help="免密与环境隔离策略（默认 auto）",
    )
    parser.add_argument(
        "--avd",
        default=None,
        help="AVD 名称（用于 snapshot 模式回放）",
    )
    parser.add_argument(
        "--snapshot",
        default="oai_authenticated",
        help="AVD 黄金快照名称（默认 oai_authenticated）",
    )
    parser.add_argument(
        "--report-dir",
        default="build/reports/e2e",
        help="图文报告输出目录（默认相对仓库根目录 build/reports/e2e）",
    )
    parser.add_argument(
        "--expect-reply",
        default="E2E_PONG",
        help="本地仿真或验证期望的助手回复关键字（默认 E2E_PONG）",
    )
    parser.add_argument(
        "--clear-app-state",
        action=argparse.BooleanOptionalAction,
        default=None,
        help="启动前是否清理应用状态（默认 local-sim 清理、snapshot 保留）",
    )
    parser.add_argument(
        "--verbose",
        action="store_true",
        help="输出详细执行日志与异常堆栈（默认关闭以保持单行输出）",
    )
    return parser


def _format_rel_path(path: Path, repo_root: Path) -> str:
    """将路径格式化为相对仓库根目录的便携路径。"""
    try:
        return Path(os.path.relpath(path, repo_root)).as_posix()
    except ValueError:
        return path.as_posix()


def _run_on_device(
    scenario_name: str, args: argparse.Namespace, evidence: EvidenceRecorder,
    driver: AdbAndroidDriver, auth: IsolatedAuthEndpoint, report_dir: Path,
) -> None:
    driver.ensure_device_connected()
    evidence.driver = driver
    clear_app_state = args.clear_app_state if args.clear_app_state is not None else auth.mode != "snapshot"
    if args.verbose:
        print(f"[E2E] 开始执行场景 {scenario_name} (auth_mode={auth.mode}, clear={clear_app_state}) ...", file=sys.stderr)
    ctx = E2ERuntimeContext(
        driver=driver,
        wait=SmartWait(driver),
        evidence=evidence,
        auth=auth,
        repo_root=driver.repo_root,
        report_dir=report_dir,
        expect_reply=args.expect_reply,
        clear_app_state=clear_app_state,
        verbose=args.verbose,
    )
    SCENARIOS[scenario_name].run(ctx)


def _print_traceback(verbose: bool, evidence: EvidenceRecorder) -> None:
    if verbose:
        print(evidence.redact_text(traceback.format_exc()), file=sys.stderr, end="")


def _close_environment(
    auth_mgr: AuthEnvironmentManager, evidence: EvidenceRecorder, verbose: bool,
) -> Exception | None:
    try:
        auth_mgr.close()
    except (OSError, RuntimeError, subprocess.SubprocessError) as exc:
        # 清理可能已断开设备，保留异常堆栈即可，避免再次等待 ADB。
        evidence.driver = None
        evidence.capture_failure_step("隔离环境清理失败", exc)
        _print_traceback(verbose, evidence)
        return exc
    return None


def _write_scenario_report(
    scenario: str, args: argparse.Namespace, report_dir: Path,
    evidence: EvidenceRecorder, auth: IsolatedAuthEndpoint | None,
    device: str, passed: bool, duration_sec: float,
) -> tuple[Path, int, Exception | None]:
    metadata = {
        "scenario": scenario,
        "auth_mode": auth.mode if auth is not None else args.auth_mode,
        "origin": auth.origin if auth is not None else "",
        "host_name": auth.host_name if auth is not None else "",
        "snapshot": args.snapshot,
        "device": device,
        "expect_reply": args.expect_reply,
        "duration_seconds": round(duration_sec, 3),
        "step_count": len(evidence.steps),
        "max_report_bytes": MAX_REPORT_BYTES,
    }
    try:
        path = write_html_report(report_dir, scenario, passed, evidence.steps, metadata=metadata, secrets=evidence.secrets)
        return path, path.stat().st_size, None
    except (OSError, RuntimeError, TypeError, ValueError) as report_exc:
        _print_traceback(args.verbose, evidence)
        return report_dir / "report.html", 0, report_exc


def _summarize_errors(evidence: EvidenceRecorder, errors: Sequence[tuple[str, Exception | None]]) -> str:
    return "；".join(
        f"{label}：{' '.join(evidence.redact_text(str(error) or type(error).__name__).splitlines())[:160]}"
        for label, error in errors
        if error is not None
    )


def _run_single_scenario(
    scenario_name: str, args: argparse.Namespace, repo_root: Path, report_dir: Path,
) -> ScenarioResult:
    driver = AdbAndroidDriver(serial=args.device, repo_root=repo_root)
    evidence = EvidenceRecorder()
    auth_mgr = AuthEnvironmentManager(
        mode=args.auth_mode, driver=driver, repo_root=repo_root, snapshot_name=args.snapshot, avd_name=args.avd,
    )
    started = time.monotonic()
    auth = None
    execution_error = None
    try:
        # 只有快照策略允许由明确指定的 AVD 冷启动设备。
        if not args.avd or args.auth_mode == "local-sim":
            driver.ensure_device_connected()
        if args.verbose:
            print(f"[E2E] 启动隔离认证环境 (mode={args.auth_mode}) ...", file=sys.stderr)
        auth = auth_mgr.start()
        evidence.add_secret(auth.fixture_token)
        _run_on_device(scenario_name, args, evidence, driver, auth, report_dir)
    except (AssertionError, OSError, RuntimeError, subprocess.SubprocessError, ValueError) as exc:
        execution_error = exc
        evidence.capture_failure_step(f"场景 {scenario_name} 执行失败", exc)
        _print_traceback(args.verbose, evidence)
    finally:
        cleanup_error = _close_environment(auth_mgr, evidence, args.verbose)

    report_path, report_size_bytes, report_error = _write_scenario_report(
        scenario_name, args, report_dir, evidence, auth, driver.serial or "auto",
        execution_error is None and cleanup_error is None, time.monotonic() - started,
    )
    return ScenarioResult(
        scenario_name, len(evidence.steps), time.monotonic() - started, report_path, report_size_bytes,
        execution_error, cleanup_error, report_error,
        _summarize_errors(evidence, (
            ("执行失败", execution_error), ("隔离环境清理失败", cleanup_error), ("报告生成失败", report_error),
        )),
    )


def _print_result(result: ScenarioResult, repo_root: Path) -> None:
    status = "PASS" if result.passed else "FAIL"
    error = "" if result.passed else f" | error={result.error_summary}"
    size_mb = result.report_size_bytes / (1024 * 1024)
    print(
        f"{status} | scenario={result.scenario} | steps={result.step_count} | "
        f"duration={result.duration_seconds:.2f}s | report_size={size_mb:.2f}MB | "
        f"report={_format_rel_path(result.report_path, repo_root)}{error}"
    )


def run_scenarios(argv: Sequence[str] | None = None) -> Iterator[ScenarioResult]:
    """按 CLI 参数逐个执行场景，返回结构化结果且不向标准输出打印摘要。"""
    parser = _build_parser()
    args = parser.parse_args(argv)
    scenario_names = _parse_scenarios(args.scenario)

    repo_root = resolve_repo_root()
    base_report_dir = repo_root / args.report_dir
    for scenario_name in scenario_names:
        target_dir = (
            base_report_dir if len(scenario_names) == 1 else base_report_dir / scenario_name
        )
        yield _run_single_scenario(scenario_name, args, repo_root, target_dir)


def main(argv: Sequence[str] | None = None) -> int:
    """CLI 主入口，执行指定场景并返回进程退出码。"""
    repo_root = resolve_repo_root()
    passed = True
    for result in run_scenarios(argv):
        _print_result(result, repo_root)
        passed = passed and result.passed
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
