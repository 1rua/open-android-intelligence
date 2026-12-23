"""从 E2E 命令入口验证独立流式测试，只替换 SDK 和构建进程。"""

import json
import os

import pytest

from tools.e2e import run

PACKAGE = "com.openandroidintelligence.mobile"
DEVICE = "emulator-5554"
TEST_CLASS = f"{PACKAGE}.StreamingReplyInstrumentedTest"


def executable(path, script):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("#!/usr/bin/env python3\n" + script, encoding="utf-8")
    path.chmod(0o755)


@pytest.fixture
def project(tmp_path, monkeypatch):
    monkeypatch.setattr(run, "resolve_repo_root", lambda: tmp_path)
    sdk = tmp_path / ".toolchains/android-sdk"
    monkeypatch.setenv("ANDROID_HOME", str(sdk))
    monkeypatch.setenv("OAI_TOOLCHAINS_ROOT", str(tmp_path / ".toolchains"))
    monkeypatch.delenv("ANDROID_SDK_ROOT", raising=False)
    source = tmp_path / "apps/android/app/src/androidTest/kotlin" / PACKAGE.replace(".", "/")
    source.mkdir(parents=True)
    (source / "StreamingReplyInstrumentedTest.kt").write_text(
        "// @Test fun obsolete() {}\n@Test\nfun shortReply() {}\n@Test fun longReply() {}\n", encoding="utf-8",
    )
    wrapper = tmp_path / "tools/run-smart-test.sh"
    wrapper.parent.mkdir()
    wrapper.write_text(
        'echo "$@" > build-args\n'
        'base=apps/android/app/build/streaming-acceptance/outputs/apk\n'
        'mkdir -p "$base"/{full/debug,androidTest/full/debug}\n'
        'echo app > "$base/full/debug/app-full-debug.apk"\n'
        'echo suite > "$base/androidTest/full/debug/app-full-debug-androidTest.apk"\n',
        encoding="utf-8",
    )
    executable(sdk / "cmdline-tools/latest/bin/apkanalyzer", MANIFEST)
    executable(sdk / "platform-tools/adb", ADB)
    return tmp_path


MANIFEST = """
import sys, os
assert sys.argv[1:3] == ["manifest", "print"]
package = "com.openandroidintelligence.mobile.streamingacceptance"
debug = os.getenv("DEBUGGABLE", "true")
if "androidTest" in sys.argv[-1]:
    target = os.getenv("TARGET", package)
    print(f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}.test">
        <instrumentation android:name="androidx.test.runner.AndroidJUnitRunner" android:targetPackage="{target}"/>
        <application android:debuggable="{debug}"/>
    </manifest>''')
else:
    print(f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{os.getenv('APP', package)}">
        <application android:debuggable="{debug}"/>
    </manifest>''')
"""

ADB = """
import os, sys
args = sys.argv[1:]
if args == ["devices"]:
    print("emulator-5554 device\\nphysical device")
    sys.exit(0)
assert args[:2] == ["-s", "emulator-5554"], args
command = " ".join(args[2:])
if os.getenv("CHECK_DEVICE_LOCK") and command.startswith(("install ", "shell am instrument ", "emu screenrecord ")):
    import fcntl
    with open(os.environ["CHECK_DEVICE_LOCK"], "a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            pass
        else:
            sys.exit(30)
with open("calls", "a") as log:
    print(command, file=log)
if command.startswith("shell getprop ro."):
    print(os.getenv("QEMU", "1"))
elif command.startswith("shell getprop sys.boot_completed"):
    print("1")
elif command == "shell am get-current-user":
    print("0")
elif command.startswith("shell pm path android"):
    print("package:/system/framework/framework-res.apk")
elif command.startswith("install "):
    if os.getenv("INSTALL_ERROR"):
        print("Failure [INSTALL_FAILED_VERSION_DOWNGRADE: private-message]", file=sys.stderr)
        sys.exit(1)
    print("Success")
elif command.startswith("shell am instrument "):
    print(open("events").read())
    sys.exit(int(os.getenv("INSTRUMENT_EXIT", "0")))
elif command.startswith("emu screenrecord "):
    if command.startswith("emu screenrecord start") and os.getenv("VIDEO"):
        with open(args[-1], "w") as file:
            file.write("video")
    print("OK")
else:
    sys.exit(11)
"""


