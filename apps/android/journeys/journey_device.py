"""运行设备命令，并将布局与证据固定在同一个 Android 设备上。"""

import json
import os
import shlex
import shutil
import subprocess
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
        if not requested and len(online) > 1:
            raise DeviceUnavailableError("检测到多台在线设备，请使用 ANDROID_SERIAL 指定测试设备")
        self.serial = self.env["ANDROID_SERIAL"] = requested or online[0]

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

    def tap(self, point, commands):
        x, y = point
        self.run("adb", "shell", "input", "tap", str(x), str(y), commands=commands)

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
