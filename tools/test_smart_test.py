"""验证 Remote、手机和 Android 的测试选路与失败传播。"""
import importlib.util
import os
import shlex
import subprocess
import sys
from pathlib import Path

import pytest
import yaml
from ci_planning_test_support import REPO_ROOT, run_app_lane
from ci_planning_test_support import impact as impact
from ci_planning_test_support import tasks as tasks


def load_runner():
    spec = importlib.util.spec_from_file_location("smart_test", Path(__file__).with_name("smart-test.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.mark.parametrize("since", [None, "HEAD"])
def test_worktree_diff_keeps_both_rename_paths_and_untracked_paths(tmp_path, monkeypatch, since):
    runner = load_runner()
    monkeypatch.setattr(runner, "REPO_ROOT", tmp_path)

    def git(*args):
        subprocess.run(["git", "-c", "core.hooksPath=/dev/null", *args], cwd=tmp_path, check=True, capture_output=True)

    git("init", "--quiet")
    git("config", "user.name", "增量测试")
    git("config", "user.email", "smart-test@example.invalid")
    old_path = "apps/android/gradle/mvp-forbidden-surfaces.gradle.kts"
    new_path = "docs/ 安全门禁\n说明.md"
    extra_path = "docs/ 未跟踪\r说明.md"
    source, target = tmp_path / old_path, tmp_path / new_path
    source.parent.mkdir(parents=True)
    target.parent.mkdir()
    source.write_text("原有门禁内容\n", encoding="utf-8")
    git("add", "--", old_path)
    git("commit", "--quiet", "-m", "测试: 保留门禁重命名前的归属")
    git("update-ref", "refs/remotes/origin/dev", "HEAD")
    source.rename(target)
    git("add", "--all")
    (tmp_path / extra_path).write_text("新文档\n", encoding="utf-8")

    paths = runner.get_git_diff_files(since)

    assert paths == sorted([old_path, new_path, extra_path])


def test_missing_gradle_wrapper_reports_unverified_gate(tmp_path, monkeypatch, capsys):
    runner = load_runner()
    monkeypatch.setattr(runner, "REPO_ROOT", tmp_path)
    # 仅替换外部命令，验证调度器自身不会把缺失的任务当成成功。
    monkeypatch.setattr(runner, "run_command", lambda *args, **kwargs: 0)

    assert runner.execute_strategy("fast", runner.analyze_impact(["README.md"])) != 0
    output = capsys.readouterr()
    assert "gradlew" in output.err
    assert "所有阶段验证通过" not in output.out


@pytest.mark.parametrize("changed_file", [
    "apps/android/app/src/main/kotlin/example/settings/advanced/BuildDetailsScreen.kt",
    "apps/android/app/src/main/kotlin/example/SettingsScreen.kt",
])
def test_settings_renames_keep_ui_and_pr_indirect_dependencies(changed_file):
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or 0
    impact = runner.analyze_impact([changed_file])
    assert impact["affects_android_settings"]
    assert runner.execute_strategy("full", impact) == 0
    # Full regression is split into a module invocation and an app-variant
    # invocation (Gradle binds --tests to a single Test task per invocation),
    # so the tasks are checked across all Gradle calls.
    gradle_commands = [command for command in commands if "./gradlew" in command]
    assert gradle_commands
    android = [
        argument
        for command in gradle_commands
        for argument in command
        if argument != "./gradlew"
    ]
    for task in (":app:testFullDebugUnitTest", ":app:testPlayDebugUnitTest",
                 ":core-model:testDebugUnitTest", ":encrypted-store:testDebugUnitTest", ":gateway-client:testDebugUnitTest"):
        assert task in android
    assert len(android) == len(set(android))


def test_settings_pr_indirect_failure_propagates():
    runner = load_runner()
    runner.run_command = lambda command, **kwargs: 13 if ":encrypted-store:testDebugUnitTest" in command else 0
    impact = runner.analyze_impact(["apps/android/app/src/main/kotlin/example/settings/SettingsNavHost.kt"])
    assert runner.execute_strategy("full", impact) == 13


def test_model_edits_include_model_regressions():
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or 0
    impact = runner.analyze_impact(["apps/android/core-model/src/main/AssistantAudioContracts.kt"])
    assert runner.execute_strategy("pr", impact) == 0
    assert any(":core-model:testDebugUnitTest" in command for command in commands)


@pytest.mark.parametrize("name", ["measure-installed-apk.mjs", "distribution_apk.py", "build_distribution_apk.sh"])
def test_distribution_tool_edits_run_fast_budget_checks(name):
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or 0
    impact = runner.analyze_impact(["apps/android/tools/" + name])
    assert runner.execute_strategy("fast", impact) == 0
    assert ["npm", "test"] in commands
    signing = any("test_distribution_apk.py" in command for command in commands)
    assert signing == ("distribution" in name)


@pytest.mark.parametrize("level", ["fast", "pr", "full"])
def test_skill_edits_run_real_node_tests_after_the_root_lock_gate(level):
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or 0
    impact = runner.analyze_impact(["integrations/skills/oai-phone-control/scripts/phone.mjs"])

    assert runner.execute_strategy(level, impact) == 0
    assert commands[0] == ["npm", "run", "lock:check"]
    assert commands.count(["npm", "run", "test:phone-skill"]) == 1


def test_combined_android_and_skill_edits_run_both_relevant_suites():
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or 0
    impact = runner.analyze_impact([
        "integrations/skills/oai-phone-control/scripts/exchange.mjs",
        "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/phone/PhoneActions.kt",
    ])
    assert runner.execute_strategy("pr", impact, ["phone"]) == 0
    assert ["npm", "run", "test:phone-skill"] in commands
    assert any(":gateway-client:testDebugUnitTest" in command for command in commands)
    assert any("--tests=DeviceCapabilityPermissionsTest" in command for command in commands)


def test_android_ci_covers_connection_account_and_settings_regressions():
    """The PR Android gate must still select these behaviour regressions.

    The workflow no longer has one monolithic `android` job, so this asserts the
    property that mattered rather than a specific step name: every regression
    that guards connection recovery, account switching and settings semantics is
    still selected by some shard, and the shards carry full-variant filters only.
    """
    workflow_path = Path(__file__).parents[1] / ".github/workflows/remote-client.yml"
    workflow = yaml.safe_load(workflow_path.read_text(encoding="utf-8"))
    jobs = workflow["jobs"]

    # One app job compiles the variant once; splitting it would duplicate the
    # dominant compile cost (measured on CI: ~3 min of tests inside ~9-15 min of
    # wall time per shard job).
    assert "android-app" in jobs
    assert "android-app-a" not in jobs and "android-app-b" not in jobs

    manifest = (
        Path(__file__).parents[1] / "apps/android/ci/app-regression.txt"
    ).read_text(encoding="utf-8")
    selected = {
        line.strip()
        for line in manifest.splitlines()
        if line.strip() and not line.strip().startswith(("#", "["))
    }
    required = {
        "RemoteRuntimeTest",
        "RemoteLocalEntryPointsTest",
        "IndependentConnectionDiscoveryTest",
        "SettingsViewModelTest",
        "LocalProfileStoreTest",
    }
    assert required <= selected

    # The Play variant keeps its own lane with its own variant-specific filters.
    planner = importlib.util.spec_from_file_location(
        "android_tasks", Path(__file__).parents[1] / "tools/ci/android_tasks.py"
    )
    android_tasks = importlib.util.module_from_spec(planner)
    planner.loader.exec_module(android_tasks)
    play_arguments = android_tasks.play_args()
    assert play_arguments[0] == ":app:testPlayDebugUnitTest"
    assert any("RemoteRuntimeTest" in argument for argument in play_arguments)


@pytest.mark.parametrize("path", ["docs/plans/dsh-remote.md", "docs/reviews/hermes-remote.md"])
def test_remote_documents_do_not_trigger_legacy_adapters(path):
    runner = load_runner()
    impact = runner.analyze_impact([path])
    assert not impact["affects_remote"]


@pytest.mark.parametrize("level", ["fast", "pr", "full"])
def test_acp_projection_observation_runs_and_propagates_failure(level):
    runner = load_runner()
    commands = []

    def execute(command, **kwargs):
        commands.append(command)
        return 23 if "test:remote" in command else 0

    runner.run_command = execute
    impact = runner.analyze_impact(["tools/remote/projection-scope.test.mjs"])
    assert runner.execute_strategy(level, impact) == 23
    assert commands[-1] == ["npm", "run", "test:remote"]
    assert not any("integrations/dsh-session-adapter/vitest.config.js" in command for command in commands)


def test_remote_android_fixture_does_not_trigger_legacy_dsh_adapter():
    runner = load_runner()
    impact = runner.analyze_impact([
        "apps/android/gateway-client/src/test/resources/dsh-remote/fixtures/crypto/v1/noise-ik.json",
    ])
    assert impact["affects_android_gateway"]


def test_full_runs_remote_and_phone_without_retired_services():
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or 0
    impact = runner.analyze_impact(["tools/remote/projection-scope.test.mjs"])
    assert runner.execute_strategy("full", impact) == 0
    assert ["npm", "test", "--prefix", "tools/remote-server"] in commands
    assert ["npm", "run", "test:phone-skill"] in commands
    assert not any("oai-core" in " ".join(command) or "session-adapter" in " ".join(command) for command in commands)


def test_remote_change_executes_gateway_and_conversation_pr_tasks():
    runner = load_runner()
    impact = runner.analyze_impact([
        "apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/rpc/RemoteRpcChannel.kt",
    ])
    tasks = [task for invocation in runner.android_test_invocations("pr", impact) for task in invocation]
    assert ":gateway-client:testDebugUnitTest" in tasks
    assert ":conversation-data:testDebugUnitTest" in tasks
    assert ":conversation-ui:testDebugUnitTest" in tasks
    assert ":app:testFullDebugUnitTest" in tasks


def test_phone_skill_routes_without_legacy_adapter_and_propagates_failure():
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or (31 if "test:phone-skill" in command else 0)
    impact = runner.analyze_impact(["integrations/skills/oai-phone-control/scripts/phone.mjs"])
    assert impact["affects_remote"]
    assert runner.execute_strategy("fast", impact) == 31
    assert commands[-1] == ["npm", "run", "test:phone-skill"]


@pytest.mark.parametrize("level", ["pr", "full"])
def test_remote_admission_runs_real_phone_interop_and_propagates_failure(level):
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or (43 if "test:phone-skill" in command else 0)
    impact = runner.analyze_impact(["tools/remote/media-source.test.mjs"])
    assert runner.execute_strategy(level, impact) == 43
    assert commands[-1] == ["npm", "run", "test:phone-skill"]
    assert commands.count(["npm", "run", "test:phone-skill"]) == 1


@pytest.mark.parametrize("level", ["fast", "pr", "full"])
def test_media_upstream_changes_run_original_media_probe(level):
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or (47 if "test:remote" in command else 0)
    impact = runner.analyze_impact(["tools/remote/fixtures/media-upstream/packages/plugin/src/workspace-bridge.ts"])
    assert runner.execute_strategy(level, impact) == 47
    assert commands[-1] == ["npm", "run", "test:remote"]


@pytest.mark.parametrize("level", ["fast", "pr", "full"])
def test_remote_source_gate_failure_blocks_every_level(level):
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or 29
    assert runner.execute_strategy(level, runner.analyze_impact(["README.md"])) == 29
    assert commands == [["npm", "run", "lock:check"]]


def test_unknown_path_expands_local_and_ci_scope():
    runner = load_runner()
    impact = runner.analyze_impact(["new-unknown-area/security.py"])
    assert impact["is_full_required"]
    assert impact["affects_remote"]
    assert impact["affects_android_gateway"]
    assert impact["affects_android_platform"]
    assert impact["affects_android_storage"]


@pytest.mark.parametrize("name", [
    "RemoteAccountRuntime", "RemoteAccountRestore", "RemoteAccountRevocation", "RemoteSharedHistoryPrefetch",
])
def test_gateway_standby_lifecycle_runs_play_checks_alongside_the_module(name):
    runner = load_runner()
    folder = "apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/runtime/"
    path = folder + name + ".kt"
    assert (runner.REPO_ROOT / path).is_file()
    plan = runner.analyze_impact([path])
    commands = runner.android_test_invocations("pr", plan, runner.android_app_sections([path]))
    assert ":gateway-client:testDebugUnitTest" in commands[0]
    assert commands[-1][0] == ":app:testPlayDebugUnitTest"
    assert "--tests=RemoteRuntimePhoneTest" in commands[-1]


@pytest.mark.parametrize("path", [
    "apps/android/gateway-client/src/main/kotlin/x/Client.kt",
    "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteRuntime.kt",
])
def test_pure_android_kotlin_edit_does_not_trigger_python_ci_planning_tests_locally(path):
    runner = load_runner()
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or 0
    impact = runner.analyze_impact([path])
    assert impact["affects_configuration"] is False
    assert runner.execute_strategy("fast", impact) == 0
    assert not any("pytest" in command for command in commands)


@pytest.mark.parametrize(("workflow", "job"), [
    ("remote-client.yml", "fast"), ("ci.yml", "gateway-and-protocol"),
])
def test_offline_gate_selects_every_suite_locally_and_in_ci(workflow, job):
    """从实际运行的任务核对入口，避免把其他任务或注释里的文件名当作已执行。"""
    config = yaml.safe_load((REPO_ROOT / ".github/workflows" / workflow).read_text(encoding="utf-8"))
    lines = [line for step in config["jobs"][job]["steps"] for line in step.get("run", "").splitlines()]
    commands = [shlex.split(line.rstrip("\\")) for line in lines if line.strip().startswith(("python ", "python3 "))]
    invocation = ["-m", "tools.e2e.offline"]
    assert [cmd[1:] for cmd in commands].count(invocation) == 1, f"{workflow} 的 {job} 应运行 python -m tools.e2e.offline"
    runner = load_runner()
    runner.run_command = lambda command, **kwargs: 41 if command[1:] == invocation else 0
    assert runner.execute_strategy("fast", runner.analyze_impact(["tools/e2e/test_new.py"])) == 41


def test_offline_collection_includes_new_tests_and_excludes_live_devices():
    """实际让 pytest 收集文件。即使开发机保留真机开关，也不能选入设备场景。"""
    result = subprocess.run(
        [sys.executable, "-m", "tools.e2e.offline"], cwd=REPO_ROOT, capture_output=True, text=True,
        env={**os.environ, "OAI_E2E_LIVE": "1", "PYTEST_ADDOPTS": "--collect-only"},
    )
    assert result.returncode == 0, result.stdout + result.stderr
    suites = {p.relative_to(REPO_ROOT).as_posix() for p in (REPO_ROOT / "tools/e2e").glob("test_*.py")}
    assert all(name in result.stdout for name in suites), result.stdout
    assert "tools/e2e/scenarios/" not in result.stdout


def test_pr_combines_full_and_targeted_play_but_keeps_fast_and_release_costs():
    runner = load_runner()
    source = "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/"
    changes = [source + "phone/shared/PhoneSettings.kt", source + "settings/backup/SettingsBackupDocument.kt"]
    impact = runner.analyze_impact(changes)
    commands = []
    runner.run_command = lambda command, **kwargs: commands.append(command) or (41 if ":app:testPlayDebugUnitTest" in command else 0)

    assert runner.execute_strategy("pr", impact, runner.android_app_sections(changes)) == 41
    full, play = [command for command in commands if any(arg.startswith("--tests=") for arg in command)]
    for command, variant in ((full, "Full"), (play, "Play")):
        assert [arg for arg in command if arg.startswith(":")] == [f":app:test{variant}DebugUnitTest"]
        assert command.count("--tests=PhoneSettingsTest") == 1
        assert command.count("--tests=SettingsBackupAuthorizationRollbackTest") == 1
    assert runner.android_test_invocations("fast", impact) == [["noVpnSurfaceCheck"]]
    assert runner.android_test_invocations("full", impact)[-1] == [":app:testFullDebugUnitTest", ":app:testPlayDebugUnitTest"]
    other = runner.analyze_impact([source + "settings/appearance/AppearanceSettingsScreen.kt"])
    assert not any(":app:testPlayDebugUnitTest" in command for command in runner.android_test_invocations("pr", other))


@pytest.mark.parametrize("path", [
    "conversation-ui/src/main/kotlin/com/openandroidintelligence/conversation/workbench/WorkbenchTimelinePane.kt",
    "conversation-data/src/main/kotlin/com/openandroidintelligence/conversation/data/remote/RemoteTimelineProjection.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/conversations/MirrorEventProjection.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteQuickControlRuntime.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteHistoryPrefetch.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteDraftRecovery.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteSessionCarrierAssembly.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteTimelineNotificationFence.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteRuntimeWorkspaceSelection.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteWorkspaceControllerFactory.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteRuntimeRecovery.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteNetworkContinuity.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteConnectionModels.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteClientActivity.kt",
    "app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteWorkbenchRootBindings.kt",
    "app/src/test/kotlin/com/openandroidintelligence/mobile/CrossAgentTimelineContractTest.kt",
    "app/src/test/kotlin/com/openandroidintelligence/mobile/MirrorStreamingPersistenceTest.kt",
])
def test_conversation_changes_run_daily_full_app_regressions(impact, tmp_path, path):
    """对话各层和关键用例的改动都要通过日常 App 任务验证。"""
    source = f"apps/android/{path}"
    assert (REPO_ROOT / source).is_file()
    plan = impact.classify([("M", source)])
    flags = dict(line.split("=", 1) for line in impact.to_github_output(plan).splitlines())
    assert flags["runs_android_app_compile"] == "true"
    assert flags["runs_android_app"] == flags["runs_android_play"] == "false"

    command, *play = run_app_lane(tmp_path, flags)

    assert [arg for arg in command if arg.startswith(":")] == [":app:testFullDebugUnitTest"]
    names = [arg for arg in command if arg.startswith("--tests=")]
    assert len(names) == len(set(names))
    expected = {
        "--tests=CrossAgentTimelineContractTest", "--tests=MirrorStreamingPersistenceTest",
        "--tests=ProgressiveHistoryMirrorTest", "--tests=RemoteAttachmentMessageRecoveryTest",
        "--tests=RemoteRuntimeRedesignQuickControlTest", "--tests=RemoteWorkbenchRecoveryUiTest",
        "--tests=RemoteConnectionRetryTest", "--tests=RemoteNetworkContinuityTest", "--tests=RemoteDraftSessionTest",
    }
    if path.endswith("/RemoteClientActivity.kt"):
        assert flags["app_checks"] == "standby"
        assert len(play) == 1 and "--tests=RemoteRuntimePhoneTest" in play[0]
        assert expected <= set(names)
    else:
        assert not play
        assert set(names) == expected


def test_draft_recovery_removal_keeps_conversation_checks(impact, tasks):
    # 删除或改名也需选测，不能依赖当前分支上仍有对应文件。
    removed = "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteDraftRecovery.kt"
    sections = impact.classify([("D", removed)])["app_sections"]
    assert "--tests=RemoteWorkbenchRecoveryUiTest" in tasks.app_compile_args(sorted(sections))


@pytest.mark.parametrize("renamed", [False, True])
def test_daily_app_lane_runs_changed_classes_after_edit_or_rename(impact, tmp_path, monkeypatch, renamed):
    # 复现工作台和设置回归都在 core，旧日常通道只编译测试源码的情况。
    root = "apps/android/app/src/test/kotlin/com/openandroidintelligence/mobile/"
    combined = root + "CombinedTest.kt"
    source = tmp_path / combined
    source.parent.mkdir(parents=True)
    source.write_text("class ReplyNotificationsTest {}\ninternal class SettingsViewModelTest {}\n", encoding="utf-8")
    monkeypatch.setattr(impact, "REPO_ROOT", tmp_path)
    changes = [("D", root + "OldTest.kt"), ("A", combined)] if renamed else [("M", combined)]
    plan = impact.classify(changes)
    if not renamed:
        assert plan["app_sections"] == {"core"}
    flags = dict(line.split("=", 1) for line in impact.to_github_output(plan).splitlines())

    full, = run_app_lane(tmp_path, flags)

    assert full[0] == ":app:testFullDebugUnitTest"
    assert full.count("--tests=ReplyNotificationsTest") == full.count("--tests=SettingsViewModelTest") == 1
    assert "--tests=OldTest" not in full
    assert "--tests=AppScreenshotTest" not in full


def test_daily_conversation_regressions_share_full_run_with_phone_and_backup(impact, tasks, tmp_path):
    """混合改动合并 Full 筛选，Play 仍只校验涉及的变体行为。"""
    sources = [
        "conversations/MirrorEventProjection.kt",
        "phone/screen/ScreenTreeReader.kt",
        "settings/backup/SettingsBackupAuthorizationWrites.kt",
    ]
    paths = [f"apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/{source}" for source in sources]
    assert all((REPO_ROOT / path).is_file() for path in paths)
    plan = impact.classify([("M", path) for path in paths])
    flags = dict(line.split("=", 1) for line in impact.to_github_output(plan).splitlines())

    full, play = run_app_lane(tmp_path, flags)

    assert [full[0], play[0]] == [":app:testFullDebugUnitTest", ":app:testPlayDebugUnitTest"]
    for name in tasks.read_regression_sections()["phone"] + [
        "CrossAgentTimelineContractTest", "MirrorStreamingPersistenceTest", "SettingsBackupCoordinatorTest",
    ]:
        assert full.count(f"--tests={name}") == 1
    assert [arg for arg in play if arg.startswith("--tests=")] == tasks.play_args(["backup"], targeted=True)[1:]


def test_daily_app_selection_follows_registered_class_even_without_test_suffix(impact, tmp_path, monkeypatch):
    path = "apps/android/app/src/test/kotlin/Workbench.kt"
    (tmp_path / path).parent.mkdir(parents=True)
    (tmp_path / path).write_text("class WorkbenchScenarios {}\nclass Helper {}", encoding="utf-8")
    monkeypatch.setattr(impact, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(impact.impact_android, "read_regression_sections", lambda: {"core": ["WorkbenchScenarios"]})
    assert impact.classify([("A", path)])["app_tests"] == ["WorkbenchScenarios"]


def test_daily_conversation_planner_rejects_unregistered_regression(tasks, monkeypatch, tmp_path):
    """关键类从回归清单移除时，任务规划应立即报错。"""
    manifest = tmp_path / "app-regression.txt"
    manifest.write_text("[core]\nCrossAgentTimelineContractTest\n", encoding="utf-8")
    monkeypatch.setattr(tasks, "REGRESSION_MANIFEST", manifest)

    with pytest.raises(SystemExit, match="MirrorStreamingPersistenceTest"):
        tasks.app_compile_args(["conversations"])


def test_daily_streaming_selection_preserves_full_regression_scope(impact, tasks):
    path = "apps/android/app/src/test/kotlin/com/openandroidintelligence/mobile/MirrorStreamingPersistenceTest.kt"
    full_plan = impact.classify([("M", path)], allow_app_regressions=True)
    assert full_plan["app_sections"] == {"core"}
    assert tasks.pr_args_for_sections(sorted(full_plan["app_sections"])) == tasks.pr_args_for_sections(["core"])
    assert full_plan["app_checks"] == []
    assert load_runner().android_app_sections([path]) == ["core"]