def event(name, status=0, cls=TEST_CLASS):
    return (f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={name}\n"
            f"INSTRUMENTATION_STATUS_CODE: {status}\n")


def invoke(project, *options):
    return run.main(["--scenario", "streaming_reply", "--device", DEVICE, "--report-dir", "results", *options])


def test_isolated_streaming_runs_every_current_method(project, capsys):
    extra = next(project.rglob("StreamingReplyInstrumentedTest.kt")).with_name("ReplyContinuityInstrumentedTest.kt")
    extra.write_text("@Test fun delayedArchive() {}", encoding="utf-8")
    trace = event("shortReply", 1) + event("shortReply") + event("longReply")
    trace += event("delayedArchive", cls=f"{PACKAGE}.ReplyContinuityInstrumentedTest")
    (project / "events").write_text(trace + "INSTRUMENTATION_CODE: -1\n", encoding="utf-8")
    assert invoke(project) == 0
    summary = capsys.readouterr().out.splitlines()
    assert len(summary) == 1 and summary[0].startswith("PASS | scenario=streaming_reply")
    command = (project / "build-args").read_text()
    assert "-Poai.streamingAcceptance=true" in command and "android-streaming-acceptance.init.gradle" in command
    assert ":app:assembleFullDebug" in command and ":app:assembleFullDebugAndroidTest" in command
    calls = (project / "calls").read_text()
    assert calls.count("install ") == 2 and "instrument -w -r" in calls
    assert "screenrecord" not in calls and "clear " not in calls
    report = json.loads(next((project / "results").rglob("report.json")).read_text())
    assert {s["name"] for s in report["steps"]} >= {"shortReply", "longReply", "delayedArchive"}


@pytest.mark.parametrize(("name", "value"), [
    ("APP", PACKAGE),
    ("TARGET", PACKAGE),
    ("DEBUGGABLE", "false"),
    ("QEMU", "0"),
])
def test_wrong_target_stops_before_first_install(project, monkeypatch, name, value):
    monkeypatch.setenv(name, value)
    assert invoke(project) == 1
    calls = (project / "calls").read_text()
    assert "install " not in calls and "instrument" not in calls and "screenrecord" not in calls


@pytest.mark.parametrize("serial", [None, "phone", "192.0.2.1:5555"])
def test_streaming_never_auto_selects_a_device(project, serial):
    args = ["--scenario", "streaming_reply"]
    assert run.main(args + (["--device", serial] if serial else [])) == 1
    assert not (project / "calls").exists()
    assert not (project / "build-args").exists()


@pytest.mark.parametrize("events", [
    "OK (0 tests)\n",
    event("shortReply") + "OK (2 tests)\n",
    event("shortReply") + event("longReply", -3),
    event("shortReply") + event("longReply", -4),
    event("shortReply") + event("longReply", -2),
    event("shortReply") + event("shortReply") + event("longReply"),
    event("shortReply") + event("longReply", cls="example.Unrelated"),
])
def test_incomplete_or_unsuccessful_results_fail_even_with_zero_exit(project, events, capsys):
    (project / "events").write_text(events + "INSTRUMENTATION_CODE: -1\n")
    assert invoke(project) == 1
    assert capsys.readouterr().out.startswith("FAIL | scenario=streaming_reply")


