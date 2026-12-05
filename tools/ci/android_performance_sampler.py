import json
import os
import re
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def parse_proc_stat(text: str) -> dict:
    """comm 可含空格和括号；第 22 字段 starttime 用于识别 PID 复用。"""
    close = text.rfind(")")
    if close < 0 or "(" not in text[:close]:
        raise ValueError("进程 stat 缺少名称边界")
    fields = text[close + 1:].split()
    if len(fields) < 22:
        raise ValueError("进程 stat 字段不足")
    return {
        "pid": int(text.split("(", 1)[0].strip()),
        "ppid": int(fields[1]),
        "cpu_ticks": int(fields[11]) + int(fields[12]),
        "starttime_ticks": int(fields[19]),
        "rss_pages": int(fields[21]),
    }


def parse_meminfo(text: str) -> dict:
    result = {}
    for line in text.splitlines():
        match = re.match(r"(\w+):\s+(\d+)(?:\s+(kB))?", line)
        if match:
            result[match[1]] = int(match[2]) * (1024 if match[3] else 1)
    return result


def parse_pressure(text: str) -> dict:
    result = {}
    for line in text.splitlines():
        parts = line.split()
        if not parts:
            continue
        values = {}
        for part in parts[1:]:
            key, value = part.split("=", 1)
            values[key] = int(value) if key == "total" else float(value)
        result[parts[0]] = values
    return result


def read_text(path: Path) -> str | None:
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError as error:
        # 指标不可读时保留具体来源和错误类别。
        print(f"指标读取失败 [{path}]: {type(error).__name__}", file=sys.stderr)
        return None


class ResourceSampler:
    def __init__(self, output: Path, working_directory: Path, interval: float = 1.0):
        self.output = output
        self.working_directory = working_directory.resolve()
        self.interval = interval
        self.stop = threading.Event()
        self.previous_cpu = None
        self.previous_processes = {}
        self.clock_ticks = os.sysconf("SC_CLK_TCK")
        self.page_size = os.sysconf("SC_PAGE_SIZE")
        self.peaks = {}
        self.samples = 0
        self.errors = []

    def snapshot(self) -> dict:
        sampled_at = time.monotonic()
        host = self.host_metrics()
        return {
            "timestamp": utc_now(),
            "monotonic_seconds": sampled_at,
            "host": host,
            "test_processes": self.worker_metrics(sampled_at),
        }

    def host_metrics(self) -> dict:
        host = self.cpu_metrics()
        memory_text = read_text(Path("/proc/meminfo"))
        if memory_text:
            memory = parse_meminfo(memory_text)
            host["memory"] = {name: memory.get(name) for name in ("MemTotal", "MemAvailable", "SwapTotal", "SwapFree")}
        pressure = {}
        for kind in ("cpu", "memory", "io"):
            text = read_text(Path("/proc/pressure") / kind)
            if text:
                pressure[kind] = parse_pressure(text)
        host["pressure"] = pressure
        return host

    def cpu_metrics(self) -> dict:
        text = read_text(Path("/proc/stat")) or ""
        cpu = next((line.split()[1:] for line in text.splitlines() if line.startswith("cpu ")), None)
        if not cpu:
            return {}
        values = [int(value) for value in cpu[:8]]
        total = sum(values)
        idle = values[3] + (values[4] if len(values) > 4 else 0)
        metrics = {"cpu_ticks": total}
        if self.previous_cpu:
            old_total, old_idle = self.previous_cpu
            elapsed = total - old_total
            metrics["cpu_busy_percent"] = 100 * (elapsed - (idle - old_idle)) / elapsed if elapsed > 0 else None
        self.previous_cpu = (total, idle)
        return metrics

    def worker_metrics(self, sampled_at: float) -> list[dict]:
        processes = []
        try:
            for path in Path("/proc").iterdir():
                if not path.name.isdigit():
                    continue
                process = self.read_worker(path)
                if process is not None:
                    self.update_worker_peak(process, sampled_at)
                    processes.append(process)
        except OSError as error:
            self.errors.append(type(error).__name__)
        return processes

    def read_worker(self, path: Path) -> dict | None:
        try:
            command = (path / "cmdline").read_bytes()
            if b"Gradle Test Executor" not in command or b"GradleWorkerMain" not in command:
                return None
            cwd = (path / "cwd").resolve(strict=True)
            if not cwd.is_relative_to(self.working_directory):
                return None
            stat = parse_proc_stat((path / "stat").read_text())
            status = parse_meminfo((path / "status").read_text())
        except (OSError, ValueError) as error:
            # 进程可以在两次读操作之间退出。仅记录需要调查的读取失败。
            if not isinstance(error, ProcessLookupError | FileNotFoundError):
                self.errors.append(f"{path.name}:{type(error).__name__}")
            return None
        return {
            "pid": stat["pid"], "starttime_ticks": stat["starttime_ticks"],
            "cpu_seconds": stat["cpu_ticks"] / self.clock_ticks,
            "rss_bytes": stat["rss_pages"] * self.page_size,
            "peak_rss_bytes": status.get("VmHWM"),
        }

    def update_worker_peak(self, process: dict, sampled_at: float) -> None:
        identity = process["pid"], process["starttime_ticks"]
        previous = self.previous_processes.get(identity)
        if previous:
            elapsed = sampled_at - previous[0]
            process["cpu_percent_one_core"] = (
                100 * (process["cpu_seconds"] - previous[1]) / elapsed if elapsed > 0 else None
            )
        self.previous_processes[identity] = sampled_at, process["cpu_seconds"]
        peak = self.peaks.setdefault(identity, dict(process))
        for name in ("cpu_seconds", "rss_bytes", "peak_rss_bytes"):
            if process.get(name) is not None:
                peak[name] = max(peak.get(name) or 0, process[name])

    def collect(self) -> None:
        try:
            with self.output.open("w", encoding="utf-8") as stream:
                while True:
                    stream.write(json.dumps(self.snapshot(), ensure_ascii=False) + "\n")
                    stream.flush()
                    self.samples += 1
                    if self.stop.wait(self.interval):
                        break
        except (OSError, ValueError) as error:
            self.errors.append(f"{type(error).__name__}: {error}")
