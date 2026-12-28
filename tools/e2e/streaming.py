"""在指定模拟器上使用独立 APK 运行 Android 流式仪表测试。"""

from __future__ import annotations

import json
import math
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from contextlib import contextmanager
from pathlib import Path

from tools.e2e.core import DEFAULT_APP_PACKAGE, AdbAndroidDriver, E2EDeviceError, EvidenceRecorder
from tools.e2e.core.project_paths import resolve_toolchains_root
from tools.kotlin_lex import mask_kotlin_non_code

STREAMING = "streaming_reply"
PACKAGE = DEFAULT_APP_PACKAGE + ".streamingacceptance"
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
SOURCE = Path("apps/android/app/src/androidTest/kotlin") / DEFAULT_APP_PACKAGE.replace(".", "/")
OUTPUTS = Path("apps/android/app/build/streaming-acceptance/outputs/apk")
APKS = (OUTPUTS / "full/debug/app-full-debug.apk", OUTPUTS / "androidTest/full/debug/app-full-debug-androidTest.apk")


def stream_tests(root: Path, method: str | None) -> list[str]:
    """从当前工作树提取两套验收的真实方法名，拒绝空筛选或无法识别的声明。"""
    tests = []
    source = root / SOURCE
    files = [source / "StreamingReplyInstrumentedTest.kt"]
    continuity = source / "ReplyContinuityInstrumentedTest.kt"
    if continuity.exists():
        files.append(continuity)
    for file in files:
        code = mask_kotlin_non_code(file.read_text(encoding="utf-8"))
        names = re.findall(r"@Test\s+fun\s+([a-zA-Z_]\w*)\s*\(\s*\)", code)
        if not names or len(names) != len(re.findall(r"@Test\b", code)):
            raise ValueError(f"请核对 {file.name} 的测试方法，无法确定完整验收清单")
        tests.extend(f"{DEFAULT_APP_PACKAGE}.{file.stem}#{name}" for name in names if method is None or name == method)
    if method is not None and len(tests) != 1:
        raise ValueError("--stream-test 必须对应一个已声明的流式测试方法")
    return tests


class StreamingDevice(AdbAndroidDriver):
    """模拟器限定操作。认证、清数据和自动选择设备都不参与此次验收。"""

    def _locate_adb(self) -> str:
        configured = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        self.sdk = self.repo_root / configured if configured else self.toolchains_root / "android-sdk"
        return str(self.sdk / "platform-tools/adb")

    def ready_user(self) -> str:
        if not re.fullmatch(r"emulator-[0-9]+", self.serial or ""):
            raise ValueError("请用 --device emulator-端口 明确指定专用模拟器")
        self.wait_for_device(timeout=90)
        if self._run(["shell", "getprop", "ro.kernel.qemu"]).stdout.strip() != "1":
            raise E2EDeviceError("目标不是 Android 模拟器")
        user = self._run(["shell", "am", "get-current-user"]).stdout.strip()
        if not re.fullmatch("[0-9]+", user) or not self._run(["shell", "pm", "path", "android"]).stdout.startswith("package:"):
            raise E2EDeviceError("模拟器前台用户或包管理服务尚未就绪")
        return user

    @contextmanager
    def exclusive_session(self):
        """共用工具链的工作树按模拟器编号排队，避免验收包被另一分支覆盖。"""
        if os.name != "posix":
            # 其他平台沿用专用模拟器约定。
            yield
            return
        import fcntl

        self.toolchains_root.mkdir(parents=True, exist_ok=True)
        with (self.toolchains_root / f"streaming-{self.serial}.lock").open("a") as handle:
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                # 仅在实际竞争时提示，标准输出保留单行结果。
                print(f"{self.serial} 正在验收，等待释放。", file=sys.stderr, flush=True)
                fcntl.flock(handle, fcntl.LOCK_EX)
                print(f"{self.serial} 已就绪，继续验收。", file=sys.stderr, flush=True)
            yield

    def install_pair(self, user: str) -> None:
        for apk in APKS:
            # 从较新的分支退回基线时，允许覆盖已核验的独立调试包并保留数据。
            result = self._run(["install", "--user", user, "-r", "-d", "-t", str(apk)], timeout=120, check=False)
            if result.returncode or "Success" not in result.stdout.splitlines():
                reason = re.search(r"\bINSTALL_[A-Z_]+\b", result.stdout + result.stderr)
                detail = reason[0] if reason else f"退出码 {result.returncode}"
                raise E2EDeviceError(f"未确认安装成功 {apk.name}，{detail}")

    def instrument(self, tests: list[str], user: str) -> str:
        selection = tests[0] if len(tests) == 1 else ",".join(dict.fromkeys(t.split("#")[0] for t in tests))
        args = ["shell", "am", "instrument", "-w", "-r", "--user", user, "-e", "class", selection, f"{PACKAGE}.test/{RUNNER}"]
        # 断连时 ADB 可能带回部分断言正文。只让退出码进入报告和终端。
        result = self._run(args, timeout=600, check=False)
        if result.returncode:
            raise E2EDeviceError(f"仪表测试命令退出码 {result.returncode}")
        return result.stdout

    def recording_command(self, *args: str) -> None:
        result = self._run(["emu", "screenrecord", *args])
        if result.stdout.strip() != "OK":
            raise E2EDeviceError(f"模拟器录屏命令未确认 {args[0]}")

    @contextmanager
    def recording(self, video: Path | None):
        """由模拟器直接写本机文件，停止失败时保留原始异常或中断。"""
        if video is None:
            yield
            return
        if not shutil.which("ffprobe"):
            raise RuntimeError("录屏需要 ffprobe 来核验视频")
        if "\n" in str(video) or "\r" in str(video):
            raise ValueError("录屏目录不能包含换行")
        self.recording_command("start", "--fps", "30", str(video))
        try:
            yield
        finally:
            active = sys.exception()
            try:
                self.recording_command("stop")
            except E2EDeviceError as error:
                if active is None:
                    raise
                active.add_note(f"录屏未正常结束 {error}")


