"""按 Gradle 输出路径和内容摘要确认本次报告的归属及任务计时。"""

import hashlib
import re
from html.parser import HTMLParser
from pathlib import Path

UNKNOWN = {"status": "unknown"}


class ProfileParser(HTMLParser):
    """按 Gradle 原生 profile 的标题和表格读取，不依赖 CSS 排列。"""
    def __init__(self):
        super().__init__()
        self.heading = ""
        self.section = ""
        self.in_heading = False
        self.cell = None
        self.row = None
        self.rows = []

    def handle_starttag(self, tag, attrs):
        if tag in ("h2", "h3"):
            self.in_heading = True
            self.heading = ""
        elif tag == "tr":
            self.row = []
        elif tag in ("td", "th") and self.row is not None:
            self.cell = ""

    def handle_data(self, data):
        if self.in_heading:
            self.heading += data
        if self.cell is not None:
            self.cell += data

    def handle_endtag(self, tag):
        if tag in ("h2", "h3"):
            self.in_heading = False
            self.section = self.heading.strip()
        elif tag in ("td", "th") and self.cell is not None:
            self.row.append(" ".join(self.cell.split()))
            self.cell = None
        elif tag == "tr" and self.row is not None:
            self.rows.append((self.section, self.row))
            self.row = None


def parse_duration(value: str) -> float:
    units = {"d": 86400, "h": 3600, "m": 60, "s": 1, "ms": .001}
    parts = re.findall(r"([\d,.]+)\s*(ms|d|h|m|s)", value)
    if not parts:
        raise ValueError(f"无法解析 Gradle 时间：{value}")
    return sum(float(number.replace(",", "")) * units[unit] for number, unit in parts)


def parse_gradle_profile(profile: Path | None, run: dict | None = None) -> dict:
    if profile and profile.is_file():
        paths = [profile]
        selection = "explicit_file"
    elif profile and profile.is_dir():
        recorded = run.get("profile_reports", []) if run else []
        if not isinstance(recorded, list) or any(not isinstance(path, str) for path in recorded) or len(set(recorded)) != 1:
            return {**UNKNOWN, "reason": "run.json 没有唯一的本次 profile 路径，禁止混入目录中的历史报告"}
        path = profile / Path(recorded[0]).name
        if not path.is_file():
            return {**UNKNOWN, "reason": "本次记录的 profile 文件不在指定目录中", "recorded_relative_path": recorded[0]}
        expected_hash = run.get("profile_sha256", {}).get(recorded[0])
        if not expected_hash or hashlib.sha256(path.read_bytes()).hexdigest() != expected_hash:
            return {**UNKNOWN, "reason": "profile 内容摘要不匹配本次运行，禁止使用同名历史报告"}
        paths = [path]
        selection = "run_stdout"
    else:
        return {**UNKNOWN, "reason": "没有 Gradle --profile HTML"}
    reports = []
    for path in paths:
        reports.append(profile_rows(path))
    return {"status": "measured" if any(r["tasks"] or r["summary_seconds"] for r in reports) else "unknown", "selection": selection, "reports": reports, "limits": "时间精度以 Gradle HTML 的显示精度为限；并行任务累计时间不能当构建墙钟。"}


def profile_rows(path: Path) -> dict:
    parser = ProfileParser()
    parser.feed(path.read_text(encoding="utf-8"))
    summary, configuration, tasks = {}, [], []
    project = ""
    for section, cells in parser.rows:
        if len(cells) < 2:
            continue
        try:
            seconds = parse_duration(cells[1])
        except ValueError:
            continue
        label = cells[0]
        if section == "Summary":
            summary[label] = seconds
        elif section == "Configuration":
            configuration.append({"project": label, "seconds": seconds})
        elif section == "Task Execution":
            project = record_task(cells, seconds, project, tasks)
    return {"file": path.name, "summary_seconds": summary, "configuration": configuration, "tasks": tasks}


def record_task(cells: list[str], seconds: float, project: str, tasks: list[dict]) -> str:
    label = cells[0]
    if len(cells) < 3:
        return label if label.startswith(":") else project
    if cells[2] == "(total)":
        return label
    if label.startswith(":") or project:
        task = label if label.startswith(":") else f"{project.rstrip(':')}:{label}"
        tasks.append({"task": task, "seconds": seconds, "result": cells[2]})
    return project
