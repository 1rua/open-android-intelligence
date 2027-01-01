"""从 CI 命令入口核对 Android UI 检查是否真正执行。"""

import subprocess
import sys

from ci_planning_test_support import REPO_ROOT


def test_ui_report_requires_a_real_execution(tmp_path):
    command = [sys.executable, "tools/ci/android_ui_checks.py", "report", str(tmp_path), "example.PageTest"]
    result = subprocess.run(command, cwd=REPO_ROOT, capture_output=True, text=True)
    assert result.returncode != 0
    assert "没有找到测试 XML" in result.stderr


def test_ui_report_rejects_skipped_or_unrelated_execution(tmp_path):
    command = [sys.executable, "tools/ci/android_ui_checks.py", "report", str(tmp_path), "example.PageTest"]
    report = tmp_path / "TEST-device.xml"
    for classname, status, success in [
        ("example.PageTest", "", True),
        ("example.OtherTest", "", False),
        ("example.PageTest", "<skipped/>", False),
        ("example.PageTest", "<failure/>", False),
    ]:
        report.write_text(
            f'<testsuite><testcase classname="{classname}" name="toggle">{status}</testcase></testsuite>',
            encoding="utf-8",
        )
        result = subprocess.run(command, cwd=REPO_ROOT, capture_output=True, text=True)
        assert (result.returncode == 0) == success, result


def test_ui_checks_are_required_for_android_prs():
    import yaml

    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8"))["jobs"]
    for name in ("android-ui", "android-accessibility"):
        assert name in jobs["gate"]["needs"]
        assert jobs[name]["if"] == jobs["android-preflight"]["if"]
    checks = str(jobs["android-ui"]["steps"])
    assert "android_ui_checks.py baseline" in checks
    assert "MaterialTokenGuardTest" in checks
    assert "ConversationScreenshotTest" in checks
    assert "AssistantScreenshotTest" in checks
    assert "AppScreenshotTest" in checks
    assert "-Poai.composeChecks=true" in checks
    assert "oai.recordScreenshots" not in checks
    device = str(jobs["android-accessibility"]["steps"])
    assert "connectedFullDebugAndroidTest" in device
    assert "AccessibilityGateInstrumentedTest" in device
    # 只有专用模拟器的无障碍检查明确启用系统面板恢复，普通设备保持原行为。
    runners = [step for step in jobs["android-accessibility"]["steps"] if "android-emulator-runner@" in step.get("uses", "")]
    script = runners[0]["with"]["script"].splitlines()
    assert any(":app:connectedFullDebugAndroidTest" in line and
               "-Pandroid.testInstrumentationRunnerArguments.oaiDedicatedEmulator=true" in line for line in script)
    assert "smsChoicesExposeOneSelectionAndDispatchOnlyThroughTheHost" in device
    assert "android_ui_checks.py report" in device


def test_screenshots_reuse_robolectric_cache_and_rerun_all_suites():
    import yaml

    workflow = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8"))
    lane = yaml.safe_load((REPO_ROOT / ".github/actions/android-lane/action.yml").read_text(encoding="utf-8"))
    steps = workflow["jobs"]["android-ui"]["steps"]
    screenshots = next(step for step in steps if "--tests=ConversationScreenshotTest" in step.get("run", ""))
    for suite in ("ConversationScreenshotTest", "AssistantScreenshotTest", "AppScreenshotTest"):
        assert f"--tests={suite} --rerun" in screenshots["run"]

    # 界面任务共享已有通道的缓存内容，独立保存自己的快照。
    def runtime_cache(candidates):
        matches = [
            step["with"] for step in candidates
            if step.get("uses", "").startswith("actions/cache@")
            and "org/robolectric" in step["with"]["path"]
        ]
        assert len(matches) == 1
        return matches[0]

    shared = runtime_cache(lane["runs"]["steps"])
    cache = runtime_cache(steps[:steps.index(screenshots)])
    assert cache["path"] == shared["path"]
    assert cache["key"] == shared["key"].replace("${{ inputs.lane }}", "android-ui")
    assert "robolectric-${{ runner.os }}-android-conversation-" in cache["restore-keys"].splitlines()