def test_method_filter_requires_real_success_and_distinct_reports(project):
    (project / "events").write_text(event("longReply") + "INSTRUMENTATION_CODE: -1\n")
    assert invoke(project, "--stream-test", "longReply") == 0
    assert TEST_CLASS + "#longReply" in (project / "calls").read_text()
    (project / "events").write_text(event("longReply"))
    assert invoke(project, "--stream-test", "longReply") == 1
    assert len(list((project / "results").rglob("report.json"))) == 2
    assert invoke(project, "--stream-test", "nonexistent") == 1
    assert (project / "calls").read_text().count("instrument -w") == 2


@pytest.mark.parametrize(("video", "status", "passed"), [(True, 0, True), (False, 0, False), (True, -2, False)])
def test_recording_is_opt_in_and_stops_even_when_test_fails(project, monkeypatch, video, status, passed):
    executable(project / "bin/ffprobe", "import sys, pathlib\nassert pathlib.Path(sys.argv[-1]).is_file()\nprint(30)")
    monkeypatch.setenv("PATH", f"{project / 'bin'}{os.pathsep}{os.environ['PATH']}")
    if video:
        monkeypatch.setenv("VIDEO", "yes")
    (project / "events").write_text(event("longReply", status) + "INSTRUMENTATION_CODE: -1\n")
    assert (invoke(project, "--stream-test", "longReply", "--record") == 0) == passed
    calls = (project / "calls").read_text()
    assert calls.index("screenrecord start") < calls.index("instrument -w") < calls.index("screenrecord stop")
    assert len(list((project / "results").rglob("*.webm"))) == int(video)


def test_report_identifies_all_failures_without_copying_raw_test_output(project):
    events = "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: private-message\n"
    events += event("shortReply", -2) + event("longReply", -4) + "INSTRUMENTATION_CODE: -1\n"
    (project / "events").write_text(events)
    assert invoke(project) == 1
    report = next((project / "results").rglob("report.json")).read_text()
    assert "private-message" not in report
    failed = {step["name"] for step in json.loads(report)["steps"] if step["status"] == "FAIL"}
    assert {"shortReply", "longReply"} <= failed


def test_measurements_keep_timing_and_feedback_but_exclude_fixture_text(project):
    events = (
        'INSTRUMENTATION_STATUS: stream=流式验收 {"hapticCalls":8,"firstPrefixMarker":"private-text"}\n'
        'INSTRUMENTATION_STATUS_CODE: 0\n'
        'INSTRUMENTATION_STATUS: stream=流式验收 {"drainObservedMs":128.5,"renderMode":"smooth","frames":96}\n'
        'INSTRUMENTATION_STATUS_CODE: 0\n'
    )
    (project / "events").write_text(events + event("shortReply") + event("longReply") + "INSTRUMENTATION_CODE: -1\n")
    assert invoke(project) == 0
    data = next((project / "results").rglob("measurements.json")).read_text()
    assert json.loads(data) == [{"hapticCalls": 8}, {"drainObservedMs": 128.5, "renderMode": "smooth", "frames": 96}]
    assert "private-text" not in data


def test_crashed_runner_cannot_pass_with_completed_test_events(project):
    events = event("shortReply") + event("longReply") + "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n"
    (project / "events").write_text(events + "INSTRUMENTATION_CODE: -1\n")
    assert invoke(project) == 1


def test_command_failure_does_not_disclose_raw_output(project, monkeypatch, capsys):
    (project / "events").write_text("INSTRUMENTATION_STATUS: stack=private-message\n")
    monkeypatch.setenv("INSTRUMENT_EXIT", "1")
    assert invoke(project, "--verbose") == 1
    streams = capsys.readouterr()
    assert "private-message" not in streams.out + streams.err
    for report in (project / "results").rglob("report.*"):
        assert "private-message" not in report.read_text()


@pytest.mark.parametrize("summary", ["FAILURES!!!", "Tests run: 1,  Failures: 1", "OK (0 tests)"])
def test_final_summary_cannot_contradict_test_events(project, summary):
    (project / "events").write_text(
        event("shortReply") + f"INSTRUMENTATION_RESULT: stream=\n{summary}\nINSTRUMENTATION_CODE: -1\n",
    )
    assert invoke(project, "--stream-test", "shortReply") == 1


