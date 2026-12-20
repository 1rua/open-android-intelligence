"""验证 Git 差异读取、全仓通道选择和影响图命令行。"""

import subprocess

import pytest
from ci_planning_test_support import active_lanes
from ci_planning_test_support import impact as impact


@pytest.fixture
def git_repository(tmp_path, monkeypatch, impact):
    """用真实 Git 输出验证路径分隔，避免把转义规则写进桩数据。"""
    root = tmp_path / "repository"
    root.mkdir()

    def git(*arguments):
        return subprocess.run(
            ["git", "-C", str(root), *arguments],
            check=True,
            capture_output=True,
            text=True,
        ).stdout

    git("init", "--quiet")
    git("config", "user.name", "CI 规划测试")
    git("config", "user.email", "ci-planning@example.invalid")
    git("commit", "--quiet", "--allow-empty", "-m", "测试: 建立路径解析基线")
    monkeypatch.setattr(impact, "REPO_ROOT", root)
    return root, git


@pytest.mark.parametrize("path", [
    "docs/验证汇总.json",
    "docs/带 空格.json",
    "docs/带\t制表符.json",
    "docs/带\n换行.json",
    "docs/带\r回车.json",
    "docs/ 前后空白 .json",
])
def test_git_diff_preserves_document_paths(impact, git_repository, path):
    root, git = git_repository
    target = root / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text("{}\n", encoding="utf-8")
    git("add", "--", path)
    git("commit", "--quiet", "-m", "测试: 加入特殊名称文档")

    pairs = impact.changed_paths("HEAD^", "HEAD")

    assert pairs == [("A", path)]
    assert active_lanes(impact.classify(pairs)) == set()


@pytest.mark.parametrize("path", [
    "docs/未跟踪 验证.json",
    "docs/未跟踪\n验证.json",
    "docs/未跟踪\r验证.json",
    "docs/ 前后空白 .json",
])
def test_git_untracked_paths_are_preserved(impact, git_repository, path):
    root, _git = git_repository
    target = root / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text("{}\n", encoding="utf-8")

    assert impact.changed_paths(None, None) == [("A", path)]


def test_git_rename_preserves_both_path_owners(impact, git_repository):
    root, git = git_repository
    old_path = "apps/android/gateway-client/src/main/旧 客户端\n实现.kt"
    new_path = "docs/新 客户端\n实现.json"
    source = root / old_path
    source.parent.mkdir(parents=True, exist_ok=True)
    source.write_text("class 客户端\n", encoding="utf-8")
    git("add", "--", old_path)
    git("commit", "--quiet", "-m", "测试: 建立重命名来源")
    target = root / new_path
    target.parent.mkdir(parents=True, exist_ok=True)
    source.rename(target)
    git("add", "--all")
    git("commit", "--quiet", "-m", "测试: 重命名特殊路径")

    pairs = impact.changed_paths("HEAD^", "HEAD")

    assert pairs == [("D", old_path), ("A", new_path)]
    assert "android-gateway" in active_lanes(impact.classify(pairs))


def test_docs_only_change_runs_nothing(impact):
    result = impact.classify([("M", "docs/reviews/whatever.zh-CN.md")])
    assert result["full_required"] is False
    assert active_lanes(result) == set()


def non_app_lanes(impact):
    return set(impact.LANES) - set(impact.APP_REGRESSION_LANES)


def test_unclassifiable_path_forces_full_matrix(impact):
    pr_result = impact.classify([("M", "some-new-top-level-dir/thing.bin")])
    assert pr_result["unknown"] is True
    assert pr_result["full_required"] is True
    assert pr_result["app_regressions_allowed"] is False
    assert pr_result["android_preflight"] is True
    assert active_lanes(pr_result) == non_app_lanes(impact)

    full_result = impact.classify(
        [("M", "some-new-top-level-dir/thing.bin")],
        allow_app_regressions=True,
    )
    assert full_result["unknown"] is True
    assert full_result["full_required"] is True
    assert full_result["app_regressions_allowed"] is True
    assert active_lanes(full_result) == set(impact.LANES)


def test_empty_diff_is_treated_as_full_not_as_no_op(impact):
    pr_result = impact.classify([])
    assert pr_result["full_required"] is True
    assert pr_result["unknown"] is True
    assert active_lanes(pr_result) == non_app_lanes(impact)

    full_result = impact.classify([], allow_app_regressions=True)
    assert full_result["full_required"] is True
    assert full_result["unknown"] is True
    assert active_lanes(full_result) == set(impact.LANES)