def test_ui_exceptions_stay_empty(tmp_path):
    path = tmp_path / "apps/android/ci/material-token-baseline.txt"
    path.parent.mkdir(parents=True)
    command = [sys.executable, str(REPO_ROOT / "tools/ci/android_ui_checks.py"), "baseline"]
    for contents, success in [("", True), ("乙\n", False), ("乙\n丙\n", False), ("甲\n甲\n", False)]:
        path.write_text(contents, encoding="utf-8")
        result = subprocess.run(command, cwd=tmp_path, capture_output=True, text=True)
        assert (result.returncode == 0) == success, result


def test_channel_specific_ui_is_included_in_the_check():
    sources = (REPO_ROOT / "apps/android/ci/ui-source-sets.txt").read_text(encoding="utf-8").splitlines()
    for channel in ("full", "play"):
        assert channel in sources
        assert all(channel + variant in sources for variant in ("Debug", "Release"))
    assert {"main", "debug", "release"} <= set(sources)
    assert "androidTest" not in sources


def test_isolated_device_exercises_real_end_to_end_scenarios():
    import yaml

    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8"))["jobs"]
    steps = jobs["android-accessibility"]["steps"]
    emulator = next(step for step in steps if "emulator-runner" in step.get("uses", ""))
    build = next(step for step in steps if ":app:assembleFullDebug :app:assembleFullDebugAndroidTest" in step.get("run", ""))
    assert steps.index(build) < steps.index(emulator)
    commands = emulator["with"]["script"].splitlines()
    stay_on = commands.index("adb shell svc power stayon true")
    wake = commands.index("adb shell input keyevent KEYCODE_WAKEUP")
    check = next(i for i, command in enumerate(commands) if ":app:connectedFullDebugAndroidTest" in command)
    install = next(i for i, command in enumerate(commands) if "adb install" in command)
    run = next(i for i, command in enumerate(commands) if "OAI_E2E_LIVE=1" in command and "tools/e2e" in command)
    assert stay_on < wake < check < install < run


def test_design_system_rechecks_all_consumers():
    from ci_planning_test_support import active_lanes, load

    classifier = load("impact")
    plan = classifier.classify([("M", "apps/android/design-system/src/main/kotlin/Theme.kt")])
    assert not plan["unknown"]
    assert {"android-platform", "android-conversation"} <= set(active_lanes(plan))


def test_first_enrollment_rejects_legacy_exemptions(tmp_path):
    android = tmp_path / "apps/android"
    android.mkdir(parents=True)
    command = [sys.executable, str(REPO_ROOT / "tools/ci/android_ui_checks.py"), "baseline"]
    source = android / "ci/material-token-baseline.txt"
    source.parent.mkdir()
    source.write_text("回退\n", encoding="utf-8")
    assert subprocess.run(command, cwd=tmp_path, capture_output=True).returncode != 0
    source.write_text("# 本仓已完成迁移\n", encoding="utf-8")
    issues = android / "app/compose-baseline.xml"
    issues.parent.mkdir()
    issues.write_text('<issues><issue id="ComposeModifierComposed"/></issues>', encoding="utf-8")
    assert subprocess.run(command, cwd=tmp_path, capture_output=True).returncode != 0
    issues.write_text("<issues/>", encoding="utf-8")
    subprocess.run(command, cwd=tmp_path, check=True)


def test_device_report_must_exercise_all_required_surfaces(tmp_path):
    report = tmp_path / "TEST-device.xml"
    command = [sys.executable, "tools/ci/android_ui_checks.py", "report", str(tmp_path), "example.PageTest",
               "--require", "overview", "assistant"]
    for methods, accepted in [(("overview",), False), (("overview", "assistant"), True)]:
        cases = "".join(f'<testcase classname="example.PageTest" name="{name}"/>' for name in methods)
        report.write_text(f"<testsuite>{cases}</testsuite>", encoding="utf-8")
        result = subprocess.run(command, cwd=REPO_ROOT, capture_output=True, text=True)
        assert (result.returncode == 0) == accepted, result


def test_android_copy_avoids_retired_product_names():
    """仅检查展示给用户的内容，保留协议、资源名和存储标识。"""
    from xml.etree import ElementTree

    outdated = []
    for file in (REPO_ROOT / "apps/android").glob("*/src/*/res/values*/*.xml"):
        for entry in ElementTree.parse(file).getroot():
            if entry.tag not in {"string", "plurals", "string-array"}:
                continue
            text = "".join(entry.itertext()).casefold()
            if "gateway" in text or "网关" in text:
                outdated.append((file.name, entry.get("name")))
    assert not outdated, outdated
