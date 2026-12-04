"""验证 Android 模块任务与 App 回归清单的选择。"""

import re
from pathlib import Path

import pytest
from ci_planning_test_support import REPO_ROOT, active_lanes
from ci_planning_test_support import impact as impact
from ci_planning_test_support import tasks as tasks


def test_app_sections_narrow_to_the_touched_domain(impact):
    result = impact.classify([
        ("M", "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/settings/appearance/AppearanceSettingsScreen.kt"),
    ])
    assert result["app_sections"] == {"core", "settings"}
    assert result["full_required"] is False


@pytest.mark.parametrize("source, sections, regression_names, module_lanes", [
    (
        "onboarding/AssistantRole.kt",
        {"core", "settings"},
        ["AssistantRoleTest"],
        {"android-device"},
    ),
    (
        "onboarding/OnboardingState.kt",
        {"core", "settings"},
        ["OnboardingStateTest"],
        {"android-device"},
    ),
    (
        "onboarding/PermissionCatalog.kt",
        {"core", "settings"},
        ["PermissionCatalogTest"],
        {"android-device"},
    ),
    (
        "onboarding/data/RemoteTutorials.kt",
        {"core", "settings"},
        ["RemoteTutorialsTest"],
        {"android-device"},
    ),
    (
        "onboarding/motion/ButtonRevealTransition.kt",
        {"core", "settings"},
        ["ButtonRevealGeometryTest"],
        {"android-device"},
    ),
    (
        "updates/AppUpdateScreen.kt",
        {"core", "settings"},
        ["AppUpdateScreenTest"],
        {"android-device"},
    ),
    (
        "updates/AppUpdateViewModel.kt",
        {"core", "settings"},
        ["AppUpdateViewModelTest"],
        set(),
    ),
    (
        "updates/AppUpdateChecker.kt",
        {"core", "settings"},
        ["AppUpdateCheckerTest", "AppUpdateViewModelTest"],
        set(),
    ),
    (
        "screen/ScreenCapabilityController.kt",
        {"core", "push-notifications"},
        ["ScreenCapabilityPresentationTest"],
        {"android-device"},
    ),
    (
        "screen/ScreenCaptureSystemConsent.kt",
        {"core", "push-notifications"},
        ["ScreenCaptureSystemConsentTest"],
        {"android-device"},
    ),
    (
        "screen/DeviceAuthorizationCopy.kt",
        {"core", "push-notifications"},
        ["DeviceAuthorizationCopyTest"],
        {"android-device"},
    ),
    (
        "screen/AccessibilityServiceState.kt",
        {"core", "push-notifications", "settings"},
        ["AccessibilityServiceWiringTest", "NotificationScopeOwnershipTest"],
        {"android-device"},
    ),
    (
        "screen/TemporaryApprovalCopy.kt",
        {"core", "push-notifications", "plugins"},
        ["TemporaryApprovalCopyTest", "ProductionPluginHostTest", "ClientCapabilityAuthorizationTest"],
        {"android-device"},
    ),
    (
        "plugins/DeviceCapabilityPermissions.kt",
        {"core", "plugins"},
        ["ScreenCaptureGrantRoutingTest", "DeviceCapabilityPermissionsTest"],
        {"android-device"},
    ),
])
def test_production_source_selects_its_real_app_regressions(
    impact, tasks, source, sections, regression_names, module_lanes
):
    """用真实源码和测试清单核对跨目录引用，同时保留旧提示选中的模块任务。"""
    path = f"apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/{source}"
    assert (REPO_ROOT / path).is_file(), path

    pr_result = impact.classify([("M", path)])
    arguments = tasks.pr_args_for_sections(sorted(pr_result["app_sections"]))

    assert pr_result["full_required"] is False
    assert pr_result["app_sections"] == sections
    assert pr_result["android_preflight"] is True
    assert pr_result["android_app_compile"] is True
    assert module_lanes <= active_lanes(pr_result)
    assert "fast" not in active_lanes(pr_result)
    assert "android-app" not in active_lanes(pr_result)
    assert "android-play" not in active_lanes(pr_result)

    full_result = impact.classify([("M", path)], allow_app_regressions=True)
    assert full_result["android_app_compile"] is False
    assert {"android-app", "android-play"} | module_lanes <= active_lanes(full_result)
    for name in regression_names:
        assert f"--tests={name}" in arguments, (path, name)


@pytest.mark.parametrize("status", ["A", "M", "D"])
def test_each_changed_app_test_selects_its_manifest_section(impact, tasks, status):
    """登记进清单还不够：单独修改任何测试文件都必须实际选中它。"""
    owners = {
        name: section
        for section, names in tasks.read_regression_sections().items()
        for name in names
    }
    failures = []
    test_root = REPO_ROOT / "apps/android/app/src/test/kotlin"
    for path in test_root.rglob("*.kt"):
        names = re.findall(
            r"^\s*(?:(?:internal|abstract|open)\s+)*class\s+(\w+Test)\b",
            path.read_text(encoding="utf-8"),
            re.MULTILINE,
        )
        if not names:
            continue
        relative = path.relative_to(REPO_ROOT).as_posix()
        result = impact.classify([(status, relative)])
        assert result["lanes"]["fast"] is True, relative
        for name in names:
            if owners[name] not in result["app_sections"]:
                failures.append(f"{relative}: {name} 未选中 {owners[name]}")
    assert not failures, "\n".join(failures)