def verify_recording(video: Path) -> None:
    probe = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v:0", "-count_packets",
         "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", str(video)],
        text=True, capture_output=True, timeout=30,
    )
    count = probe.stdout.strip()
    if probe.returncode or not count.isdecimal() or int(count) < 2:
        raise RuntimeError("本轮录屏缺失或没有连续视频数据")


def build_isolated(device: StreamingDevice, directory: Path) -> None:
    """让现有构建入口选择工具链并持有共享锁。"""
    command = [
        "bash", "tools/run-smart-test.sh", "gradle", "-I", "../../tools/ci/android-streaming-acceptance.init.gradle",
        "-Poai.streamingAcceptance=true", "-Poai.isolatedStreamingBuild=true",
        ":app:assembleFullDebug", ":app:assembleFullDebugAndroidTest",
    ]
    with (directory / "build.log").open("x", encoding="utf-8") as log:
        # 继承用户的工具目录配置，让构建入口统一选择共享锁。只透传锁状态。
        with subprocess.Popen(command, cwd=device.repo_root, stdout=log, stderr=subprocess.PIPE,
                              text=True, encoding="utf-8", errors="replace") as build:
            for line in build.stderr:
                log.write(line)
                log.flush()
                if line.startswith(("共享 Gradle 锁", "已获得共享 Gradle 锁")):
                    print(line, end="", file=sys.stderr, flush=True)
    if build.returncode:
        raise RuntimeError(f"隔离构建退出码 {build.returncode}，请查看本轮 build.log")


def verify_pair(device: StreamingDevice) -> None:
    """安装前一次核对两个 APK，防止测试包指向普通应用。"""
    analyzer = device.sdk / "cmdline-tools/latest/bin/apkanalyzer"
    env = os.environ.copy()
    if not env.get("JAVA_HOME"):
        # SDK 与 JDK 可以分别装在主仓库和关联工作树。
        pattern = "jdk-21-extract/*/bin/java"
        for java in sorted(resolve_toolchains_root(device.repo_root, pattern).glob(pattern)):
            if os.access(java, os.X_OK):
                env["JAVA_HOME"] = str(java.parents[1])
                break
    manifests = []
    for apk in APKS:
        result = subprocess.run(
            [analyzer, "manifest", "print", str(apk)], cwd=device.repo_root,
            capture_output=True, check=True, timeout=60, env=env,
        )
        manifests.append(ET.fromstring(result.stdout))
    app, suite = manifests
    if app.get("package") != PACKAGE or suite.get("package") != f"{PACKAGE}.test":
        raise ValueError("构建产物不是独立流式应用与对应测试包，已停止安装")
    android = "{http://schemas.android.com/apk/res/android}"
    if not all(item.find(f"application[@{android}debuggable='true']") is not None for item in manifests):
        raise ValueError("仅允许在专用模拟器覆盖独立调试包")
    runners = [(item.get(android + "name"), item.get(android + "targetPackage")) for item in suite.findall("instrumentation")]
    if runners != [(RUNNER, PACKAGE)]:
        raise ValueError("测试运行器或目标应用与独立流式安装身份不符")


