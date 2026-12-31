"""真实助手可能需要几分钟才能返回。长时间等待仍保留原请求和每一段录屏。"""

import time
from contextlib import ExitStack, contextmanager
from pathlib import Path

from tools.e2e.streaming import StreamingDevice, verify_recording


class RealRecordingDevice(StreamingDevice):
    _rotate = None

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
