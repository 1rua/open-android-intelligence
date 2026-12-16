"""短窗口保留排序，浸泡期间逐条保存过滤后的事件，不把整小时内容存入内存。"""

import json
from pathlib import Path
from tempfile import mkdtemp

MAX_EVENTS = 8_192


class CaptureError(Exception):
    """只携带固定的失败状态。"""


def evidence_path(artifacts):
    artifacts.mkdir(parents=True, exist_ok=True)
    return Path(mkdtemp(prefix="codex-", dir=artifacts)) / "events.jsonl"


class SequenceCheck:
    """Android 多线程日志可能乱序输出，仅保存连续区间和待补齐的编号。"""

    def __init__(self):
        self.first = self.last = self.boot = None
        self.pending = set()

    def accept(self, row):
        number = row.get("sequence")
        if not row.get("boot") or number is None:
            raise CaptureError("ANDROID_SEQUENCE_MISSING")
        if self.first is None:
            self.boot = row["boot"]
            self.first = self.last = number
            return
        if self.boot != row["boot"]:
            raise CaptureError("APP_BOOT_CHANGED")
        if self.first <= number <= self.last or number in self.pending:
            raise CaptureError("ANDROID_SEQUENCE_DUPLICATED")
        self.pending.add(number)
        while self.last + 1 in self.pending:
            self.last += 1
            self.pending.remove(self.last)
        while self.first - 1 in self.pending:
            self.first -= 1
            self.pending.remove(self.first)
        if len(self.pending) > MAX_EVENTS:
            raise CaptureError("ANDROID_SEQUENCE_GAP")


class CaptureWindow:
    """同一次取证仅打开一个 logcat 子进程，所有事件共享同一组匿名映射。"""

    def __init__(self, artifacts, metadata, soak):
        self.artifacts = artifacts
        self.metadata = metadata
        self.soak = soak
        self.counts = {"android": 0, "host": 0}
        self.rows = []
        self.sequences = SequenceCheck()
        self.path = None
        self.output = None

    def __enter__(self):
        if self.soak:
            self.path = evidence_path(self.artifacts)
            self.output = self.path.open("x", encoding="utf-8", buffering=1)
            self.write({"type": "SOAK_START", **self.metadata})
        return self

    def __exit__(self, kind, error, trace):
        if self.output is not None:
            try:
                if kind is not None:
                    self.write({"type": "SOAK_END", "result": "INCOMPLETE"})
            finally:
                self.output.close()

    def write(self, row):
        print(json.dumps(row), file=self.output)

    def collect(self, events):
        for event in events:
            if event is None:
                continue
            source = event["source"]
            self.counts[source] += 1
            if self.soak:
                self.write(event)
                if source == "android":
                    self.sequences.accept(event)
            elif self.counts[source] > MAX_EVENTS:
                raise CaptureError("EVENT_LIMIT")
            else:
                self.rows.append(event)

    def finish(self, host_required, redactor):
        if not self.counts["android"]:
            raise CaptureError("NO_ANDROID_EVIDENCE")
        if host_required and not self.counts["host"]:
            raise CaptureError("NO_HOST_EVIDENCE")
        summary = {
            "androidEvents": self.counts["android"], "hostEvents": self.counts["host"],
            "invalidJsonLines": redactor.invalid_json_lines, "invalidHostTimestamps": redactor.invalid_host_timestamps,
        }
        if self.soak:
            if self.sequences.pending:
                raise CaptureError("ANDROID_SEQUENCE_GAP")
            if redactor.invalid_json_lines or redactor.invalid_host_timestamps:
                raise CaptureError("INVALID_EVENT")
            self.write({"type": "SOAK_END", "result": "COMPLETE", **summary})
            return self.path
        path = evidence_path(self.artifacts)
        with path.open("x", encoding="utf-8") as output:
            print(json.dumps({"type": "CAPTURE", **self.metadata, **summary}), file=output)
            for event in sorted(self.rows, key=lambda event: event["atMs"]):
                print(json.dumps(event), file=output)
        return path
