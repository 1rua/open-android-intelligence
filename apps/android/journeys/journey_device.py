"""运行设备命令，并将布局与证据固定在同一个 Android 设备上。"""

import json
import os
import re
import shlex
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path


class CommandError(RuntimeError):
    """外部命令失败，或命令未返回可用证据。"""


class DeviceUnavailableError(RuntimeError):
    """无法选定在线 Android 设备。"""


class AndroidDevice:
    def __init__(self, project_root):
        env = os.environ.copy()
        toolchains = Path(env.get("OAI_TOOLCHAINS_ROOT") or project_root / ".toolchains")
        sdk = Path(env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT") or toolchains / "android-sdk")
        local_bin = Path.home() / ".local/bin"
        self.cli = env.get("ANDROID_CLI_BIN") or shutil.which("android") or str(local_bin / "android")
        paths = [Path(self.cli).parent, local_bin, sdk / "platform-tools", sdk / "cmdline-tools/latest/bin"]
        if env.get("JAVA_HOME"):
            paths.insert(0, Path(env["JAVA_HOME"]) / "bin")
        env.update(
            LC_ALL="C.UTF-8",
            LANG="C.UTF-8",
            ANDROID_HOME=str(sdk),
            ANDROID_SDK_ROOT=env.get("ANDROID_SDK_ROOT") or str(sdk),
            PATH=os.pathsep.join([*(str(path) for path in paths if path != Path(".")), env.get("PATH", "")]),
        )
        self.env = env
        self.serial = None

    def run(self, *args, commands, timeout=30):
        # 只记录实际尝试的命令，并检查每条命令的退出状态。
        command = shlex.join(args)
        commands.append(command)
        try:
            result = subprocess.run(args, env=self.env, capture_output=True, timeout=timeout, check=False)
        except subprocess.TimeoutExpired as error:
            raise CommandError(f"命令超时（{timeout} 秒）：{command}") from error
        except OSError as error:
            raise CommandError(f"无法启动命令：{command}（{error}）") from error
        if result.returncode != 0:
            detail = (result.stderr or result.stdout).decode("utf-8", errors="replace").strip()
            raise CommandError(f"命令退出码 {result.returncode}：{command}（{detail or '无输出'}）")
        return result.stdout

    def select_device(self, commands):
        output = self.run("adb", "devices", commands=commands, timeout=10)
        rows = (line.split() for line in output.decode("utf-8", errors="replace").splitlines())
        online = [row[0] for row in rows if len(row) >= 2 and row[1] == "device"]
        requested = self.env.get("ANDROID_SERIAL")
        if requested and requested not in online:
            raise DeviceUnavailableError(f"指定设备 {requested} 不在线")
        if not online:
            raise DeviceUnavailableError("未发现在线 Android 设备或模拟器")
        if not requested and len(online) != 1:
            # 有多个候选时需要调用方明确选择测试设备。
            raise DeviceUnavailableError("请使用 ANDROID_SERIAL 明确指定在线测试设备")
        self.serial = requested or online[0]
        self.env["ANDROID_SERIAL"] = self.serial

    def reset_app(self, target, commands):
        package = target["applicationId"]
        activity = target["mainActivity"]
        self.run("adb", "shell", "am", "force-stop", package, commands=commands)
        output = self.run("adb", "shell", "am", "start", "-W", "-n", f"{package}/{activity}", commands=commands)
        # 等待活动启动时还要核对系统返回的状态。
        detail = output.decode("utf-8", errors="replace").strip()
        if "Status: ok" not in detail.splitlines():
            raise CommandError(f"待测应用启动未获确认（{detail or '无输出'}）")

    def layout(self, commands):
        output = self.run(self.cli, "layout", "--pretty", f"--device={self.serial}", commands=commands)
        try:
            layout = json.loads(output)
        except (json.JSONDecodeError, UnicodeDecodeError) as error:
            raise CommandError(f"设备布局不是有效的 JSON：{error}") from error
        if not isinstance(layout, (list, dict)):
            raise CommandError("设备布局没有可读取的节点树")
        return layout

    def layout_attributes(self, commands):
        # 紧凑的 Android CLI 输出省略控件类型及启用状态，按需读取完整属性。
        output = self.run("adb", "exec-out", "uiautomator", "dump", "/dev/tty", commands=commands)
        start, end = output.find(b"<hierarchy"), output.rfind(b"</hierarchy>")
        if start < 0 or end <= start:
            raise CommandError("设备未返回可读取的布局 XML")
        try:
            tree = ET.fromstring(output[start : end + len(b"</hierarchy>")])
        except ET.ParseError as error:
            raise CommandError(f"设备布局 XML 解析失败：{error}") from error
        return [node.attrib for node in tree.iter("node")]

    def tap(self, point, commands):
        x, y = point
        self.run("adb", "shell", "input", "tap", str(x), str(y), commands=commands)

    def keyevent(self, *keys, commands):
        self.run("adb", "shell", "input", "keyevent", *keys, commands=commands)

    def tap_repeatedly(self, point, count, commands):
        # 同一个设备 Shell 内连点，避免每次点击重新建立 ADB 连接。
        x, y = point
        self.run("adb", "shell", " && ".join([f"input tap {x} {y}"] * count), commands=commands)

    def crash_log(self, commands):
        return self.run("adb", "logcat", "-b", "crash", "-d", commands=commands).decode("utf-8", errors="replace")

    def has_local_transport(self, commands):
        if re.fullmatch(r"emulator-[0-9]+", self.serial):
            return True
        return self.run("adb", "get-devpath", commands=commands).strip().startswith(b"usb:")

    def setting(self, key, commands):
        return self.run("adb", "shell", "settings", "get", "global", key, commands=commands, timeout=5).strip()

    def mobile_data_key(self, commands):
        config = self.run("adb", "shell", "getprop", "persist.radio.multisim.config", commands=commands).strip()
        if config in {b"dsds", b"dsda", b"tsts"}:
            # svc data 操作默认数据订阅，多 SIM 的开关按订阅保存。
            subscription = self.setting("multi_sim_data_call", commands)
            if not subscription.isdigit():
                raise DeviceUnavailableError("无法识别默认移动数据订阅")
            return f"mobile_data{subscription.decode()}"
        return "mobile_data"

    def set_radio(self, radio, key, state, commands):
        operation = "enable" if state == b"1" else "disable"
        self.run("adb", "shell", "svc", radio, operation, commands=commands)
        # 无线开关可能异步落盘，等待可读取的设置达到预期。
        deadline = time.monotonic() + 5
        while self.setting(key, commands) != state:
            if time.monotonic() >= deadline:
                raise CommandError(f"{radio} 开关状态未变为 {state.decode()}")
            time.sleep(0.2)

    def wait_until_offline(self, commands):
        deadline = time.monotonic() + 5
        while True:
            output = self.run("adb", "shell", "dumpsys", "connectivity", commands=commands, timeout=5)
            states = [
                line.strip() for line in output.splitlines() if line.strip().startswith(b"Active default network:")
            ]
            if states == [b"Active default network: none"]:
                return
            if not states or time.monotonic() >= deadline:
                raise CommandError("系统未确认默认网络已断开")
            time.sleep(0.2)

    def type_text(self, text, commands):
        # ADB 会把参数传给设备 Shell，保留 Android input 对空格的编码。
        encoded = shlex.quote(text.replace(" ", "%s"))
        self.run("adb", "shell", "input", "text", encoded, commands=commands)

    def screenshot(self, commands):
        output = self.run("adb", "exec-out", "screencap", "-p", commands=commands)
        if not output.startswith(b"\x89PNG\r\n\x1a\n"):
            raise CommandError("设备截图未返回 PNG 内容")
        return output

    def logcat(self, commands):
        return self.run("adb", "logcat", "-d", "-t", "100", commands=commands)