def test_app_test_with_multiple_classes_selects_every_owner(impact, tmp_path, monkeypatch):
    path = "apps/android/app/src/test/kotlin/MultiFeatureTest.kt"
    source = tmp_path / path
    source.parent.mkdir(parents=True)
    source.write_text(
        "class AppUpdateViewModelTest {}\nclass PluginPackageInputTest {}\n",
        encoding="utf-8",
    )
    monkeypatch.setattr(impact, "REPO_ROOT", tmp_path)

    result = impact.classify([("M", path)])

    assert result["app_sections"] == {"core", "settings", "plugins"}


def test_missing_app_test_source_does_not_guess_its_only_class(impact, tmp_path, monkeypatch):
    monkeypatch.setattr(impact, "REPO_ROOT", tmp_path)
    path = "apps/android/app/src/test/kotlin/AppUpdateViewModelTest.kt"

    result = impact.classify([("D", path)])

    assert result["lanes"]["fast"] is True
    assert result["app_sections"] == set(impact.APP_SECTIONS)


@pytest.mark.parametrize("path", [
    "apps/android/app/src/test/kotlin/NewUnlistedRegressionTest.kt",
    "apps/android/app/src/test/kotlin/SharedTestFixture.kt",
    "apps/android/app/src/test/resources/fixture.txt",
])
def test_unknown_app_tests_require_all_sections_and_manifest_check(impact, path):
    pr_result = impact.classify([("A", path)])

    assert pr_result["lanes"]["fast"] is True
    assert pr_result["android_preflight"] is True
    assert pr_result["lanes"]["android-app"] is False
    assert pr_result["lanes"]["android-play"] is False
    assert pr_result["app_sections"] == set(impact.APP_SECTIONS)

    full_result = impact.classify([("A", path)], allow_app_regressions=True)
    assert {"android-app", "android-play"} <= active_lanes(full_result)
    assert full_result["app_sections"] == set(impact.APP_SECTIONS)


def test_unknown_scope_widens_app_sections(impact):
    result = impact.classify([("M", "some-new-top-level-dir/thing.bin")])
    assert result["app_sections"] == set(impact.APP_SECTIONS)


def test_push_paths_win_over_broad_settings_hint(impact):
    result = impact.classify([
        ("M", "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/push/PushSettingsScreen.kt"),
    ])
    assert "push-notifications" in result["app_sections"]


def test_ui_resources_change_runs_consumer_lanes_and_all_app_sections(impact):
    """共享资源改动覆盖平台、对话、设备及允许执行的 App 回归。"""
    pair = ("M", "apps/android/ui-resources/src/main/res/values/strings_common.xml")
    pr_result = impact.classify([pair])
    pr_lanes = pr_result["lanes"]
    assert pr_lanes["fast"] is False
    assert pr_lanes["android-platform"] is True
    assert pr_lanes["android-conversation"] is True
    assert pr_lanes["android-device"] is True
    assert pr_lanes["android-app"] is False
    assert pr_lanes["android-play"] is False
    assert pr_lanes["android-gateway"] is False
    assert pr_result["android_preflight"] is True
    assert pr_result["android_app_compile"] is True
    assert pr_result["full_required"] is False
    assert pr_result["unknown"] is False
    # ui-resources 对应用套件是横切的，必须覆盖所有 app sections
    assert pr_result["app_sections"] == set(impact.APP_SECTIONS)

    full_result = impact.classify([pair], allow_app_regressions=True)
    assert full_result["lanes"]["android-app"] is True
    assert full_result["lanes"]["android-play"] is True
    assert full_result["android_app_compile"] is False


def test_every_module_with_tests_has_a_lane(tasks):
    """所有模块测试都需登记到一个 CI 通道。"""
    android_root = REPO_ROOT / "apps/android"
    covered = {
        task.split(":")[1]
        for lane_tasks in tasks.MODULE_TASKS.values()
        for task in lane_tasks
    }
    missing = []
    for module_dir in android_root.iterdir():
        if not module_dir.is_dir():
            continue
        # `app` is the application module; it is covered by the app lanes.
        if module_dir.name == "app":
            continue
        test_dir = module_dir / "src/test"
        if not test_dir.is_dir():
            continue
        if any(test_dir.rglob("*Test.kt")) and module_dir.name not in covered:
            missing.append(module_dir.name)
    assert not missing, f"modules with tests but no CI lane: {missing}"