def save_measurements(output: str, directory: Path) -> None:
    """只收录合成样本的公开计数和耗时，不保存原始日志、文字片段或设备信息。"""
    prefix = "INSTRUMENTATION_STATUS: stream=流式验收 "
    keys = (
        "round", "payloadCharacters", "networkChunks", "ttftObservedMs", "drainObservedMs",
        "frames", "overBudgetFrames", "frameP95Ms", "droppedMetricReports", "hapticCalls",
    )
    records = []
    for line in output.splitlines():
        if not line.startswith(prefix):
            continue
        values = json.loads(line.removeprefix(prefix))
        metrics = {k: values[k] for k in keys if isinstance(values.get(k), (float, int)) and math.isfinite(values[k])}
        if values.get("renderMode") in ("direct", "smooth"):
            metrics["renderMode"] = values["renderMode"]
        if metrics.keys() - {"round"}:
            records.append(metrics)
    if records:
        (directory / "measurements.json").write_text(json.dumps(records, indent=2) + "\n", encoding="utf-8")


def test_results(output: str):
    """跳过测试开始通知和单独上报的测量数据，保留每个结束状态。"""
    fields = {}
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            fields[key] = value
        if not line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            continue
        status = int(line.split(": ", 1)[1])
        name, method = fields.get("class"), fields.get("test")
        fields.clear()
        if status == 1 or (status == 0 and not name and not method):
            continue
        yield f"{name}#{method}", status


def verify_summary(output: str, expected: int) -> None:
    """结束码只表示运行器退出，汇总和逐项结果也必须相符。"""
    failures = ("INSTRUMENTATION_FAILED:", "INSTRUMENTATION_ABORTED:", "INSTRUMENTATION_RESULT: shortMsg=")
    if any(line.startswith(failures) for line in output.splitlines()) or not output.rstrip().endswith("INSTRUMENTATION_CODE: -1"):
        raise ValueError("仪表测试没有正常结束")
    summary = output.partition("INSTRUMENTATION_RESULT: stream=")[2]
    if "FAILURES!!!" in summary or re.search(r"Failures:\s*[1-9]", summary):
        raise ValueError("仪表测试最终汇总包含失败")
    counts = re.findall(r"(?:OK \(|Tests run:\s*)(\d+)", summary)
    if any(int(count) != expected for count in counts):
        raise ValueError("仪表测试汇总数与计划不符")


def status_description(codes: list[int]) -> str:
    if not codes:
        return "缺失"
    if len(codes) > 1:
        return "重复"
    return {-1: "错误", -2: "断言失败", -3: "已忽略", -4: "前提不满足，已跳过"}.get(codes[0], "未知状态")


def check_execution(output: str, tests: list[str], evidence: EvidenceRecorder) -> None:
    """只按计划内的方法名记录结果，避免把设备日志或异常正文写进报告。"""
    statuses = {case: [] for case in tests}
    for case, code in test_results(output):
        if case not in statuses:
            raise ValueError("仪表测试返回了计划外的结果")
        statuses[case].append(code)
    errors = []
    for case, codes in statuses.items():
        name, method = case.split("#")
        detail = name if codes == [0] else f"{name} {status_description(codes)}"
        evidence.record_assertion(method, passed=codes == [0], detail=detail)
        if codes != [0]:
            errors.append(f"{method} {status_description(codes)}")
    if errors:
        raise ValueError(f"流式验收未通过，{', '.join(errors)}")
    verify_summary(output, len(tests))


def run_streaming(args, root: Path, directory: Path, evidence: EvidenceRecorder) -> None:
    """入口只接受专用模拟器和本机合成数据。"""
    tests = stream_tests(root, args.stream_test)
    device = StreamingDevice(serial=args.device, repo_root=root)
    user = device.ready_user()
    directory.mkdir(parents=True, exist_ok=False)
    build_isolated(device, directory)
    verify_pair(device)
    video = directory / "screen.webm" if args.record else None
    with device.exclusive_session():
        # 排队期间前台用户可能变化，安装前重新确认。
        if device.ready_user() != user:
            raise E2EDeviceError("构建或等待期间模拟器前台用户已切换")
        device.install_pair(user)
        with device.recording(video):
            output = device.instrument(tests, user)
            save_measurements(output, directory)
            check_execution(output, tests, evidence)
    if video:
        verify_recording(video)