@pytest.mark.parametrize("path", [
    "apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/security/Authority.kt",
    "apps/android/gradle.properties",
    "apps/android/build.gradle.kts",
    "apps/android/app/build.gradle.kts",
    "apps/android/gradle/mvp-forbidden-surfaces.gradle.kts",
    "apps/android/gradle/i18n-quality-gates.gradle.kts",
    "apps/android/tools/prepare_ci_gradle.sh",
    "package-lock.json",
    "tools/smart-test.py",
    "tools/ci/impact_android.py",
    "tools/ci/impact_git.py",
    "tools/ci_planning_test_support.py",
    "tools/test_ci_android_planning.py",
    "tools/test_ci_workflow_wiring.py",
    ".github/workflows/android-apk.yml",
    ".github/actions/android-lane/action.yml",
])
def test_security_and_build_config_paths_run_everything(impact, path):
    pr_result = impact.classify([("M", path)])
    assert pr_result["full_required"] is True
    assert pr_result["android_app_compile"] is True
    assert active_lanes(pr_result) == non_app_lanes(impact)

    full_result = impact.classify([("M", path)], allow_app_regressions=True)
    assert full_result["full_required"] is True
    assert full_result["android_app_compile"] is False
    assert active_lanes(full_result) == set(impact.LANES)


def test_core_security_paths_widen_the_matrix(impact):
    result = impact.classify([("M", "apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/security/AuthGate.kt")])
    assert result["full_required"] is True


def test_single_android_module_defers_app_and_play_on_daily_pr_and_enables_on_full_gate(impact):
    path = ("M", "apps/android/assistant-holder/src/main/Assistant.kt")

    pr_result = impact.classify([path])
    pr_lanes = active_lanes(pr_result)
    assert "android-platform" in pr_lanes
    assert "fast" not in pr_lanes
    assert pr_result["android_preflight"] is True
    assert pr_result["android_app_compile"] is True
    assert pr_result["app_impacted"] is True
    assert "android-app" not in pr_lanes
    assert "android-play" not in pr_lanes
    assert "android-gateway" not in pr_lanes

    full_result = impact.classify([path], allow_app_regressions=True)
    full_lanes = active_lanes(full_result)
    assert "android-platform" in full_lanes
    assert full_result["android_app_compile"] is False
    # 发版/主干场景保留完整 App 与 Play 变体回归，确保模块编入 APK 的集成行为仍被覆盖。
    assert {"android-app", "android-play"} <= full_lanes
    assert "android-gateway" not in full_lanes


def test_deleted_test_file_still_runs_its_lane(impact):
    pair = ("D", "apps/android/app/src/test/kotlin/com/x/GatewaySessionRefreshTest.kt")
    pr_result = impact.classify([pair])
    assert "fast" in active_lanes(pr_result)
    assert pr_result["android_preflight"] is True
    assert "android-app" not in active_lanes(pr_result)
    assert "android-play" not in active_lanes(pr_result)

    full_result = impact.classify([pair], allow_app_regressions=True)
    assert {"android-app", "android-play"} <= active_lanes(full_result)


def test_rename_counts_both_sides(impact):
    result = impact.classify([
        ("D", "integrations/skills/oai-phone-control/scripts/phone.mjs"),
        ("A", "tools/renamed.mjs"),
    ])
    lanes = active_lanes(result)
    assert "fast" in lanes
    assert "remote" in lanes
    assert "android-app" not in lanes
    assert "android-play" not in lanes


def test_unclassified_path_is_not_masked_by_a_classified_sibling(impact):
    """识别到一个已知文件后，仍需处理无法归类的可执行变更。"""
    result = impact.classify([
        ("M", "docs/foo.md"),
        ("M", "weird-new-dir/thing.bin"),
    ])
    assert result["full_required"] is True
    assert result["unknown"] is True
    assert result["unclassified_paths"] == ["weird-new-dir/thing.bin"]


def test_executable_manifests_are_not_documentation(impact):
    """回归清单和夹具要求会影响测试执行。"""
    for path in (
        "apps/android/ci/app-regression.txt",
        "tools/remote-source-integrity.ts",
    ):
        result = impact.classify([("M", path)])
        assert result["full_required"] is True, path


