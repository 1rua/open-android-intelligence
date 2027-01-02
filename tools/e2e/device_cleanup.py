"""只将本次验收的失败交给清理动作，避免误认外层正在处理的异常。"""

from collections.abc import Callable
from contextlib import AbstractContextManager
from dataclasses import dataclass
from subprocess import TimeoutExpired
from types import TracebackType

from tools.e2e.core import E2EDeviceError


def report_device_failure(original: BaseException | None, message: str, error: type[Exception]) -> None:
    """设备返回可能包含私密信息，清理和补查失败都只报告预设诊断。"""
    if original is None:
        raise error(message) from None
    original.add_note(message)


@dataclass(frozen=True)
class DeviceCleanup(AbstractContextManager["DeviceCleanup"]):
    """上下文退出时始终清理，原异常和取消信号由调用方继续处理。"""

    message: str
    action: Callable[[], None]

    def __exit__(
        self, _exc_type: type[BaseException] | None, original: BaseException | None, _traceback: TracebackType | None,
    ) -> None:
        try:
            self.action()
        except (E2EDeviceError, TimeoutError, TimeoutExpired):
            report_device_failure(original, self.message, E2EDeviceError)
