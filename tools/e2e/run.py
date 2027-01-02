#!/usr/bin/env python3
"""Android 视觉留痕端到端测试单指令 CLI 入口。"""

from __future__ import annotations

import argparse
import os
import re
import sys
import time
from asyncio import CancelledError as AsyncCancelledError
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
from tools.e2e.real_codex_commands import CODEX_COMMANDS
from tools.e2e.scenario_failure import ScenarioCleanup, ScenarioFailure, print_failure_traceback, record_failure
from tools.e2e.scenarios import SCENARIOS
from tools.e2e.streaming import STREAMING, run_streaming

REAL_SCENARIOS = (
    "agent_history_and_send", "agent_session_controls", "agent_foreground_recovery",
    "agent_switch_during_disconnect", "agent_message_identity", "agent_send_failure",
    CODEX_COMMANDS,
)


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


def _available_scenarios() -> list[str]:
    return sorted([*SCENARIOS, STREAMING, *REAL_SCENARIOS])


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
    choices = _available_scenarios()
    unknown = [name for name in names if name not in choices]
    if unknown:
        available = ", ".join(choices)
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
        help=f"要执行的场景名（可选: {', '.join(_available_scenarios())}）",
    )
    parser.add_argument(
        "--device",
        default=None,
        help="目标 Android 设备序列号（默认自动选择唯一在线设备）",
    )
    _add_auth_arguments(parser)
    parser.add_argument("--stream-test", help="仅执行指定的流式仪表测试方法")
    parser.add_argument("--record", action="store_true", help="在专用模拟器上录制单项流式或真实会话测试")
    parser.add_argument("--rounds", type=int, help="真实会话收发或恢复次数，历史续发默认两轮，其余默认一轮")
    parser.add_argument("--model", help="从真实目录点选模型的标识")
    parser.add_argument("--agent", help="真实会话验收的 Agent 标识")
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


def _add_auth_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--auth-mode",
        choices=("auto", "snapshot", "local-sim", "real-host"),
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
        print_failure_traceback(evidence, report_exc, args.verbose)
        return report_dir / "report.html", 0, report_exc


def _summarize_errors(evidence: EvidenceRecorder, errors: Sequence[tuple[str, Exception | None]]) -> str:
    return "；".join(
        f"{label}：{' '.join(evidence.redact_text(str(error) or type(error).__name__).splitlines())[:160]}"
        for label, error in errors
        if error is not None
    )


def _start_auth_environment(
    args: argparse.Namespace, driver: AdbAndroidDriver, evidence: EvidenceRecorder, cleanup: ScenarioCleanup,
) -> IsolatedAuthEndpoint:
    cleanup.environment = AuthEnvironmentManager(
        mode=args.auth_mode, driver=driver, repo_root=driver.repo_root, snapshot_name=args.snapshot, avd_name=args.avd,
    )
    # 只有快照策略允许由明确指定的 AVD 冷启动设备。
    if not args.avd or args.auth_mode == "local-sim":
        driver.ensure_device_connected()
    # 认证启动失败时也需要保留在线设备的现场。
    evidence.driver = driver
    if args.verbose:
        # 提示即将启动的认证模式。
        print(f"[E2E] 启动隔离认证环境 (mode={args.auth_mode}) ...", file=sys.stderr)
    return cleanup.environment.start()


def _execute(scenario_name, args, repo_root, report_dir, evidence, cleanup):
    driver = auth = None
    if scenario_name == STREAMING:
        # 合成样本不启动认证和自动失败截图。显式录屏会包含模拟器全屏。
        run_streaming(args, repo_root, report_dir, evidence)
    elif scenario_name in REAL_SCENARIOS:
        from tools.e2e.real_agent import run_real_agent

        auth = run_real_agent(args, evidence, report_dir, scenario_name, repo_root)
    else:
        driver = AdbAndroidDriver(serial=args.device, repo_root=repo_root)
        auth = _start_auth_environment(args, driver, evidence, cleanup)
        evidence.add_secret(auth.fixture_token)
        _run_on_device(scenario_name, args, evidence, driver, auth, report_dir)
    return driver, auth


