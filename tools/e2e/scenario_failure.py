"""将 CLI 场景边界的异常转为可报告的结果，并保留中断信号。"""

from __future__ import annotations

import re
import sys
import traceback
from contextlib import AbstractContextManager
from types import TracebackType

from tools.e2e.core import DEFAULT_APP_PACKAGE, AuthEnvironmentManager, EvidenceRecorder


class ScenarioFailure(AbstractContextManager["ScenarioFailure"]):
    """在场景边界接收普通异常，保留原始对象和堆栈供报告使用。"""

    def __init__(self) -> None:
        self.error: Exception | None = None

    def __exit__(
        self, _exc_type: type[BaseException] | None, error: BaseException | None, _traceback: TracebackType | None,
    ) -> bool:
        # 同步任务取消属于普通异常，协程取消等控制信号继续传播。
        if not isinstance(error, Exception):
            return False
        self.error = error
        return True


class ScenarioCleanup(AbstractContextManager["ScenarioCleanup"]):
    """退出时清理已创建的认证环境，单独保留清理失败。"""

    def __init__(self, evidence: EvidenceRecorder) -> None:
        self.environment: AuthEnvironmentManager | None = None
        self.error: Exception | None = None
        self._evidence = evidence

    def __exit__(
        self, _exc_type: type[BaseException] | None, active_error: BaseException | None,
        _traceback: TracebackType | None,
    ) -> None:
        if self.environment is None:
            return
        with ScenarioFailure() as cleanup:
            self.environment.close()
        self.error = cleanup.error
        if active_error is not None and self.error is not None:
            # 将清理诊断附在正在传播的中断上，保留中断的退出语义。
            details = _redacted_traceback(self._evidence, self.error, chain=False)
            active_error.add_note(f"隔离环境清理失败：\n{details}")


def _redacted_traceback(evidence: EvidenceRecorder, error: BaseException, *, chain: bool = True) -> str:
    return evidence.redact_text("".join(traceback.format_exception(error, chain=chain)))


def print_failure_traceback(evidence: EvidenceRecorder, error: BaseException, verbose: bool) -> None:
    """按 CLI 详细输出开关写入脱敏的异常堆栈。"""
    if verbose:
        print(_redacted_traceback(evidence, error), file=sys.stderr, end="")


def _app_crash_types(details: str) -> list[str]:
    """仅提取目标应用主进程的异常类名，避免在终端披露设备日志正文。"""
    matches = []
    in_app = False
    for line in details.splitlines():
        _, separator, message = line.partition("AndroidRuntime: ")
        if not separator:
            continue
        if message.startswith("Process: "):
            in_app = message.startswith(f"Process: {DEFAULT_APP_PACKAGE},")
        elif in_app:
            name = message.removeprefix("Caused by: ").partition(":")[0]
            if re.fullmatch(r"(?:[a-zA-Z_][\w$]*\.)+[\w$]+(?:Exception|Error)", name):
                matches.append(name)
    return matches


def record_failure(
    evidence: EvidenceRecorder, label: str, error: BaseException | None, verbose: bool,
) -> None:
    """把场景失败连同原始堆栈送入 HTML 和 JSON 共用的证据流。"""
    if error is None:
        return
    print_failure_traceback(evidence, error, verbose)
    if evidence.driver is None:
        evidence.capture_failure_step(label, error)
        return

    with ScenarioFailure() as capture:
        step = evidence.capture_failure_step(label, error)
        if verbose:
            # 崩溃记录可能来自此前运行，仅作诊断，不替换场景的原始结果。
            names = _app_crash_types(step.detail)
            if names:
                print(f"[E2E] 应用近期异常类型 {' > '.join(names)}", file=sys.stderr)
    if capture.error is not None:
        # 设备取证意外失败时，单独记录原始错误和取证错误。
        evidence.driver = None
        evidence.capture_failure_step(label, error)
        evidence.capture_failure_step("失败现场采集失败", capture.error)
        print_failure_traceback(evidence, capture.error, verbose)
