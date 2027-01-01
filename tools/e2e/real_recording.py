"""真实助手可能需要几分钟才能返回。长时间等待仍保留原请求和每一段录屏。"""

import re
import time
from contextlib import ExitStack, contextmanager
from pathlib import Path

from tools.e2e.core.device_apps import DEFAULT_APP_PACKAGE
from tools.e2e.streaming import StreamingDevice, verify_recording


class RealRecordingDevice(StreamingDevice):
    _rotate = None

    def foreground_process(self):
        # 应用退出时 pidof 会返回非零。须继续读取退出原因，不能让命令错误覆盖原来的界面故障。
        result = self._run(["shell", "pidof", DEFAULT_APP_PACKAGE], check=False)
        if result.returncode and (result.returncode != 1 or result.stderr.strip() or result.stdout.strip()):
            raise AssertionError("设备通信失败，无法核对应用进程")
        return result.stdout.strip()

    @contextmanager
    def require_same_process(self):
        pid = self.foreground_process()
        if not pid.isdecimal():
            raise AssertionError("未确认当前应用进程，已停止验收")
        try:
            yield
        except AssertionError as failure:
            if self.foreground_process() != pid:
                raise AssertionError(self.exit_summary(pid)) from failure
            raise
        if self.foreground_process() != pid:
            raise AssertionError(self.exit_summary(pid))

    def exit_summary(self, pid):
        # 只按本次进程号读取系统原因码，不带出日志、用户消息和系统描述。
        result = self._run(["shell", "dumpsys", "activity", "exit-info", DEFAULT_APP_PACKAGE], check=False)
        if result.returncode:
            return "设备通信失败，无法核对应用退出原因"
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