def test_pr_app_invocation_puts_the_task_before_its_filters(tasks):
    # 过滤参数必须跟在对应的 Gradle 测试任务之后。
    arguments = tasks.pr_app_args()
    assert arguments[0] == ":app:testFullDebugUnitTest"
    assert all(argument.startswith("--tests=") for argument in arguments[1:])
    assert len(arguments) > 1
    # 单次调用仅包含一个测试任务，避免重复编译 App。
    assert len([a for a in arguments if not a.startswith("--tests=")]) == 1


def test_regression_manifest_sections_are_complete_and_unique(tasks):
    sections = tasks.read_regression_sections()
    assert set(sections) == {"core", "settings", "conversations", "plugins", "push-notifications"}
    assert sections["core"], "the always-run core section must not be empty"
    entries = tasks.read_regression_manifest()
    assert len(entries) >= 60
    assert len(entries) == len(set(entries))


def test_section_filter_always_includes_core(tasks):
    all_args = tasks.pr_args_for_sections(None)
    narrow = tasks.pr_args_for_sections(["settings"])
    assert narrow[0] == ":app:testFullDebugUnitTest"
    assert len(narrow) < len(all_args)
    core_names = tasks.read_regression_sections()["core"]
    for name in core_names:
        assert f"--tests={name}" in narrow
    for name in tasks.read_regression_sections()["settings"]:
        assert f"--tests={name}" in narrow
    for name in tasks.read_regression_sections()["plugins"]:
        assert f"--tests={name}" not in narrow


def test_unknown_section_is_rejected(tasks):
    with pytest.raises(SystemExit):
        tasks.pr_args_for_sections(["nope"])


def app_test_class_names():
    """从 App 测试源码中获取类名，与独立维护的回归清单互相核对。"""
    test_root = REPO_ROOT / "apps/android/app/src/test/kotlin"
    prefixes = ("class ", "internal class ", "abstract class ", "open class ")
    names = set()
    for path in test_root.rglob("*.kt"):
        text = path.read_text(encoding="utf-8")
        for line in text.splitlines():
            stripped = line.strip()
            if stripped.startswith(prefixes):
                declaration = stripped.split("class ", 1)[1]
                names.add(declaration.split("(")[0].split()[0].split("<")[0])
    return names


def test_regression_manifest_covers_every_app_test_class(tasks):
    discovered = {name for name in app_test_class_names() if name.endswith("Test")}
    listed = set(tasks.read_regression_manifest())
    missing = sorted(discovered - listed)
    assert not missing, f"app test classes missing from the PR manifest: {missing}"


def test_every_regression_entry_exists_as_a_test_class(tasks):
    missing = sorted(set(tasks.read_regression_manifest()) - app_test_class_names())
    assert not missing, f"regression manifest references unknown classes: {missing}"


def test_module_lane_emits_only_its_own_tasks(tasks):
    arguments = tasks.module_lane_args("android-gateway")
    assert arguments == [":gateway-client:testDebugUnitTest"]


def test_lane_names_match_impact_module_lanes(tasks, impact):
    assert set(tasks.MODULE_TASKS) <= set(impact.LANES)


def test_unknown_lane_is_rejected(tasks, capsys):
    with pytest.raises(SystemExit):
        tasks.module_lane_args("android-nope")


def test_play_lane_enables_parallel_forks(tasks):
    arguments = tasks.play_args()
    assert arguments[0] == ":app:testPlayDebugUnitTest"
    assert len([a for a in arguments if a.startswith("--tests=")]) >= 10


def test_app_compile_lane_targets_full_debug_and_unit_test_kotlin(tasks):
    assert tasks.app_compile_args() == [
        ":app:compileFullDebugKotlin",
        ":app:compileFullDebugUnitTestKotlin",
    ]


def test_local_pr_sections_match_the_shared_classifier():
    """本地 PR 验证和 CI 共用同一套 App 回归分组。"""
    import importlib.util

    smart = Path(REPO_ROOT / "tools/smart-test.py")
    spec = importlib.util.spec_from_file_location("smart_test_runner", smart)
    runner = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(runner)

    settings_file = [
        "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/settings/appearance/AppearanceSettingsScreen.kt"
    ]
    assert runner.android_app_sections(settings_file) == ["core", "settings"]

    # 全量变更使用 None 表示所有回归分组。
    assert runner.android_app_sections(["apps/android/gradle.properties"]) is None
    assert runner.android_app_sections([]) is None


def test_history_media_regression_is_selected_for_conversation_changes(tasks):
    sections = tasks.read_regression_sections()
    assert "RemoteHistoryMediaCacheTest" in sections["conversations"]
    assert "--tests=RemoteHistoryMediaCacheTest" in tasks.pr_args_for_sections(["conversations"])


def test_android_module_lanes_contains_no_phantom_modules(impact):
    assert "control-plane" not in impact.ANDROID_MODULE_LANES
    android_root = REPO_ROOT / "apps/android"
    missing = [
        module for module in impact.ANDROID_MODULE_LANES
        if not (android_root / module).is_dir()
    ]
    assert missing == []
