"""历史 Android CLI 的命令边界与界面节点定位。"""

from __future__ import annotations

import json
import logging
import os
import re
import subprocess
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from cli_models import PROJECT_ROOT

DEFAULT_ANDROID_CLI = os.path.expanduser("~/.local/bin/android")


class CommandRunner:
    """通用命令行执行器"""
    def __init__(self, cwd: Path = PROJECT_ROOT, env: Optional[Dict[str, str]] = None):
        self.cwd = cwd
        self.env = env or os.environ.copy()
        self.env["LC_ALL"] = "C.UTF-8"
        self.env["LANG"] = "C.UTF-8"
        toolchain_sdk = PROJECT_ROOT / ".toolchains" / "android-sdk"
        sdk_path = str(toolchain_sdk) if toolchain_sdk.exists() else os.environ.get(
            "ANDROID_HOME", os.environ.get("ANDROID_SDK_ROOT", str(Path.home() / "Android" / "Sdk"))
        )
        self.env["ANDROID_HOME"] = sdk_path
        self.env["ANDROID_SDK_ROOT"] = sdk_path
        self.env["PATH"] = f"{os.path.expanduser('~/.local/bin')}:{sdk_path}/platform-tools:{self.env.get('PATH', '')}"

    def run(self, cmd: List[str] | str, timeout: int = 60, check: bool = False) -> Tuple[int, str, str]:
        try:
            p = subprocess.run(
                cmd,
                shell=isinstance(cmd, str),
                cwd=self.cwd,
                env=self.env,
                capture_output=True,
                text=True,
                timeout=timeout,
            )
            stdout = p.stdout.strip()
            stderr = p.stderr.strip()
            if check and p.returncode != 0:
                raise RuntimeError(f"命令失败，退出码 {p.returncode}")
            return p.returncode, stdout, stderr
        except subprocess.TimeoutExpired:
            return 124, "", f"命令执行超过 {timeout} 秒"
        except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as e:
            return 1, "", f"命令执行异常 {type(e).__name__}"


class AndroidCliBridge:
    """官方 Android CLI 工具与 ADB 交互封装"""
    def __init__(self, runner: CommandRunner, cli_path: str = DEFAULT_ANDROID_CLI):
        self.runner = runner
        self.cli_path = cli_path if os.path.exists(cli_path) else "android"

    def is_cli_available(self) -> bool:
        rc, _, _ = self.runner.run(f"{self.cli_path} --version", timeout=10)
        return rc == 0

    def is_device_connected(self) -> bool:
        """检查是否有 Android 设备或模拟器正常处于就绪状态"""
        rc, stdout, _ = self.runner.run("adb get-state", timeout=5)
        return rc == 0 and "device" in stdout.strip()

    def get_layout(self, no_idle: bool = True) -> List[Dict[str, Any]]:
        """调用 android layout --no-idle 获取当前屏幕 JSON 控件树"""
        flag = "--no-idle" if no_idle else ""
        rc, stdout, stderr = self.runner.run(f"{self.cli_path} layout {flag} --pretty", timeout=20)
        if rc == 0 and stdout:
            idx = stdout.find("[")
            if idx != -1:
                try:
                    return json.loads(stdout[idx:])
                except json.JSONDecodeError:
                    logging.getLogger(__name__).warning("Android CLI 返回的布局 JSON 无效")
        return []

    def capture_screen(self, output_path: Path) -> bool:
        """调用 android screen capture 截取当前界面"""
        output_path.parent.mkdir(parents=True, exist_ok=True)
        rc, _, _ = self.runner.run(f"{self.cli_path} screen capture -o '{output_path}'", timeout=15)
        if rc != 0:
            # 优雅降级至 adb 直接截图
            rc_adb, _, _ = self.runner.run(f"adb exec-out screencap -p > '{output_path}'", timeout=15)
            return rc_adb == 0
        return True

    def _nodes(self, item):
        if isinstance(item, list):
            for entry in item:
                yield from self._nodes(entry)
        elif isinstance(item, dict):
            yield item
            for child in item.get("children", []):
                yield from self._nodes(child)

    def find_nodes_by_text(self, nodes: List[Dict[str, Any]], pattern: str) -> List[Dict[str, Any]]:
        """递归搜索文本或内容说明，保留原始遍历顺序。"""
        text = pattern.lower()
        return [node for node in self._nodes(nodes) if any(
            node.get(key) and text in node[key].lower() for key in ("text", "content-desc")
        )]

    def find_nodes_by_class(self, nodes: List[Dict[str, Any]], class_name: str) -> List[Dict[str, Any]]:
        return [node for node in self._nodes(nodes) if node.get("class") == class_name]

    def get_node_center(self, node: Dict[str, Any]) -> Optional[Tuple[int, int]]:
        """提取节点中心坐标 (x, y)"""
        center_str = node.get("center")
        if center_str:
            m = re.match(r"\[(\d+),\s*(\d+)\]", center_str)
            if m:
                return int(m.group(1)), int(m.group(2))
        bounds_str = node.get("bounds")
        if bounds_str:
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds_str)
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                return (x1 + x2) // 2, (y1 + y2) // 2
        return None

    def tap(self, x: int, y: int) -> bool:
        rc, _, _ = self.runner.run(f"adb shell input tap {x} {y}")
        time.sleep(0.4)
        return rc == 0

    def input_text(self, text: str) -> bool:
        escaped = text.replace("'", "\\'").replace(" ", "%s").replace("&", "\\&").replace("!", "\\!")
        # 命令参数直接传递，用户文本不经宿主 Shell 二次求值。
        rc, _, _ = self.runner.run(["adb", "shell", "input", "text", escaped])
        time.sleep(0.4)
        return rc == 0

    def clear_and_input(self, x: int, y: int, text: str) -> bool:
        """点击输入框，彻底清除可能残留的文本（如已预置的 https://），再注入目标文本"""
        self.tap(x, y)
        self.runner.run("adb shell input keyevent 123")  # KEYCODE_MOVE_END
        self.runner.run("adb shell 'for i in $(seq 1 45); do input keyevent 67; done'")  # KEYCODE_DEL
        time.sleep(0.3)
        return self.input_text(text)

    def hide_keyboard(self) -> bool:
        """收起软键盘露出操作按钮"""
        rc, _, _ = self.runner.run("adb shell input keyevent 111")
        time.sleep(0.5)
        return rc == 0
