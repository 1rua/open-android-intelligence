"""Android ADB 设备驱动封装模块（所有子进程调用强制携带超时与相对路径推导）。"""

from __future__ import annotations

import logging
import os
import shlex
import shutil
import subprocess
import time
from pathlib import Path
from typing import Any

from .adb_command import E2EDeviceError, run_adb_command
from .device_apps import DEFAULT_APK_REL_PATH, DEFAULT_APP_ACTIVITY, DEFAULT_APP_PACKAGE, DeviceApps
from .device_emulator import DeviceEmulator
from .layout_pruner import (
    SemanticNode,
    prune_android_cli_json,
    prune_layout_xml,
)
from .project_paths import resolve_repo_root, resolve_toolchains_root

__all__ = ["AdbAndroidDriver", "DEFAULT_APP_ACTIVITY", "DEFAULT_APP_PACKAGE", "DEFAULT_APK_REL_PATH", "E2EDeviceError"]


def _encode_adb_input_text(text: str) -> str:
    """将文本转换为 `adb shell input text` 安全的命令行参数字符串。"""
    # `adb shell input text` 将 `%s` 解析为空格；其他特殊字符通过 shlex.quote 保护
    encoded = text.replace(" ", "%s")
    return shlex.quote(encoded)


class AdbAndroidDriver(DeviceApps, DeviceEmulator):
    """面向 Compose / Android 真机与模拟器的 ADB 底层驱动。"""

    def __init__(
        self,
        serial: str | None = None,
        repo_root: Path | None = None,
        command_timeout: float = 15.0,
    ) -> None:
        self.repo_root = (repo_root or resolve_repo_root()).resolve()
        self.toolchains_root = resolve_toolchains_root(self.repo_root)
        self.command_timeout = float(command_timeout)
        self.serial: str | None = serial
        self._adb_bin = self._locate_adb()
        self._android_cli = shutil.which("android")
        self._launched_emulator_proc: subprocess.Popen[Any] | None = None

    def _locate_adb(self) -> str:
        """优先定位项目共享工具链中的 adb，再回退到系统 PATH。"""
        sdk_adb = self.toolchains_root / "android-sdk" / "platform-tools" / "adb"
        if sdk_adb.is_file() and os.access(sdk_adb, os.X_OK):
            return str(sdk_adb)
        path_adb = shutil.which("adb")
        if path_adb:
            return path_adb
        return "adb"

    def _adb_base_cmd(self, with_serial: bool = True) -> list[str]:
        """构造带可选 `-s <serial>` 的基础 adb 命令前缀。"""
        cmd = [self._adb_bin]
        if with_serial and self.serial:
            cmd.extend(["-s", self.serial])
        return cmd

    def _run(
        self,
        args: list[str],
        *,
        timeout: float | None = None,
        with_serial: bool = True,
        binary: bool = False,
        check: bool = True,
        accepted_error: str | None = None,
    ) -> subprocess.CompletedProcess[Any]:
        """执行带严格超时的 adb 子进程命令。"""
        effective_timeout = self.command_timeout if timeout is None else float(timeout)
        cmd = self._adb_base_cmd(with_serial=with_serial) + args
        return run_adb_command(
            cmd, timeout=effective_timeout, cwd=self.repo_root, binary=binary, check=check, accepted_error=accepted_error,
        )

    def list_connected_devices(self) -> list[str]:
        """列出当前处于在线 `device` 状态的全部 ADB 设备序列号。"""
        proc = self._run(["devices"], with_serial=False, timeout=self.command_timeout)
        serials: list[str] = []
        for raw_line in proc.stdout.splitlines():
            line = raw_line.strip()
            if not line or line.startswith("List of devices"):
                continue
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                serials.append(parts[0])
        return serials

    def ensure_device_connected(self) -> str:
        """确认目标设备在线；未显式指定 serial 时自动选择唯一在线设备。"""
        devices = self.list_connected_devices()
        if not devices:
            raise E2EDeviceError(
                "未发现可用在线 Android 设备或模拟器（请先连接设备或启动模拟器）"
            )
        if self.serial:
            if self.serial not in devices:
                raise E2EDeviceError(
                    f"目标设备 {self.serial} 不在线，当前在线设备: {devices}"
                )
            return self.serial
        if len(devices) > 1:
            raise E2EDeviceError(
                f"检测到多台在线设备 {devices}，请通过 --device 显式指定序列号"
            )
        self.serial = devices[0]
        return self.serial

    def _ready_error(self, timeout: float) -> str | None:
        boot = self._run(["shell", "getprop", "sys.boot_completed"], check=False, timeout=timeout)
        value = (boot.stdout or "").strip()
        if boot.returncode == 0 and value == "1":
            return None
        if boot.returncode == 0 and not value:
            ping = self._run(["shell", "true"], check=False, timeout=timeout)
            if ping.returncode == 0:
                return None
            return (ping.stderr or ping.stdout or f"adb shell true 失败 (code={ping.returncode})").strip()
        return (boot.stderr or f"sys.boot_completed={value!r} (code={boot.returncode})").strip()

    def _probe_target(self, timeout: float) -> tuple[str | None, str]:
        devices = self.list_connected_devices()
        if self.serial and self.serial not in devices:
            return None, f"目标设备 {self.serial} 暂不在线，当前在线设备: {devices}"
        if not self.serial and len(devices) > 1:
            raise E2EDeviceError(f"检测到多台在线设备 {devices}，请通过 --device 显式指定序列号")
        if not devices:
            return None, "未发现处于 device 状态的在线设备"
        previous = self.serial
        self.serial = self.serial or devices[0]
        completed = False
        try:
            error = self._ready_error(timeout)
            completed = True
        finally:
            if not completed:
                self.serial = previous
        return (self.serial, "") if error is None else (None, error)

    def wait_for_device(
        self, timeout: float = 30.0, poll_interval: float = 0.4
    ) -> str:
        """等待目标设备重连上线并可响应 ADB Shell 指令（如快照恢复后等待 adbd 重建连接）。"""
        timeout_sec = max(0.01, float(timeout))
        deadline = time.monotonic() + timeout_sec
        last_error = "设备尚未出现在 adb devices 在线列表中"

        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise E2EDeviceError(
                    f"等待设备上线超时 ({timeout_sec:.1f}s): {last_error}"
                )
            probe_timeout = min(self.command_timeout, max(1.0, remaining))
            try:
                target, last_error = self._probe_target(probe_timeout)
                if target is not None:
                    return target
            except E2EDeviceError as exc:
                if "多台在线设备" in str(exc):
                    raise
                last_error = str(exc)

            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise E2EDeviceError(
                    f"等待设备上线超时 ({timeout_sec:.1f}s): {last_error}"
                )
            time.sleep(min(max(0.01, float(poll_interval)), remaining))

    def dump_semantics(self) -> list[SemanticNode]:
        """采集并精简当前屏幕的无障碍语义树。

        优先使用 `adb exec-out uiautomator dump /dev/tty`，稳定获取 Compose
        `testTagsAsResourceId` 映射的 `resource-id`；异常时先后回退到
        `/sdcard/window_dump.xml` 与 `android layout` JSON。
        """
        self.ensure_device_connected()
        errors: list[str] = []

        for probe in (self._stream_layout, self._file_layout):
            try:
                return probe()
            except E2EDeviceError as exc:
                errors.append(str(exc))
        # 策略 3：回退到 `android layout` CLI JSON
        if self._android_cli:
            cmd = [self._android_cli, "layout", "--full"]
            if self.serial:
                cmd.extend(["--device", self.serial])
            try:
                cli_proc = subprocess.run(
                    cmd,
                    capture_output=True,
                    text=True,
                    timeout=self.command_timeout,
                    cwd=str(self.repo_root),
                )
                if cli_proc.returncode == 0 and cli_proc.stdout.strip():
                    nodes = prune_android_cli_json(cli_proc.stdout)
                    if nodes:
                        return nodes
                errors.append(
                    f"android layout 失败 (code={cli_proc.returncode}): {cli_proc.stderr.strip()}"
                )
            except (OSError, subprocess.SubprocessError) as exc:
                errors.append(f"android layout 异常: {exc}")

        raise E2EDeviceError(f"无法采集界面语义树: {'; '.join(errors)}")

    def _stream_layout(self) -> list[SemanticNode]:
        proc = self._run(["exec-out", "uiautomator", "dump", "/dev/tty"], check=False, timeout=self.command_timeout)
        if "<hierarchy" not in (proc.stdout or ""):
            raise E2EDeviceError(f"uiautomator /dev/tty 未返回 hierarchy (code={proc.returncode})")
        nodes = prune_layout_xml(proc.stdout)
        if not nodes:
            raise E2EDeviceError("uiautomator /dev/tty 解析结果为空")
        return nodes

    def _file_layout(self) -> list[SemanticNode]:
        dump_remote = "/sdcard/window_dump.xml"
        self._run(["shell", "uiautomator", "dump", dump_remote], timeout=self.command_timeout)
        proc = self._run(["exec-out", "cat", dump_remote], timeout=self.command_timeout)
        if "<hierarchy" not in (proc.stdout or ""):
            raise E2EDeviceError("window_dump.xml 未包含 hierarchy 根节点")
        nodes = prune_layout_xml(proc.stdout)
        if not nodes:
            raise E2EDeviceError("window_dump.xml 解析结果为空")
        return nodes

    def capture_screenshot_bytes(self) -> bytes:
        """抓取当前设备屏幕 PNG 原始字节。"""
        self.ensure_device_connected()
        proc = self._run(
            ["exec-out", "screencap", "-p"],
            binary=True,
            timeout=self.command_timeout,
        )
        raw = bytes(proc.stdout or b"")
        if not raw.startswith(b"\x89PNG\r\n\x1a\n"):
            raise E2EDeviceError(
                f"设备截图返回非法 PNG 数据 (len={len(raw)})"
            )
        return raw

    def tap_point(self, x: int, y: int) -> None:
        """点击屏幕指定坐标像素点。"""
        self.ensure_device_connected()
        self._run(["shell", "input", "tap", str(int(x)), str(int(y))])

    def swipe_points(
        self,
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        duration_ms: int = 300,
    ) -> None:
        """从 (x1, y1) 滑动到 (x2, y2)。"""
        self.ensure_device_connected()
        self._run(
            [
                "shell",
                "input",
                "swipe",
                str(int(x1)),
                str(int(y1)),
                str(int(x2)),
                str(int(y2)),
                str(max(50, int(duration_ms))),
            ]
        )

    def clear_text(self, count: int = 64) -> None:
        """清空当前聚焦输入框中的文本内容。"""
        self.ensure_device_connected()
        # 先尝试 Android 12+ 原生 Ctrl+A 全选 + 退格，再移动光标到末尾补退格以兜底旧输入框
        self._run(["shell", "input", "keycombination", "113", "29"], check=False)
        self._run(["shell", "input", "keyevent", "67"], check=False)
        steps = max(0, min(int(count), 120))
        if steps > 0:
            self._run(["shell", "input", "keyevent", "123"], check=False)
            del_codes = ["67"] * steps
            self._run(["shell", "input", "keyevent", *del_codes], check=False)

    def input_text(self, text: str, *, clear_first: bool = False) -> None:
        """向当前聚焦输入框键入文本，自动处理空格 `%s` 与 Shell 安全转义。"""
        self.ensure_device_connected()
        if clear_first:
            self.clear_text()
        if not text:
            return
        safe_arg = _encode_adb_input_text(text)
        self._run(["shell", f"input text {safe_arg}"])

    def press_back(self) -> None:
        """发送系统返回键 (`KEYCODE_BACK`)。"""
        self.ensure_device_connected()
        self._run(["shell", "input", "keyevent", "4"])

    def press_enter(self) -> None:
        """发送回车确认键 (`KEYCODE_ENTER`)。"""
        self.ensure_device_connected()
        self._run(["shell", "input", "keyevent", "66"])

    def hide_keyboard(self) -> bool:
        """若当前软键盘处于弹出状态，发送返回键收起软键盘；未弹出则无操作。"""
        self.ensure_device_connected()
        proc = self._run(
            ["shell", "dumpsys", "input_method"], check=False, timeout=self.command_timeout
        )
        shown = False
        for line in (proc.stdout or "").splitlines():
            if "mInputShown=" in line:
                shown = "mInputShown=true" in line
                break
        if shown:
            self.press_back()
            return True
        return False

    def reverse_tcp(self, remote_port: int, local_port: int) -> None:
        """建立设备本地端口到宿主机端口的 ADB 反向隧道。"""
        self.ensure_device_connected()
        self._run(
            ["reverse", f"tcp:{int(remote_port)}", f"tcp:{int(local_port)}"]
        )

    def remove_reverse_tcp(self, remote_port: int | None = None) -> None:
        """移除指定或全部 ADB 反向转发规则，指定映射已不存在时视为已清理。"""
        if not self.serial and not self.list_connected_devices():
            return
        if remote_port is None:
            self._run(["reverse", "--remove-all"])
            return
        target = f"tcp:{int(remote_port)}"
        # ADB 仅在指定监听器缺失时返回这条诊断。
        self._run(["reverse", "--remove", target], accepted_error=f"error: listener '{target}' not found")

    def recent_crash_log(
        self, package: str | None = None, lines: int = 80
    ) -> str:
        """拉取设备近期崩溃日志，优先读取 crash 缓冲区。"""
        try:
            self.ensure_device_connected()
            proc = self._run(
                ["logcat", "-d", "-b", "crash", "-t", str(max(1, int(lines)))],
                check=False,
                timeout=min(self.command_timeout, 8.0),
            )
            text = (proc.stdout or "").strip()
            if text and "--------- beginning of crash" != text:
                if package and package in text:
                    return text
                if not package:
                    return text
            main_proc = self._run(
                [
                    "logcat",
                    "-d",
                    "-t",
                    str(max(1, int(lines) * 2)),
                    "AndroidRuntime:E",
                    "*:S",
                ],
                check=False,
                timeout=min(self.command_timeout, 8.0),
            )
            main_text = (main_proc.stdout or "").strip()
            if package and main_text:
                filtered = [
                    line for line in main_text.splitlines() if package in line or "FATAL" in line or "Exception" in line
                ]
                return "\n".join(filtered)
            return main_text or text
        except E2EDeviceError:
            logging.getLogger(__name__).debug("无法读取崩溃日志", exc_info=True)
            return ""
