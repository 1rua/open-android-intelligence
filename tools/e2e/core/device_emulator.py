"""模拟器快照、启动状态和进程回收。"""

from __future__ import annotations

import logging
import os
import shutil
import subprocess
from typing import Any

from .adb_command import E2EDeviceError
from .project_paths import resolve_toolchains_root


class DeviceEmulator:
    def _locate_emulator(self) -> str:
        """定位 AVD emulator 可执行文件（优先 `.toolchains/android-sdk/emulator/emulator`）。"""
        toolchains = resolve_toolchains_root(self.repo_root)
        sdk_emu = toolchains / "android-sdk" / "emulator" / "emulator"
        if sdk_emu.is_file() and os.access(sdk_emu, os.X_OK):
            return str(sdk_emu)
        path_emu = shutil.which("emulator")
        if path_emu:
            return path_emu
        raise E2EDeviceError(
            f"未找到 Android emulator 可执行文件（已检查 {sdk_emu} 与 PATH）"
        )

    @staticmethod
    def _terminate_process(
        proc: subprocess.Popen[Any] | None, timeout: float = 10.0
    ) -> None:
        """温和等待并在超时后终止后台模拟器进程。"""
        if proc is None:
            return
        try:
            proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            proc.terminate()
        else:
            return
        try:
            proc.wait(timeout=3.0)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=2.0)

    def _emulator_environment(self) -> dict[str, str]:
        toolchains = resolve_toolchains_root(self.repo_root)
        env = os.environ.copy()
        avd_home = toolchains / "avd-home" / ".android" / "avd"
        if "ANDROID_AVD_HOME" not in env and avd_home.is_dir():
            env["ANDROID_AVD_HOME"] = str(avd_home)
        android_sdk = toolchains / "android-sdk"
        if "ANDROID_SDK_ROOT" not in env and android_sdk.is_dir():
            env["ANDROID_SDK_ROOT"] = str(android_sdk)

        return env

    def start_emulator_snapshot(
        self,
        avd_name: str,
        snapshot_name: str,
        *,
        timeout: float = 60.0,
    ) -> subprocess.Popen[Any]:
        """无头冷启指定 AVD 并加载黄金快照，随后等待设备通过 ADB 上线。"""
        if not avd_name or not snapshot_name:
            raise E2EDeviceError("avd_name 与 snapshot_name 均不能为空")

        emu_bin = self._locate_emulator()
        env = self._emulator_environment()
        cmd = [
            emu_bin, f"@{avd_name}", "-snapshot", snapshot_name,
            "-no-snapshot-save", "-no-window", "-no-audio", "-no-boot-anim", "-no-metrics",
            "-gpu", "swiftshader_indirect",
        ]
        try:
            proc = subprocess.Popen(
                cmd,
                cwd=str(self.repo_root),
                env=env,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        except OSError as exc:
            raise E2EDeviceError(f"无法启动模拟器 {' '.join(cmd)}: {exc}") from exc

        self._launched_emulator_proc = proc
        if proc.poll() is not None:
            self._launched_emulator_proc = None
            raise E2EDeviceError(
                f"模拟器进程冷启后提前退出 (code={proc.returncode}): {' '.join(cmd)}"
            )
        ready = False
        try:
            self.wait_for_device(timeout=timeout)
            ready = True
        finally:
            if not ready:
                self._terminate_process(proc)
                if self._launched_emulator_proc is proc:
                    self._launched_emulator_proc = None
        return proc

    def stop_emulator(
        self,
        proc: subprocess.Popen[Any] | None = None,
        *,
        timeout: float = 15.0,
    ) -> None:
        """通过 `adb emu kill` 关闭运行中模拟器并收尾等待进程退出。"""
        target_proc = proc or self._launched_emulator_proc
        try:
            if self.serial or self.list_connected_devices():
                self.emu_command("kill", timeout=min(self.command_timeout, 8.0))
        except E2EDeviceError:
            logging.getLogger(__name__).debug("模拟器控制台关闭失败，继续等待进程退出", exc_info=True)
        self._terminate_process(target_proc, timeout=timeout)
        if target_proc is self._launched_emulator_proc:
            self._launched_emulator_proc = None

    def emu_command(self, *args: str, timeout: float | None = None) -> str:
        """向模拟器控制台发送 `adb emu ...` 指令（如快照列举或加载）。"""
        self.ensure_device_connected()
        proc = self._run(
            ["emu", *args],
            check=False,
            timeout=timeout or self.command_timeout,
        )
        detail = (proc.stderr or proc.stdout or "").strip()
        if proc.returncode != 0 or any(
            line.strip().startswith("KO:") for line in detail.splitlines()
        ):
            raise E2EDeviceError(
                f"模拟器指令失败: adb emu {' '.join(args)} -> {detail}"
            )
        return (proc.stdout or "").strip()