def test_android_performance_sampler_keeps_its_consumer_lanes(impact):
    changes = [("M", "tools/ci/android_performance_sampler.py")]
    pull_request = impact.classify(changes, allow_app_regressions=False)
    assert pull_request["full_required"] is True
    outputs = impact.to_github_output(pull_request)
    assert "runs_android_preflight=true" in outputs
    assert "runs_android_app_compile=true" in outputs

    full = impact.classify(changes, allow_app_regressions=True)
    assert {"android-app", "android-play"} <= active_lanes(full)


def test_gateway_change_runs_consumer_lanes(impact):
    """改动网关模块时，同时选择消费模块的回归。"""
    lanes = impact.classify([
        ("M", "apps/android/gateway-client/src/main/kotlin/x/Client.kt"),
    ])["lanes"]
    assert lanes["android-gateway"] is True
    assert lanes["android-conversation"] is True
    assert lanes["android-platform"] is True


def test_github_output_uses_underscore_names(impact):
    result = impact.classify([("M", "tools/remote/projection-scope.test.mjs")])
    output = impact.to_github_output(result)
    # 工作流使用下划线名称读取输出开关。
    assert "runs_remote=true" in output
    assert "runs_fast=false" in output
    for line in output.splitlines():
        assert "-" not in line.split("=", 1)[0], line


@pytest.mark.parametrize("path", [
    "tools/remote/projection-scope.test.mjs",
    "tools/remote/fixtures/dsh-remote/acp/virtual-harness.ts",
    "tools/remote/fixtures/dsh-remote/source.json",
    "tools/remote/media-source.test.mjs",
    "tools/remote/fixtures/media-upstream/source.json",
    "tools/remote/fixtures/media-upstream/LICENSE",
    "tools/remote/fixtures/media-upstream/packages/plugin/src/workspace-bridge.ts",
    "tools/remote/phone-skill.test.mjs",
    "tools/remote/phone-device-smoke.mjs",
    "tools/remote/phone-device-smoke.test.mjs",
    "tools/remote-interop/plugin-fixtures/dsh-remote/source.json",
    "tools/remote-interop/release-fixtures/source.json",
    "tools/remote-interop/harness-fixtures/source.json",
])
def test_acp_projection_observation_routes_to_remote_lane(impact, path):
    result = impact.classify([("M", path)])
    assert result["lanes"]["remote"]
    assert not result["unknown"]
    assert not result["full_required"]


def test_remote_android_fixture_routes_to_gateway_without_legacy_dsh(impact):
    result = impact.classify([("M", "apps/android/gateway-client/src/test/resources/dsh-remote/fixtures/crypto/v1/noise-ik.json")])
    assert result["lanes"]["android-gateway"]


@pytest.mark.parametrize("path", [
    "integrations/skills/oai-phone-control/SKILL.md",
    "integrations/skills/oai-phone-control/references/protocol-and-tools.md",
])
def test_phone_skill_instructions_route_to_remote(impact, path):
    result = impact.classify([("M", path)])
    assert active_lanes(result) == {"remote"}
    assert not result["full_required"]


@pytest.mark.parametrize("path", [
    "integrations/skills/oai-phone-control/scripts/phone.mjs",
    "integrations/skills/oai-phone-control/scripts/exchange.mjs",
    "tools/remote-interop/phone-loopback.mjs",
    "tools/remote-interop/plugin-fixtures/dsh-remote/loopback-host.ts",
])
def test_phone_inputs_run_node_and_app_interop(impact, path):
    result = impact.classify([("M", path)])
    assert result["lanes"]["remote"]
    assert result["android_app_compile"]
    assert "phone" in result["app_sections"]
    full = impact.classify([("M", path)], allow_app_regressions=True)
    assert full["lanes"]["android-app"]


@pytest.mark.parametrize("path", [
    "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/phone/transport/PhoneProtocol.kt",
    "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/phone/PhoneActions.kt",
])
def test_phone_jvm_inputs_trigger_skill_and_gateway(impact, path):
    for status in ("A", "M", "D"):
        result = impact.classify([(status, path)])
        assert {"android-gateway", "remote"} <= active_lanes(result)
        assert "phone" in result["app_sections"]
        assert result["android_app_compile"]
        full = impact.classify([(status, path)], allow_app_regressions=True)
        assert {"android-app", "android-play"} <= active_lanes(full)


