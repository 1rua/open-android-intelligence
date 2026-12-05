"""根据实际步骤状态生成用例 JSON、批次统计和 Markdown。"""

import json
from dataclasses import asdict, dataclass, field
from pathlib import Path

from journey_actions import Status, StepResult


def overall_status(statuses):
    observed = set(statuses)
    if observed == {Status.PASSED}:
        return Status.PASSED
    if Status.UNVERIFIED in observed and observed <= {Status.PASSED, Status.UNVERIFIED}:
        return Status.UNVERIFIED
    return Status.FAILED


@dataclass
class CaseResult:
    case_id: str
    name: str
    duration: float = 0
    steps: list[StepResult] = field(default_factory=list)
    diagnostics: list[StepResult] = field(default_factory=list)
    artifacts: list[Path] = field(default_factory=list)

    @property
    def status(self):
        if not self.steps:
            return Status.FAILED
        return overall_status(result.status for result in self.steps + self.diagnostics)


def write_json(path, payload):
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def write_case(run_dir, case):
    relative = Path("results") / f"{case.case_id}.result.json"
    write_json(
        run_dir / relative,
        {
            "journey": f"{case.case_id}: {case.name}",
            "status": case.status,
            "durationSeconds": round(case.duration, 2),
            "results": [asdict(step) for step in case.steps],
            "diagnostics": [asdict(item) for item in case.diagnostics],
        },
    )
    case.artifacts.insert(0, relative)


def summarize(cases, target, serial, timestamp):
    total = len(cases)
    passed = sum(case.status == Status.PASSED for case in cases)
    return {
        "batchId": f"BATCH-{timestamp}",
        "device": serial,
        "targetApp": target,
        "total": total,
        "passed": passed,
        "failed": sum(case.status == Status.FAILED for case in cases),
        "unverified": sum(case.status == Status.UNVERIFIED for case in cases),
        "passRate": 100 * passed / total if total else 0,
        "status": overall_status(case.status for case in cases),
        "timestamp": timestamp,
    }


def markdown_report(metadata, cases):
    target = metadata["targetApp"]
    device = metadata["device"] or "未选定在线 Android 设备"
    lines = [
        "# Open Android Intelligence 自动化回归测试报告",
        "",
        f"- 测试批次 `{metadata['batchId']}`",
        f"- 测试设备 {device}",
        f"- 待测应用 `{target['applicationId']}` ({target['buildVariant']})",
        f"- 批次状态 `{metadata['status']}`",
        "",
        "| 总用例 | PASSED | FAILED | UNVERIFIED | 通过率 |",
        "| ---: | ---: | ---: | ---: | ---: |",
        f"| {metadata['total']} | {metadata['passed']} | {metadata['failed']} | "
        f"{metadata['unverified']} | {metadata['passRate']:.1f}% |",
        "",
    ]
    if not cases:
        return "\n".join([*lines, "清单中没有可执行用例。", ""])
    lines.extend(
        [
            "| 用例编号 | 场景 | 状态 | 耗时 (秒) | 产物 |",
            "| --- | --- | --- | ---: | --- |",
        ]
    )
    for case in cases:
        links = ", ".join(f"[{path.name}]({path.as_posix()})" for path in case.artifacts)
        lines.append(f"| {case.case_id} | {case.name} | `{case.status}` | {case.duration:.2f} | {links} |")
    return "\n".join([*lines, ""])


def write_summary(run_dir, cases, target, serial, timestamp):
    metadata = summarize(cases, target, serial, timestamp)
    write_json(run_dir / "metadata.json", metadata)
    report = run_dir / "structured_test_report.md"
    report.write_text(markdown_report(metadata, cases), encoding="utf-8")
    return metadata, report
