"""执行 ADB 命令并解释调用边界的错误。"""

import subprocess
from pathlib import Path
from typing import Any


class E2EDeviceError(RuntimeError):
    """设备连接、ADB 命令执行或超时错误。"""


def _matches_adb_error(detail: str, executable: str, expected: str | None) -> bool:
    if expected is None:
        return False
    lines = detail.splitlines()
    # ADB 重启守护进程成功时会在真正的命令错误前打印两条提示。
    if len(lines) == 3 and lines[0].startswith("* daemon not running; starting now at "):
        if lines[1] == "* daemon started successfully":
            lines = lines[2:]
    prefix = f"{Path(executable).name}: "
    return len(lines) == 1 and lines[0].removeprefix(prefix) == expected


def _output_text(output: str | bytes | None) -> str:
    if isinstance(output, (bytes, bytearray)):
        output = output.decode("utf-8", errors="replace")
    return (output or "").strip()


def run_adb_command(
    command: list[str], *, timeout: float, cwd: Path, binary: bool, check: bool, accepted_error: str | None,
) -> subprocess.CompletedProcess[Any]:
    """执行命令，允许调用者按操作指定一条已知的幂等结果。"""
    try:
        proc = subprocess.run(command, capture_output=True, text=not binary, timeout=timeout, cwd=str(cwd))
    except subprocess.TimeoutExpired as error:
        # 报告超时和实际执行的命令。
        raise E2EDeviceError(f"ADB 命令执行超时 ({timeout:.1f}s): {' '.join(command)}") from error
    except OSError as error:
        # 保留进程启动失败的原因。
        raise E2EDeviceError(f"无法启动 ADB 命令 {' '.join(command)}: {error}") from error
    if check and proc.returncode != 0:
        # 两个输出流均可携带失败原因，必须一起核对才能接受幂等结果。
        detail = "\n".join(filter(None, (_output_text(proc.stderr), _output_text(proc.stdout))))
        if proc.returncode != 1 or not _matches_adb_error(detail, command[0], accepted_error):
            # 其他退出码和诊断仍按执行失败报告。
            raise E2EDeviceError(f"ADB 命令失败 (code={proc.returncode}): {' '.join(command)} -> {detail}")
    return proc