def _run_single_scenario(
    scenario_name: str, args: argparse.Namespace, repo_root: Path, report_dir: Path,
) -> ScenarioResult:
    evidence = EvidenceRecorder()
    started = time.monotonic()
    driver = None
    auth = None
    interruption: KeyboardInterrupt | SystemExit | AsyncCancelledError | None = None
    passed = False
    cleanup = ScenarioCleanup(evidence)
    execution = ScenarioFailure()
    try:
        with cleanup:
            with execution:
                driver, auth = _execute(scenario_name, args, repo_root, report_dir, evidence, cleanup)
            # 先记录执行失败和现场，再退出认证环境。
            record_failure(evidence, f"场景 {scenario_name} 执行失败", execution.error, args.verbose)
        passed = execution.error is None and cleanup.error is None
    except (KeyboardInterrupt, SystemExit, AsyncCancelledError) as signal_error:
        # 为 CLI 中断和协程取消留痕，保留调用方原有的退出语义。
        interruption = signal_error
        raise
    finally:
        # 认证环境可能已断开设备，中断和清理失败只记录错误和堆栈。
        evidence.driver = None
        record_failure(evidence, f"场景 {scenario_name} 执行中断", interruption, False)
        record_failure(evidence, "隔离环境清理失败", cleanup.error, args.verbose)
        device = driver.serial if driver is not None else args.device
        report_path, report_size_bytes, report_error = _write_scenario_report(
            scenario_name, args, report_dir, evidence, auth, device or "auto", passed, time.monotonic() - started,
        )
        if interruption is not None and report_error is not None:
            # 报告不可写时，在原中断上附加脱敏诊断。
            interruption.add_note(evidence.redact_text(f"报告生成失败：{report_error}"))
    # 单行摘要按阶段标出执行、清理和报告写入错误。
    error_summary = _summarize_errors(evidence, (
        ("执行失败", execution.error), ("隔离环境清理失败", cleanup.error), ("报告生成失败", report_error),
    ))
    return ScenarioResult(
        scenario_name, len(evidence.steps), time.monotonic() - started, report_path, report_size_bytes,
        execution.error, cleanup.error, report_error, error_summary,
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


def validate_real_run(parser: argparse.ArgumentParser, args: argparse.Namespace, scenario_names: Sequence[str]) -> None:
    if args.auth_mode != "real-host" or not all(name in REAL_SCENARIOS for name in scenario_names):
        parser.error("真实会话场景须单独指定 --auth-mode real-host，禁止回退到模拟后端")
    if not re.fullmatch(r"emulator-[0-9]+", args.device or "") or args.avd or args.clear_app_state is not None:
        parser.error("请明确指定专用模拟器，不允许清理现有应用数据")
    if CODEX_COMMANDS in scenario_names and args.agent != "codex":
        parser.error("Codex 命令场景须使用 --agent codex")
    if CODEX_COMMANDS in scenario_names and args.record:
        parser.error("Codex 命令场景只保留脱敏计数，请关闭录屏")
    history = "agent_history_and_send" in scenario_names
    if args.rounds is None:
        args.rounds = 2 if history else 1
    if history and args.rounds < 2:
        parser.error("历史重开后还需续发，请用 --rounds 指定至少两轮")
    if not args.agent or args.stream_test or args.rounds < 1:
        parser.error("请用 --agent 指定实际测试后端")


def run_scenarios(argv: Sequence[str] | None = None) -> Iterator[ScenarioResult]:
    """按 CLI 参数逐个执行场景，返回结构化结果且不向标准输出打印摘要。"""
    parser = _build_parser()
    args = parser.parse_args(argv)
    scenario_names = _parse_scenarios(args.scenario)

    repo_root = resolve_repo_root()
    base_report_dir = repo_root / args.report_dir
    # 隔离测试单独准备应用，避免混入其他场景的认证或清理步骤。
    if args.auth_mode == "real-host" or any(name in REAL_SCENARIOS for name in scenario_names):
        validate_real_run(parser, args, scenario_names)
    elif STREAMING in scenario_names:
        if len(scenario_names) != 1 or args.auth_mode != "auto" or args.avd or args.clear_app_state is not None:
            parser.error("流式验收需单独运行，使用独立安装包，无需认证、快照或清理数据")
        if args.record and not args.stream_test:
            parser.error("录屏时请通过 --stream-test 指定单个方法")
        args.auth_mode = "isolated"
        base_report_dir /= f"streaming-{time.time_ns()}"
    elif args.stream_test is not None or args.record:
        parser.error("--stream-test 和 --record 仅适用于 streaming_reply")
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