def test_gradle_lock_messages_are_visible_without_dumping_build_logs(project, capsys):
    wrapper = project / "tools/run-smart-test.sh"
    wrapper.write_text("echo '共享 Gradle 锁正被占用，等待释放。' >&2\necho private-args\n" + wrapper.read_text())
    (project / "events").write_text(event("shortReply") + "INSTRUMENTATION_CODE: -1\n")
    assert invoke(project, "--stream-test", "shortReply") == 0
    streams = capsys.readouterr()
    assert "等待释放" in streams.err and "private-args" not in streams.out + streams.err


@pytest.mark.parametrize("status", [0, -2])
def test_device_lock_spans_install_recording_and_test_and_releases_on_exit(project, monkeypatch, status):
    fcntl = pytest.importorskip("fcntl")
    lock = project / ".toolchains" / f"streaming-{DEVICE}.lock"
    monkeypatch.setenv("CHECK_DEVICE_LOCK", str(lock))
    executable(project / "bin/ffprobe", "print(30)")
    monkeypatch.setenv("PATH", f"{project / 'bin'}{os.pathsep}{os.environ['PATH']}")
    monkeypatch.setenv("VIDEO", "yes")
    (project / "events").write_text(event("longReply", status) + "INSTRUMENTATION_CODE: -1\n")
    assert invoke(project, "--stream-test", "longReply", "--record") == (0 if status == 0 else 1)
    calls = (project / "calls").read_text()
    assert calls.count("install ") == 2 and "instrument -w" in calls and "screenrecord stop" in calls
    with lock.open("a") as handle:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)


def test_busy_emulator_waits_before_install_then_resumes(project):
    import select
    from concurrent.futures import ThreadPoolExecutor
    from contextlib import redirect_stderr

    fcntl = pytest.importorskip("fcntl")
    (project / "events").write_text(event("shortReply") + "INSTRUMENTATION_CODE: -1\n")
    reader, writer = os.pipe()
    # 先持锁，收到等待提示后才放行，避免依赖构建耗时。
    with (
        os.fdopen(reader) as messages, os.fdopen(writer, "w") as sink,
        redirect_stderr(sink), ThreadPoolExecutor() as pool,
    ):
        with (project / ".toolchains" / f"streaming-{DEVICE}.lock").open("a") as holder:
            fcntl.flock(holder, fcntl.LOCK_EX)
            result = pool.submit(invoke, project, "--stream-test", "shortReply")
            assert select.select([messages], [], [], 10)[0]
            assert "等待释放" in messages.readline()
            assert "install " not in (project / "calls").read_text()
        assert result.result(timeout=10) == 0
        assert select.select([messages], [], [], 1)[0]
        assert "继续验收" in messages.readline()
        assert (project / "calls").read_text().count("install ") == 2


def test_switching_to_older_branch_replaces_only_isolated_apps_without_clearing(project):
    (project / "events").write_text(event("shortReply") + "INSTRUMENTATION_CODE: -1\n")
    assert invoke(project, "--stream-test", "shortReply") == 0
    calls = (project / "calls").read_text().splitlines()
    installs = [line.split() for line in calls if line.startswith("install ")]
    assert len(installs) == 2
    for command in installs:
        assert {"-r", "-d", "-t"} <= set(command)
        assert "streaming-acceptance" in command[-1]
    assert not any("uninstall" in command or " clear " in command for command in calls)


def test_install_error_retains_reason_without_raw_output(project, monkeypatch, capsys):
    monkeypatch.setenv("INSTALL_ERROR", "1")
    assert invoke(project) == 1
    summary = capsys.readouterr().out
    assert "INSTALL_FAILED_VERSION_DOWNGRADE" in summary and "private-message" not in summary
    assert "instrument -w" not in (project / "calls").read_text()
