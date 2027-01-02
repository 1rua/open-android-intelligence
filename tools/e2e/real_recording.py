"""真实助手可能需要几分钟才能返回。长时间等待仍保留原请求和每一段录屏。"""

import hashlib
import re
import sys
import time
from contextlib import ExitStack, contextmanager
from pathlib import Path
from subprocess import TimeoutExpired

from tools.e2e.core import DEFAULT_APK_REL_PATH, E2EDeviceError, prune_layout_xml
from tools.e2e.core.device_apps import DEFAULT_APP_PACKAGE
from tools.e2e.streaming import StreamingDevice, verify_recording


class RealRecordingDevice(StreamingDevice):
    _rotate = None

    @contextmanager
    def acceptance_reverse_tcp(self, port):
        """场景结束后移除本次转发，并保留先发生的失败或中断。"""
        self.reverse_tcp(port, port)
        try:
            yield
        finally:
            failure = sys.exception()
            try:
                self.remove_reverse_tcp(port)
            except E2EDeviceError:
                diagnostic = "无法移除验收使用的 ADB 反向转发"
                if failure is None:
                    raise E2EDeviceError(diagnostic) from None
                failure.add_note(diagnostic)

    def foreground_process(self):
        # 只采信单个进程号或明确没有进程的返回。其他输出无法确定原进程是否退出。
        result = self._run(["shell", "pidof", DEFAULT_APP_PACKAGE], check=False)
        pid = result.stdout.strip()
        if result.returncode == 1 and not pid and not result.stderr.strip():
            return ""
        if result.returncode or not pid.isdecimal():
            raise AssertionError("设备通信失败，无法核对应用进程")
        return pid

    @contextmanager
    def require_same_process(self):
        pid = self.foreground_process()
        if not pid.isdecimal():
            raise AssertionError("未确认当前应用进程，已停止验收")
        try:
            yield
        except (AssertionError, E2EDeviceError, TimeoutError, TimeoutExpired) as failure:
            self._check_original_process(pid, failure)
            raise
        else:
            self._check_original_process(pid)

    def _check_original_process(self, pid, failure=None):
        diagnostic = "设备通信失败，无法核对应用进程"
        try:
            if self.foreground_process() == pid:
                return
            diagnostic = "设备通信失败，无法核对应用退出原因"
            summary = self.exit_summary(pid)
        except (AssertionError, E2EDeviceError, TimeoutError, TimeoutExpired):
            # 查询失败时保留已知故障，仅补充固定的诊断文字。
            if failure is None:
                raise AssertionError(diagnostic) from None
            failure.add_note(diagnostic)
        else:
            raise AssertionError(summary) from failure

    def exit_summary(self, pid):
        # 只按本次进程号读取系统原因码，不带出日志、用户消息和系统描述。
        result = self._run(["shell", "dumpsys", "activity", "exit-info", DEFAULT_APP_PACKAGE], check=False)
        if result.returncode:
            raise E2EDeviceError("设备通信失败，无法核对应用退出原因")
        rows = re.split(r"\bpid=(\d+)\b", result.stdout)
        for owner, row in zip(rows[1::2], rows[2::2]):
            if owner != pid:
                continue
            reason = re.search(r"\breason=(\d+)\b", row)
            if reason:
                code = reason.group(1)
                cause = {"4": "应用崩溃", "5": "原生崩溃", "6": "应用无响应"}.get(code, "进程退出")
                return f"验收时{cause}，系统原因码 {code}，未再次发送"
            break
        return "验收期间应用进程已退出或被替换，未再次发送"

    def rotate_recording(self):
        if self._rotate:
            self._rotate()

    @contextmanager
    def recording(self, video: Path | None):
        if video is None:
            yield
            return
        parts = []
        record = super().recording
        with ExitStack() as active:
            deadline = None

            def advance():
                nonlocal deadline
                if deadline is not None and time.monotonic() < deadline:
                    return
                # 模拟器录屏最多 180 秒。留出切换应用、锁屏和采样时间，续录不触碰会话。
                active.close()
                part = video.with_name(f"{video.stem}-part-{len(parts) + 1}.webm") if parts else video
                active.enter_context(record(part))
                parts.append(part)
                deadline = time.monotonic() + 120

            advance()
            self._rotate = advance
            try:
                yield
            finally:
                self._rotate = None
        for part in parts:
            verify_recording(part)


class RealDevice(RealRecordingDevice):
    """同一场景复用界面采集连接，保持语义定位和连续两次稳定才操作。"""

    def verify_package(self):
        from tools.e2e.core.device_apps import DEFAULT_APP_PACKAGE

        apk = self.repo_root / DEFAULT_APK_REL_PATH
        digest = hashlib.sha256(apk.read_bytes()).hexdigest()
        installed = self._run(["shell", "pm", "path", DEFAULT_APP_PACKAGE]).stdout.splitlines()
        path = next(row.removeprefix("package:") for row in installed if row.endswith("/base.apk"))
        actual = self._run(["shell", "sha256sum", path]).stdout.split()[0]
        if digest != actual:
            raise AssertionError("设备上安装的应用与本工作树构建的 APK 不一致")
        return actual

    def is_stopped(self):
        from tools.e2e.core.device_apps import DEFAULT_APP_PACKAGE

        result = self._run(["shell", "dumpsys", "activity", "activities", DEFAULT_APP_PACKAGE])
        return "state=STOPPED" in result.stdout or "mState=STOPPED" in result.stdout

    def connect_ui(self):
        import uiautomator2

        self.ui = uiautomator2.connect(self.serial)
        if not self.ui.info["screenOn"]:
            self.ui.screen_on()
            self._run(["shell", "wm", "dismiss-keyguard"])

    def dump_semantics(self):
        self.rotate_recording()
        return prune_layout_xml(self.ui.dump_hierarchy(root_in_active=True))


class CodexCommandDevice(RealDevice):
    def capture_screenshot_bytes(self):
        # 命令目录可能同时显示其他技能。保留语义断言和计数，跳过屏幕图像。
        return b""
