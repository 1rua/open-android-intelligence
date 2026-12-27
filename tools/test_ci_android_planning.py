"""验证 Android 模块任务与 App 回归清单的选择。"""

import re
from pathlib import Path

import pytest
from ci_planning_test_support import REPO_ROOT, active_lanes, run_app_lane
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
        {"android-platform"},
    ),
    (
        "onboarding/OnboardingState.kt",
        {"core", "settings"},
        ["OnboardingStateTest"],
        {"android-platform"},
    ),
    (
        "onboarding/PermissionCatalog.kt",
        {"core", "settings"},
        ["PermissionCatalogTest"],
        {"android-platform"},
    ),
    (
        "onboarding/data/RemoteTutorials.kt",
        {"core", "settings"},
        ["RemoteTutorialsTest"],
        {"android-platform"},
    ),
    (
        "onboarding/motion/ButtonRevealTransition.kt",
        {"core", "settings"},
        ["ButtonRevealGeometryTest"],
        {"android-platform"},
    ),
    (
        "updates/AppUpdateScreen.kt",
        {"core", "settings"},
        ["AppUpdateScreenTest"],
        {"android-platform"},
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
        "phone/shared/DeviceCapabilityPermissions.kt",
        {"core", "phone"},
        ["DeviceCapabilityPermissionsTest"],
        {"android-gateway", "remote"},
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


@pytest.mark.parametrize("status", ["A", "M"])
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
        daily = tasks.app_compile_args(sorted(result["app_sections"]), result["app_checks"], result["app_tests"])
        for name in names:
            if owners[name] not in result["app_sections"]:
                failures.append(f"{relative}: {name} 未选中 {owners[name]}")
            if daily.count(f"--tests={name}") != 1:
                failures.append(f"{relative} 的 {name} 必须在日常 Full 测试中执行一次")
    assert not failures, "\n".join(failures)


def test_app_test_with_multiple_classes_selects_every_owner(impact, tmp_path, monkeypatch):
    path = "apps/android/app/src/test/kotlin/MultiFeatureTest.kt"
    source = tmp_path / path
    source.parent.mkdir(parents=True)
    source.write_text(
        "class AppUpdateViewModelTest {}\nclass DeviceCapabilityPermissionsTest {}\n",
        encoding="utf-8",
    )
    monkeypatch.setattr(impact, "REPO_ROOT", tmp_path)

    result = impact.classify([("M", path)])

    assert result["app_sections"] == {"core", "settings", "phone"}


def test_missing_app_test_source_does_not_guess_its_only_class(impact, tmp_path, monkeypatch):
    monkeypatch.setattr(impact, "REPO_ROOT", tmp_path)
    path = "apps/android/app/src/test/kotlin/AppUpdateViewModelTest.kt"

    result = impact.classify([("D", path)])

    assert not result["app_tests"]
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


def test_phone_paths_win_over_broad_settings_hint(impact, tasks):
    source = "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/phone/shared/PhoneSettings.kt"
    result = impact.classify([("M", source)])
    assert "phone" in result["app_sections"]
    assert {"remote", "android-gateway"} <= active_lanes(result)
    commands = tasks.phone_args()
    assert commands[0] == ":app:testFullDebugUnitTest"
    assert set(commands[1:]) == {f"--tests={name}" for name in tasks.read_regression_sections()["phone"]}
    assert "--tests=DeviceCapabilityPermissionsTest" in commands
    assert "--tests=PhoneScriptInteropTest" in commands
    assert "--tests=PhoneActionsTest" in commands


def test_ui_resources_change_runs_consumer_lanes_and_all_app_sections(impact):
    """共享资源改动覆盖平台、对话和 App 手机能力回归。"""
    pair = ("M", "apps/android/ui-resources/src/main/res/values/strings_common.xml")
    pr_result = impact.classify([pair])
    pr_lanes = pr_result["lanes"]
    assert pr_lanes["fast"] is False
    assert pr_lanes["android-platform"] is True
    assert pr_lanes["android-conversation"] is True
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
    assert set(sections) == {"core", "settings", "conversations", "phone"}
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
    for name in tasks.read_regression_sections()["phone"]:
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
    cases = [a.removeprefix("--tests=") for a in arguments if a.startswith("--tests=")]
    assert len(cases) >= 10
    assert set(cases) <= app_test_class_names()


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


MAIN = "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/"
FULL = ":app:testFullDebugUnitTest"
PLAY = ":app:testPlayDebugUnitTest"


def test_variant_filters_ignore_empty_entries_and_whitespace(tasks, tmp_path):
    flags = {"app_sections": " phone, ", "app_checks": "permissions, standby, ,"}
    full, play = run_app_lane(tmp_path, flags)
    checks = ["permissions", "standby"]
    for actual, expected in (
        (full, tasks.app_compile_args(["phone"], checks)),
        (play, tasks.play_args(checks, targeted=True)),
    ):
        assert [arg for arg in actual if not arg.startswith(("-P", "--stacktrace"))] == expected


@pytest.mark.parametrize("checks, error", [
    ("permissions, invalid, ", "未知的变体检查分组 'invalid'"),
    (" , ", "定向 Play 验证缺少测试分组"),
])
def test_targeted_play_rejects_unknown_or_missing_checks(tasks, checks, error):
    with pytest.raises(SystemExit, match=error):
        tasks.main(["--group", "play-checks", "--checks", checks])


@pytest.mark.parametrize("path, required", [
    (MAIN + "phone/shared/DeviceCapabilityPermissions.kt", {"DeviceCapabilityPermissionsTest", "PermissionCatalogTest"}),
    (MAIN + "phone/shared/DeviceCapabilityPermissionRequests.kt", {"DeviceCapabilityPermissionsTest", "OnboardingSystemAccessTest"}),
    (MAIN + "phone/shared/PreviousPhonePermissions.kt", {"PhoneSettingsTest", "PhoneActionsTest"}),
    (MAIN + "phone/notifications/NotificationScope.kt", {"PhoneSettingsTest", "SettingsBackupAuthorizationRollbackTest"}),
    (MAIN + "settings/capabilities/DeviceCapabilitiesScreen.kt", {"BuiltInCapabilityNavigationTest", "PhoneBackgroundAccessTest"}),
    (MAIN + "onboarding/PermissionCatalog.kt", {"PermissionCatalogTest", "OnboardingSystemAccessTest"}),
    (MAIN + "onboarding/screens/PermissionsScreen.kt", {"OnboardingControlsTest", "PermissionCatalogTest"}),
    (MAIN + "phone/standby/PhoneBackgroundAccess.kt", {"PhoneBackgroundAccessTest", "RemoteHostStandbyServiceTest"}),
    (MAIN + "RemoteHostStandbyService.kt", {"RemoteHostStandbyServiceTest", "RemoteHostStandbySettingTest"}),
    (MAIN + "RemoteRuntime.kt", {"RemoteRuntimePhoneTest"}),
    (MAIN + "RemoteRuntimeNotifications.kt", {"RemoteRuntimePhoneTest"}),
    (MAIN + "RemoteRuntimeObservers.kt", {"RemoteRuntimePhoneTest"}),
    (MAIN + "RemoteRuntimeNetwork.kt", {"RemoteRuntimePhoneTest"}),
    (MAIN + "RemoteClientActivity.kt", {"RemoteRuntimePhoneTest"}),
    *[("apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/runtime/" +
       name + ".kt", {"RemoteHostStandbyServiceTest", "RemoteRuntimePhoneTest"}) for name in (
           "RemoteHostStandbyPolicy", "RemoteAccountRuntime", "RemoteAccountRestore",
           "RemoteAccountRevocation", "RemoteSharedHistoryPrefetch",
       )],
    (MAIN + "settings/backup/SettingsBackupCoordinator.kt", {"SettingsBackupCoordinatorTest", "SettingsBackupAuthorizationRollbackTest"}),
    ("apps/android/app/src/main/AndroidManifest.xml", {"PhoneActionsTest", "PermissionCatalogTest", "InstalledNotificationAppsTest"}),
    ("apps/android/app/src/full/AndroidManifest.xml", {"SettingsCapabilityUiTest", "InstalledNotificationAppsTest"}),
    ("apps/android/assistant-holder/src/main/AndroidManifest.xml", {"InstalledNotificationAppsTest"}),
    ("apps/android/app/src/debug/AndroidManifest.xml", {"PermissionCatalogTest"}),
    ("apps/android/app/build.gradle.kts", {"PhoneSettingsTest", "PermissionCatalogTest"}),
    ("apps/android/build.gradle.kts", {"DistributionVariantTest", "SettingsCapabilityUiTest"}),
    ("apps/android/tools/build_distribution_apk.sh", {"PhoneSettingsTest", "PermissionCatalogTest"}),
])
def test_daily_android_risk_paths_reach_both_variants(impact, tasks, tmp_path, path, required):
    assert (REPO_ROOT / path).is_file()
    plan = impact.classify([("M", path)])
    flags = dict(line.split("=", 1) for line in impact.to_github_output(plan).splitlines())
    assert flags["runs_android_app_compile"] == "true"
    assert flags["runs_android_app"] == flags["runs_android_play"] == "false"
    commands = run_app_lane(tmp_path, flags)
    assert [command[0] for command in commands] == [FULL, PLAY]
    for command in commands:
        assert [arg for arg in command if arg.startswith(":")] == [command[0]]
        names = [arg.removeprefix("--tests=") for arg in command if arg.startswith("--tests=")]
        assert required | {"AndroidApiCompatibilityTest", "DistributionVariantTest"} <= set(names)
        assert set(names) < set(tasks.read_regression_manifest())
        assert len(names) == len(set(names))


def test_mixed_phone_and_authorization_paths_keep_each_test_once(impact, tasks, tmp_path):
    paths = [
        MAIN + "phone/PhoneActions.kt",
        MAIN + "settings/backup/SettingsBackupAuthorizationWrites.kt",
        MAIN + "settings/capabilities/BuiltInCapabilitySystemPermissions.kt",
        MAIN + "RemoteConnectionSettingsScreen.kt",
    ]
    assert all((REPO_ROOT / path).is_file() for path in paths)
    changes = [("M", path) for path in paths]
    flags = dict(line.split("=", 1) for line in impact.to_github_output(impact.classify(changes)).splitlines())
    full, play = run_app_lane(tmp_path, flags)
    for name in tasks.read_regression_sections()["phone"] + ["BuiltInCapabilitySystemPermissionsTest"]:
        assert full.count("--tests=" + name) == 1
    for command in (full, play):
        for name in ("RemoteHostStandbySettingTest", "SettingsBackupAuthorizationRollbackTest", "PermissionCatalogTest"):
            assert command.count("--tests=" + name) == 1
    # 标签或发布通道不再调用日常通道，原有清单及新增行为验证都必须保留。
    heavy = impact.classify(changes, allow_app_regressions=True)
    flags = dict(line.split("=", 1) for line in impact.to_github_output(heavy).splitlines())
    assert flags["runs_android_app_compile"] == "false"
    release_full, = run_app_lane(tmp_path, flags, "app-pr")
    release_play, = run_app_lane(tmp_path, flags, "play")
    assert set(tasks.pr_args_for_sections(sorted(heavy["app_sections"]))) <= set(release_full)
    assert set(tasks.play_args()) <= set(release_play)
    for daily, release in ((full, release_full), (play, release_play)):
        assert all(release.count(arg) == 1 for arg in daily if arg.startswith("--tests="))


def test_daily_play_failure_fails_the_lane_even_for_deleted_manifest(impact, tmp_path):
    changes = [("D", "apps/android/app/src/play/AndroidManifest.xml"), ("A", "docs/moved.md")]
    flags = dict(line.split("=", 1) for line in impact.to_github_output(impact.classify(changes)).splitlines())
    commands = run_app_lane(tmp_path, flags, failed_task=PLAY)
    assert [command[0] for command in commands] == [FULL, PLAY]


@pytest.mark.parametrize("source, expected", [
    ("settings/appearance/AppearanceSettingsScreen.kt", "app_compile_args"),
    ("phone/screen/ScreenTreeReader.kt", "phone_args"),
])
def test_unrelated_app_edits_keep_existing_cost(impact, tasks, tmp_path, source, expected):
    assert (REPO_ROOT / MAIN / source).is_file()
    plan = impact.classify([("M", MAIN + source)])
    flags = dict(line.split("=", 1) for line in impact.to_github_output(plan).splitlines())
    command, = run_app_lane(tmp_path, flags)
    assert [arg for arg in command if not arg.startswith(("-P", "--stacktrace"))] == getattr(tasks, expected)()


def test_unknown_paths_keep_all_variant_checks_alongside_configuration(impact, tasks):
    for allowed in (True, False):
        plan = impact.classify([("M", "package.json"), ("A", "new-engine/permissions.c")],
                               allow_app_regressions=allowed)
        assert plan["unknown"]
        assert plan["unclassified_paths"] == ["new-engine/permissions.c"]
        assert set(plan["app_checks"]) == set(tasks.VARIANT_TESTS)