@pytest.mark.parametrize("path", [
    ".gitignore",
    ".gitattributes",
    ".editorconfig",
    ".env.example",
    ".nvmrc",
    "Makefile",
    "pyproject.toml",
    ".githooks/pre-commit",
    "legacy/old_script.py",
    "e2e/smoke.spec.ts",
    "tools/check_hardcoded_chinese.py",
    "tools/kotlin_lex.py",
    "tools/test_check_hardcoded_chinese_assertions.py",
    "tools/test_check_hardcoded_chinese_syntax.py",
])
def test_repo_config_and_archived_paths_route_to_fast_lane(impact, path):
    result = impact.classify([("M", path)])
    assert result["unknown"] is False
    assert result["full_required"] is False
    assert active_lanes(result) == {"fast"}


@pytest.mark.parametrize(
    "kwargs, expected",
    [
        # 日常 feature/fix PR：关闭耗时 App/Play 大回归
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "feature/ui-fix", "labels": []}, False),
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "fix/crash", "labels": ["bug"]}, False),
        # dev 分支 push（合并后触发 dev-release.yml 金丝雀预览发布）：保留 App/Play 回归验证能力
        ({"event_name": "push", "ref": "refs/heads/dev"}, True),
        # 非发布分支 push（如临时分支）：关闭耗时大回归
        ({"event_name": "push", "ref": "refs/heads/feature/demo"}, False),
        # 无上下文默认调用（命令行模拟日常 PR）：默认关闭
        ({}, False),
        # 合并/推送到 main、release* 分支或 Git Tag：放行全量 App/Play 回归
        ({"event_name": "push", "ref": "refs/heads/main"}, True),
        ({"event_name": "push", "ref": "refs/heads/release/1.2.0"}, True),
        ({"event_name": "push", "ref": "refs/heads/Release-1.2"}, True),
        ({"event_name": "push", "ref": "refs/tags/v1.0.0"}, True),
        # 发版 PR（目标或源分支为 main / release/* / release-*，忽略 refs/heads/ 前缀与大小写）：放行
        ({"event_name": "pull_request", "base_ref": "main", "head_ref": "dev", "labels": []}, True),
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "release/1.2.0", "labels": []}, True),
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "refs/heads/Release/2.0", "labels": []}, True),
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "release-hotfix", "labels": []}, True),
        ({"event_name": "pull_request", "base_ref": "release/1.0", "head_ref": "fix/hotfix", "labels": []}, True),
        ({"event_name": "pull_request", "base_ref": "refs/heads/Release-1.0", "head_ref": "fix/hotfix", "labels": []}, True),
        # PR 显式打标签：放行（大小写不敏感）
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "feature/x", "labels": ["run-full-ci"]}, True),
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "feature/x", "labels": ["Full-Regression"]}, True),
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "feature/x", "labels": ["full-ci"]}, True),
        ({"event_name": "pull_request", "base_ref": "dev", "head_ref": "feature/x", "labels": ["release"]}, True),
        # 手动 workflow_dispatch：放行（供性能对照与手动全量验证）
        ({"event_name": "workflow_dispatch", "ref": "refs/heads/dev"}, True),
    ],
)
def test_app_regression_trigger_policy(impact, kwargs, expected):
    assert impact.should_run_app_regressions(**kwargs) is expected


