#!/usr/bin/env python3
"""按清单在 Android 设备上执行 Journey XML，并记录验证结果。"""

import json
import sys
import time
import xml.etree.ElementTree as ET
from datetime import datetime
from pathlib import Path

from journey_actions import Status, StepResult, read_actions
from journey_device import AndroidDevice, CommandError, DeviceUnavailableError
from journey_report import CaseResult, write_case, write_summary
from journey_scenarios import run_case_actions

JOURNEYS = Path(__file__).resolve().parent
PROJECT_ROOT = JOURNEYS.parents[2]


def check_device(device):
    commands = []
    try:
        device.select_device(commands)
    except DeviceUnavailableError as error:
        return StepResult("检查测试设备", Status.UNVERIFIED, str(error), commands)
    except CommandError as error:
        return StepResult("检查测试设备", Status.FAILED, str(error), commands)
    return None


def run_steps(case, actions, target, device, device_issue):
    if device_issue:
        case.diagnostics.append(device_issue)
        case.steps = [StepResult(action, Status.UNVERIFIED, device_issue.comment) for action in actions]
        return
    commands = []
    try:
        device.reset_app(target, commands)
    except CommandError as error:
        case.diagnostics.append(StepResult("重启待测应用", Status.FAILED, str(error), commands))
        case.steps = [StepResult(action, Status.UNVERIFIED, "待测应用未启动，本步骤未执行") for action in actions]
        return
    case.steps = run_case_actions(case, actions, device, target)


def collect_artifacts(case, run_dir, device):
    artifacts = (
        ("采集设备截图", Path("screenshots") / f"{case.case_id}.png", device.screenshot),
        ("采集设备日志", Path("logs") / f"{case.case_id}.logcat", device.logcat),
    )
    for action, relative, capture in artifacts:
        commands = []
        try:
            (run_dir / relative).write_bytes(capture(commands))
        except (CommandError, OSError) as error:
            case.diagnostics.append(StepResult(action, Status.FAILED, str(error), commands))
        else:
            case.artifacts.append(relative)


def run_case(entry, target, run_dir, device, device_issue):
    case = CaseResult(entry["id"], entry["name"])
    started = time.monotonic()
    try:
        actions = read_actions(JOURNEYS / entry["journeyFile"])
    except (ET.ParseError, OSError, ValueError) as error:
        case.diagnostics.append(StepResult("读取用例 XML", Status.FAILED, str(error)))
        return case
    if not actions:
        case.diagnostics.append(StepResult("读取用例 XML", Status.FAILED, "用例没有可执行动作"))
        return case
    run_steps(case, actions, target, device, device_issue)
    case.duration = time.monotonic() - started
    if not device_issue:
        collect_artifacts(case, run_dir, device)
    return case


def main():
    manifest = json.loads((JOURNEYS / "test_plan_manifest.json").read_text(encoding="utf-8"))
    target = manifest["targetApp"]
    entries = manifest["modules"] + manifest["abnormalScenarios"]
    timestamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    run_dir = PROJECT_ROOT / "artifacts/test-runs" / timestamp
    run_dir.mkdir(parents=True)
    for directory in ("results", "screenshots", "logs"):
        (run_dir / directory).mkdir()

    device = AndroidDevice(PROJECT_ROOT)
    device_issue = check_device(device) if entries else None
    if device_issue:
        print(device_issue.comment, file=sys.stderr)
    cases = []
    for index, entry in enumerate(entries, 1):
        print(f"[{index:02d}/{len(entries):02d}] 执行 {entry['id']} {entry['name']}", flush=True)
        case = run_case(entry, target, run_dir, device, device_issue)
        write_case(run_dir, case)
        cases.append(case)
        print(f"  {case.status} ({case.duration:.2f}s)")
    metadata, report = write_summary(run_dir, cases, target, device.serial, timestamp)
    print(
        f"批次状态 {metadata['status']}，通过率 {metadata['passRate']:.1f}% ({metadata['passed']}/{metadata['total']})"
    )
    print(f"报告 {report.relative_to(PROJECT_ROOT)}")
    return int(metadata["status"] != Status.PASSED)


if __name__ == "__main__":
    sys.exit(main())