@pytest.mark.parametrize(("trigger", "expected"), [
    pytest.param(
        ["--event", "pull_request", "--base-ref", "dev", "--head-ref", "feature/gateway-tweak"],
        {"runs_fast": "false", "runs_android_gateway": "true", "runs_android_preflight": "true",
         "runs_android_app_compile": "true", "runs_android_app": "false", "runs_android_play": "false",
         "app_regressions_allowed": "false"}, id="日常 PR",
    ),
    pytest.param(
        ["--event", "pull_request", "--base-ref", "dev", "--head-ref", "feature/gateway-tweak",
         "--labels-json", '["run-full-ci"]'],
        {"runs_android_app": "true", "runs_android_play": "true",
         "runs_android_app_compile": "false", "app_regressions_allowed": "true"}, id="全量标签",
    ),
    *[
        pytest.param(
            ["--event", "push", "--ref", f"refs/heads/{branch}", "--labels-json", "null"],
            {"runs_android_app": "true", "runs_android_play": "true",
             "runs_android_app_compile": "false", "app_regressions_allowed": "true"}, id=f"推送 {branch}",
        ) for branch in ("dev", "main")
    ],
    pytest.param(
        ["--unknown-diff", "--event", "pull_request", "--base-ref", "dev", "--head-ref", "feature/no-base"],
        {"full_required": "true", "unknown_diff": "true", "runs_android_preflight": "true",
         "runs_android_app_compile": "true", "runs_android_app": "false", "runs_android_play": "false"},
        id="PR 差异未知",
    ),
    pytest.param(
        ["--unknown-diff", "--event", "workflow_dispatch", "--ref", "refs/heads/dev", "--labels-json", "null"],
        {"full_required": "true", "runs_android_app": "true", "runs_android_play": "true",
         "runs_android_app_compile": "false", "app_regressions_allowed": "true"}, id="手动全量",
    ),
])
def test_impact_cli_selects_app_jobs_by_trigger(impact, git_repository, capsys, trigger, expected):
    root, git = git_repository
    path = "apps/android/gateway-client/src/main/kotlin/Client.kt"
    (root / path).parent.mkdir(parents=True)
    (root / path).write_text("class Client\n", encoding="utf-8")
    git("add", "--", path)
    git("commit", "--quiet", "-m", "测试: 模拟常规模块改动")

    assert impact.main(["--base", "HEAD^", "--head", "HEAD", "--github-output", *trigger]) == 0
    outputs = dict(line.split("=", 1) for line in capsys.readouterr().out.splitlines())
    assert {key: outputs[key] for key in expected} == expected


def test_impact_cli_expands_when_git_cannot_list_untracked_files(impact, git_repository, monkeypatch, capsys):
    root, git = git_repository
    (root / "README.md").write_text("仅有一项已知文档改动\n", encoding="utf-8")
    git("add", "--", "README.md")
    actual_run = subprocess.run

    def run(command, **kwargs):
        if command[1] == "ls-files":
            return subprocess.CompletedProcess(command, 128, stdout=b"", stderr="列表读取失败".encode())
        return actual_run(command, **kwargs)

    monkeypatch.setattr(subprocess, "run", run)
    assert impact.main(["--head", "HEAD", "--github-output"]) == 0
    output = capsys.readouterr()
    flags = dict(line.split("=", 1) for line in output.out.splitlines())
    assert flags["unknown_diff"] == flags["runs_android_app_compile"] == "true"
    assert "列表读取失败" in output.err


def test_app_only_daily_pr_still_runs_preflight_and_app_compile_without_polluting_fast(impact):
    """只改 app/ 主源码的日常 PR 关闭 App 大回归时，须跑安全预检与 :app 轻量编译，且不污染本地 fast 语义。"""
    result = impact.classify([
        ("M", "apps/android/app/src/main/kotlin/com/openandroidintelligence/mobile/RemoteRuntime.kt"),
    ])
    assert result["lanes"]["fast"] is False
    assert result["lanes"]["android-app"] is False
    assert result["lanes"]["android-play"] is False
    assert result["android_preflight"] is True
    assert result["android_app_compile"] is True
    output = impact.to_github_output(result)
    assert "runs_android_preflight=true" in output
    assert "runs_android_app_compile=true" in output
    assert "any_lane=true" in output


def test_sync_release_tag_changes_route_to_fast_gate(impact):
    for path in (
        "apps/android/tools/sync_release_tag.py",
        "apps/android/tools/test_sync_release_tag.py",
    ):
        result = impact.classify([("M", path)])
        assert result["lanes"]["fast"]
        assert not result["unknown"]
        assert not result["full_required"]


@pytest.mark.parametrize("name", [
    "measure-installed-apk.mjs", "measure-installed-apk.test.mjs", "InstalledApkStorageProbe.java",
    "build_distribution_apk.sh", "distribution_apk.py", "test_distribution_apk.py",
])
def test_package_tools_select_fast_gate_and_only_signing_tests_need_sdk(impact, name):
    result = impact.classify([("M", "apps/android/tools/" + name)])
    assert result["lanes"]["fast"]
    assert not result["full_required"]
    assert result["lanes"]["distribution"] == ("distribution_apk" in name)


def test_distribution_tests_also_cover_unknown_and_full_changes(impact):
    for paths in ([], [("M", "unknown-script")], [("M", ".github/workflows/remote-client.yml")]):
        assert "runs_distribution=true" in impact.to_github_output(impact.classify(paths))
