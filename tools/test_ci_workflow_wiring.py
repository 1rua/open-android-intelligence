"""验证 GitHub Actions 如何消费任务计划并保留发布门禁。"""

import shlex

import pytest
import yaml
from ci_planning_test_support import REPO_ROOT
from ci_planning_test_support import impact as impact
from ci_planning_test_support import tasks as tasks


def _android_sdk_packages(steps):
    sdk_steps = []
    for step in steps:
        if step.get("if"):
            continue
        if step.get("uses") == "./.github/actions/android-sdk":
            action = REPO_ROOT / ".github/actions/android-sdk/action.yml"
            sdk_steps.extend(yaml.safe_load(action.read_text(encoding="utf-8"))["runs"]["steps"])
        else:
            sdk_steps.append(step)
    return {
        package
        for step in sdk_steps
        if not step.get("if") and step.get("uses", "").startswith("android-actions/setup-android@")
        for package in step.get("with", {}).get("packages", "").split()
    }


@pytest.mark.parametrize(("workflow", "job"), [
    (".github/actions/android-lane/action.yml", None),
    (".github/workflows/remote-client.yml", "android-preflight"),
    (".github/workflows/ci.yml", "android"),
    (".github/workflows/android-apk.yml", "apk"),
    (".github/workflows/dev-release.yml", "build-and-publish"),
    (".github/workflows/release.yml", "build-stable-apk"),
])
def test_android_build_prepares_required_sdk_before_gradle(workflow, job):
    config = yaml.safe_load((REPO_ROOT / workflow).read_text(encoding="utf-8"))
    steps = config["jobs"][job]["steps"] if job else config["runs"]["steps"]
    build = next(i for i, step in enumerate(steps)
                 if any(tool in step.get("run", "") for tool in ("./gradlew", "build_distribution_apk.sh")))
    packages = _android_sdk_packages(steps[:build])
    assert {"platform-tools", "platforms;android-37.1", "build-tools;36.0.0"} <= packages


def test_ci_workflow_gates_each_lane_on_its_own_output():
    workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8")
    )
    jobs = workflow["jobs"]
    assert "changes" in jobs
    # 汇总门禁需要处理被取消的任务，普通标签空事件除外。
    gate_if = jobs["gate"].get("if") or ""
    assert gate_if.startswith("always()")
    for name, job in jobs.items():
        if not name.startswith("android-") or name == "android-preflight":
            continue
        condition = job.get("if") or ""
        assert "needs.changes.outputs." in condition, name


def test_ci_gate_depends_on_every_android_prerequisite():
    """汇总门禁直接依赖所有工作，避免后续任务跳过掩盖失败。"""
    jobs = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8")
    )["jobs"]
    gate_needs = set(jobs["gate"]["needs"])
    assert gate_needs == set(jobs) - {"gate"}
    assert "android-preflight" in gate_needs
    assert "android-app-compile" in gate_needs
    assert "changes" in gate_needs


def test_android_preflight_executes_i18n_gates_and_fast_tests_the_checkers():
    """PR 实际执行的预检须调用文案门禁，快速通道同时验证门禁自身的回归。"""
    jobs = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8")
    )["jobs"]
    preflight_commands = [
        shlex.split(line)
        for step in jobs["android-preflight"]["steps"]
        for line in step.get("run", "").splitlines()
    ]
    for script in ("tools/check_hardcoded_chinese.py", "tools/test_string_resources_integrity.py"):
        assert ["python3", script] in preflight_commands

    fast_arguments = shlex.split("\n".join(step.get("run", "") for step in jobs["fast"]["steps"]))
    assert "tools/test_check_hardcoded_chinese.py" in fast_arguments
    assert "tools/test_test_string_resources_integrity.py" in fast_arguments


def test_app_lanes_receive_variant_checks_and_daily_phone_sections():
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())["jobs"]
    action = yaml.safe_load((REPO_ROOT / ".github/actions/android-lane/action.yml").read_text())
    assert "app-checks" in action["inputs"]
    assert jobs["changes"]["outputs"]["app_checks"] == "${{ steps.impact.outputs.app_checks }}"
    assert jobs["changes"]["outputs"]["app_tests"] == "${{ steps.impact.outputs.app_tests }}"
    for job in ("android-app-compile", "android-app", "android-play"):
        step = next(step for step in jobs[job]["steps"] if step.get("uses") == "./.github/actions/android-lane")
        assert step["with"]["app-checks"] == "${{ needs.changes.outputs.app_checks }}"
        if job == "android-app-compile":
            assert step["with"]["app-tests"] == "${{ needs.changes.outputs.app_tests }}"
        if job != "android-play":
            assert step["with"]["app-sections"] == "${{ needs.changes.outputs.app_sections }}"


def test_daily_full_and_play_share_enough_time_and_keep_process_isolation():
    job = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())["jobs"]["android-app-compile"]
    step = next(step for step in job["steps"] if step.get("uses") == "./.github/actions/android-lane")
    # 两次 Gradle 调用共用时限。并行执行两个独立进程，不复用不同测试类的状态。
    assert job["timeout-minutes"] >= 25
    assert step["with"]["test-parallel-forks"] == "2"


def test_variant_checks_prepare_the_remote_runtime_even_without_phone_section(impact, tasks):
    action = yaml.safe_load((REPO_ROOT / ".github/actions/android-lane/action.yml").read_text())
    # RemoteRuntimePhoneTest 在两个变体都经 Node 启动固定回环端，待命入口可能仅命中 core。
    steps = action["runs"]["steps"]
    setup = next(step for step in steps if "setup-node@" in step.get("uses", ""))
    assert impact.impact_android.VARIANT_HINTS.keys() == tasks.VARIANT_TESTS.keys()
    for group, names in tasks.VARIANT_TESTS.items():
        if "RemoteRuntimePhoneTest" in names:
            assert f"|| contains(inputs.app-checks, '{group}')" in setup["if"]
    install = next(step for step in steps if "npm ci --prefix tools/remote-server" in step.get("run", ""))
    assert "npm ci --prefix tools/remote-interop" in install["run"]
    assert install["if"] == f"steps.{setup['id']}.outcome == 'success'"


def test_release_workflows_decouple_dev_preview_and_keep_stable_gate():
    dev_workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/dev-release.yml").read_text(encoding="utf-8")
    )
    dev_jobs = dev_workflow["jobs"]
    assert "verify-ci" not in dev_jobs
    assert dev_workflow["concurrency"] == {
        "group": "dev-release",
        "cancel-in-progress": True,
    }
    assert "build-and-publish" in dev_jobs
    assert "verify-ci" not in (dev_jobs["build-and-publish"].get("needs") or [])

    stable_jobs = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/release.yml").read_text(encoding="utf-8")
    )["jobs"]
    verify = stable_jobs["verify-ci"]
    # 独立的门禁任务允许构建并行推进。
    assert verify["uses"].endswith("release-gate.yml")
    assert verify["with"]["required-workflow"] == "ci.yml"
    publish = next(job for job_name, job in stable_jobs.items() if job_name.startswith("publish"))
    assert "verify-ci" in publish["needs"]


def test_android_ci_caches_robolectric_runtime_jars():
    action = yaml.safe_load(
        (REPO_ROOT / ".github/actions/android-lane/action.yml").read_text(encoding="utf-8")
    )
    lane_cache_steps = [
        step for step in action["runs"]["steps"]
        if step.get("uses", "").startswith("actions/cache@")
        and "~/.m2/repository/org/robolectric" in ((step.get("with") or {}).get("path") or "")
    ]
    assert len(lane_cache_steps) == 1
    cache_with = lane_cache_steps[0]["with"]
    assert "apps/android/.gradle/robolectric-home/.m2/repository/org/robolectric" in cache_with["path"]
    assert "robolectric-${{ runner.os }}-${{ inputs.lane }}-" in cache_with["key"]
    assert "apps/android/**/build.gradle.kts" in cache_with["key"]

    ci_workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
    )
    ci_cache_steps = [
        step for step in ci_workflow["jobs"]["android"]["steps"]
        if step.get("uses", "").startswith("actions/cache@")
        and "~/.m2/repository/org/robolectric" in ((step.get("with") or {}).get("path") or "")
    ]
    assert len(ci_cache_steps) == 1
    assert "apps/android/.gradle/robolectric-home/.m2/repository/org/robolectric" in ci_cache_steps[0]["with"]["path"]


def test_ci_workflow_keeps_configuration_cache_and_parallel_forks():
    properties = (REPO_ROOT / "apps/android/gradle.properties").read_text(encoding="utf-8")
    assert "org.gradle.configuration-cache=true" in properties


def test_retired_service_jobs_cannot_reenter_the_current_workflow():
    workflow = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())
    jobs = workflow["jobs"]
    assert not {"core", "hermes-native", "dsh"} & jobs.keys()
    assert "remote" in jobs
    assert jobs["gate"]["name"] == "CI Gate"
    assert "remote-sources" in jobs["gate"]["needs"]


def test_release_gate_defaults_to_current_remote_workflow():
    source = (REPO_ROOT / ".github/workflows/release-gate.yml").read_text()
    assert "default: remote-client.yml" in source
    assert "inputs.required-workflow || 'remote-client.yml'" in source
    assert "head_sha={sha}" in source
    assert 'endswith("/" + workflow_file)' in source


@pytest.mark.parametrize("status", ["A", "M", "D"])
@pytest.mark.parametrize("filename", ["webrtc-native-and-third-party.txt", "webrtc-LICENSE.txt", "说明.txt"])
def test_remote_license_assets_always_execute_source_integrity_gate(impact, status, filename):
    path = "apps/android/gateway-client/src/main/assets/licenses/remote/" + filename
    result = impact.classify([(status, path)])
    assert result["lanes"]["fast"]
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())["jobs"]
    assert "runs_fast" in jobs["remote-sources"]["if"]
    commands = "\n".join(step.get("run", "") for step in jobs["remote-sources"]["steps"])
    assert "npm run lock:check" in commands


def test_full_ci_preserves_android_release_tool_regressions():
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/ci.yml").read_text())["jobs"]
    commands = "\n".join(step.get("run", "") for job in jobs.values() for step in job.get("steps", []))
    for filename in ("test_app_release_metadata.py", "test_extract_package_version.py",
                     "test_prepare_release_notes.py",
                     "test_sync_release_tag.py", "test_distribution_apk.py"):
        assert f"unittest discover -s apps/android/tools -p '{filename}'" in commands


def test_pr_fast_gate_runs_measurement_and_prepares_sdk_for_distribution_tests():
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())["jobs"]
    assert "runs_distribution" in jobs["changes"]["outputs"]
    steps = jobs["fast"]["steps"]
    assert any("npm test" in step.get("run", "").splitlines() for step in steps)
    selected = [step for step in steps if step.get("if") == "needs.changes.outputs.runs_distribution == 'true'"]
    tests = next(i for i, step in enumerate(selected) if "test_distribution_apk.py" in step.get("run", ""))
    assert any(step.get("uses", "").startswith("actions/setup-java@") for step in selected[:tests])
    assert any(step.get("uses") == "./.github/actions/android-sdk" for step in selected[:tests])
    assert "OAI_RELEASE_" not in str(selected)


@pytest.mark.parametrize("root_kind", ["default", "relative", "absolute"])
def test_installed_node_runtime_requires_no_archive_npm_or_network(tmp_path, impact, root_kind):
    import os
    import platform
    import shutil
    import subprocess

    if platform.system() != "Linux" or platform.machine() != "x86_64":
        pytest.skip("仅 Linux x64 使用固定工具链")
    script = tmp_path / "tools/run-node24"
    script.parent.mkdir()
    shutil.copy(REPO_ROOT / "tools/run-node24", script)
    # 空目录仅执行离线检查，不能触发下载。模拟已安装的单个 Node 二进制并检查退出码透传。
    for downloader in ("curl", "wget"):
        stub = script.parent / downloader
        stub.write_text("#!/bin/sh\nexit 53\n")
        stub.chmod(0o700)
    env = {**os.environ, "PATH": str(script.parent) + os.pathsep + os.environ["PATH"]}
    env.pop("OAI_TOOLCHAINS_ROOT", None)
    toolchains = tmp_path / (".toolchains" if root_kind == "default" else "shared toolchains")
    # 相对的共享目录仍以仓库根目录为基准，即使从子目录调用脚本。
    if root_kind == "relative":
        env["OAI_TOOLCHAINS_ROOT"] = toolchains.name
    elif root_kind == "absolute":
        env["OAI_TOOLCHAINS_ROOT"] = str(toolchains)
    args = ["bash", script, "--installed", "node", "--test"]
    missing = subprocess.run(args, capture_output=True, text=True, env=env, cwd=script.parent)
    assert missing.returncode != 0 and "24.18.0" in missing.stderr
    assert not toolchains.exists()
    node = toolchains / "node-v24.18.0-linux-x64/bin/node"
    node.parent.mkdir(parents=True)
    node.write_text('#!/bin/sh\nif [ "$1" = "--version" ]; then echo v24.18.0; else exit 37; fi\n')
    node.chmod(0o700)
    assert subprocess.run(args, env=env, cwd=script.parent).returncode == 37
    assert impact.classify([("M", "tools/run-node24")])["lanes"]["remote"]


def test_remote_ci_installs_isolated_dependencies_before_remote_tests():
    """互通与媒体探针从各自的锁文件解析依赖，不能依赖其它任务的安装结果。"""
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())["jobs"]
    commands = [
        shlex.split(line)
        for step in jobs["remote"]["steps"]
        if not step.get("if")
        for line in step.get("run", "").splitlines()
    ]
    before_tests = commands[:commands.index(["npm", "run", "test:remote"])]
    for directory in ("tools/remote-interop", "tools/remote-server"):
        assert any(cmd[:4] == ["npm", "ci", "--prefix", directory] for cmd in before_tests), directory


@pytest.mark.parametrize(("workflow", "job"), [
    ("remote-client", "remote"),
    ("ci", "gateway-and-protocol"),
])
def test_remote_ci_runs_phone_and_chat_checks(workflow, job):
    import json

    jobs = yaml.safe_load((REPO_ROOT / f".github/workflows/{workflow}.yml").read_text())["jobs"]
    commands = "\n".join(step.get("run", "") for step in jobs[job]["steps"])
    assert "npm run test:phone-skill" in commands
    assert "npm run test:remote" in commands
    scripts = json.loads((REPO_ROOT / "package.json").read_text())["scripts"]
    assert "phone-skill.test.mjs" in scripts["test:phone-skill"]
    assert "phone-profile.test.mjs" in scripts["test:phone-skill"]
    # 自动回归只允许加载替换了设备入口的测试，不执行真机命令。
    arguments = shlex.split(scripts["test:phone-skill"])
    assert "tools/remote/phone-device-smoke.test.mjs" in arguments
    assert "tools/remote/phone-device-smoke-evidence.test.mjs" in arguments
    assert "tools/remote/phone-device-smoke.mjs" not in arguments
    assert "tools/remote/phone-device-smoke.mjs" not in commands
    assert "media-source.test.mjs" in scripts["test:remote"]


def test_typecheck_excludes_only_pinned_typescript_and_keeps_probe_source():
    import json
    config = json.loads((REPO_ROOT / "tsconfig.json").read_text())
    assert config["include"] == ["tools/**/*.ts"]
    assert set(config["exclude"]) == {
        "tools/remote/fixtures/dsh-remote/**/*.ts",
        "tools/remote/fixtures/media-upstream/**/*.ts",
        "tools/remote-server/fixtures/**/*.ts",
        "tools/remote-interop/fixtures/**/*.ts",
        "tools/remote-interop/plugin-fixtures/**/*.ts",
        "tools/remote-interop/release-fixtures/**/*.ts",
    }


def test_remote_client_enables_app_performance_only_on_workflow_dispatch():
    workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8")
    )
    app_pr_step = next(
        step
        for step in workflow["jobs"]["android-app"]["steps"]
        if (step.get("with") or {}).get("lane") == "app-pr"
    )
    assert app_pr_step["with"]["app-performance"] == (
        "${{ github.event_name == 'workflow_dispatch' && 'true' || 'false' }}"
    )


def test_remote_client_concurrency_and_app_gate_wiring():
    workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8")
    )
    # 1. 并发策略：PR/全量标签变更立即取消旧运行，普通标签落入 label-noop 不打断进行中的 CI，push 不取消
    concurrency = workflow["concurrency"]
    assert "github.event.pull_request.number" in concurrency["group"]
    assert "label-noop-" in concurrency["group"]
    assert "github.run_id" in concurrency["group"]
    assert concurrency["cancel-in-progress"] == "${{ github.event_name == 'pull_request' }}"

    # 2. PR 事件需监听 labeled 与 unlabeled，且同时覆盖 release/* 分支
    triggers = workflow[True] if True in workflow else workflow["on"]
    pr_trigger = triggers["pull_request"]
    assert {"labeled", "unlabeled"} <= set(pr_trigger["types"])
    assert "release/*" in pr_trigger["branches"]
    assert "release/*" in triggers["push"]["branches"]

    # 3. changes 与 gate 屏蔽普通标签增删，避免浪费 runner 或干扰正在运行的 PR CI
    jobs = workflow["jobs"]
    assert "github.event.label.name" in (jobs["changes"].get("if") or "")
    assert "github.event.label.name" in (jobs["gate"].get("if") or "")
    assert (jobs["gate"].get("if") or "").startswith("always()")

    # 4. android-preflight 收敛为单一开关；fast 在 CI 侧并行覆盖 Android 变更
    assert jobs["android-preflight"]["if"].strip() == "needs.changes.outputs.runs_android_preflight == 'true'"
    assert "runs_android_preflight" in jobs["fast"]["if"]
    assert "runs_android_preflight" in jobs["remote-sources"]["if"]

    # 5. android-app-compile 兜底日常 PR 的 :app 编译
    assert "runs_android_app_compile" in jobs["changes"]["outputs"]
    compile_job = jobs["android-app-compile"]
    assert compile_job["if"].strip() == "needs.changes.outputs.runs_android_app_compile == 'true'"
    assert compile_job["needs"] == "changes"
    assert any((step.get("with") or {}).get("lane") == "app-compile" for step in compile_job["steps"])

    # 6. android-app / android-play 须双重受控于 runs_android_* 与 app_regressions_allowed
    assert "app_regressions_allowed" in jobs["changes"]["outputs"]
    assert "runs_android_preflight" in jobs["changes"]["outputs"]
    for job_id, run_flag in (("android-app", "runs_android_app"), ("android-play", "runs_android_play")):
        cond = jobs[job_id]["if"]
        assert f"needs.changes.outputs.{run_flag} == 'true'" in cond
        assert "needs.changes.outputs.app_regressions_allowed == 'true'" in cond

    # 7. 汇总状态检查名保持不变，避免破坏分支保护规则
    assert jobs["gate"]["name"] == "CI Gate"


def test_android_apk_workflow_does_not_duplicate_pr_branch_compilations():
    """日常 PR 分支推送不得再触发 android-apk.yml 整包 APK 编译，仅保留 main 与手动触发。"""
    workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/android-apk.yml").read_text(encoding="utf-8")
    )
    triggers = workflow[True] if True in workflow else workflow["on"]
    assert "pull_request" not in triggers
    assert triggers["push"] == {"branches": ["main"]}
    assert "workflow_dispatch" in triggers
    assert workflow["concurrency"]["cancel-in-progress"] == "${{ github.ref != 'refs/heads/main' }}"


def test_ci_skips_draft_prs_and_robolectric_cache_persists_on_failure():
    """Draft PR 跳过 main 级全量 ci.yml（转 Ready 时自动触发），且 Robolectric 缓存开启 save-always。"""
    ci_workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
    )
    triggers = ci_workflow[True] if True in ci_workflow else ci_workflow["on"]
    assert "ready_for_review" in set(triggers["pull_request"]["types"])
    for job_id in ("gateway-and-protocol", "android"):
        cond = ci_workflow["jobs"][job_id].get("if") or ""
        assert "github.event.pull_request.draft" in cond

    ci_cache_steps = [
        step for step in ci_workflow["jobs"]["android"]["steps"]
        if step.get("uses", "").startswith("actions/cache@")
        and "~/.m2/repository/org/robolectric" in ((step.get("with") or {}).get("path") or "")
    ]
    assert len(ci_cache_steps) == 1
    assert ci_cache_steps[0]["with"].get("save-always") is True

    action = yaml.safe_load(
        (REPO_ROOT / ".github/actions/android-lane/action.yml").read_text(encoding="utf-8")
    )
    lane_cache_steps = [
        step for step in action["runs"]["steps"]
        if step.get("uses", "").startswith("actions/cache@")
        and "~/.m2/repository/org/robolectric" in ((step.get("with") or {}).get("path") or "")
    ]
    assert len(lane_cache_steps) == 1
    assert lane_cache_steps[0]["with"].get("save-always") is True


@pytest.mark.parametrize(("workflow", "job", "variant"), [
    ("android-apk", "apk", "debug"),
    ("dev-release", "build-and-publish", "debug"),
    ("release", "build-stable-apk", "release"),
])
def test_only_verified_distribution_apks_reach_uploads(workflow, job, variant):
    """发布凭据只注入各自的步骤，上传必须经过统一的分发包检查。"""
    jobs = yaml.safe_load((REPO_ROOT / f".github/workflows/{workflow}.yml").read_text())["jobs"]
    steps = jobs[job]["steps"]
    build = next(i for i, s in enumerate(steps) if s.get("run") == f"bash apps/android/tools/build_distribution_apk.sh {variant}")
    assert not steps[build].get("if")
    assert "secrets.OAI_RELEASE_KEYSTORE_BASE64" in str(steps[build]["env"])
    assert "secrets.OAI_RELEASE_" not in str(steps[build + 1:])
    for config in jobs.values():
        for step in config.get("steps", []):
            if step.get("uses", "").startswith("actions/upload-artifact@"):
                assert step["with"]["compression-level"] == 9
                assert step["with"]["if-no-files-found"] == "error"
    upload = next(i for i, s in enumerate(steps) if s.get("uses", "").startswith("actions/upload-artifact@"))
    assert build < upload
    if variant == "debug":
        assert "release-assets/app-full-debug.apk" in steps[upload]["with"]["path"]
        assert "release-assets/oai-update.json" in steps[upload]["with"]["path"]
        assert "app_release_metadata.py manifest" in str(steps[build + 1:upload])
    else:
        verify = jobs["verify-stable-apk"]
        assert "distribution_apk.py verify --variant release" in str(verify)
        assert "secrets.OAI_RELEASE_" not in str(verify)
        assert "verify-stable-apk" in jobs["publish-stable"]["needs"]


def test_ordinary_android_ci_remains_independent_of_distribution():
    """常规回归无需启用真机分发参数。"""
    source = (REPO_ROOT / ".github/workflows/ci.yml").read_text()
    assert "./gradlew check :app:assembleFullDebug" in source
    assert "build_distribution_apk.sh" not in source
    assert "-Poai.distributionApk" not in source
    assert "secrets.OAI_RELEASE_" not in source


def test_android_ci_uses_google_central_mirror_without_changing_local_sources():
    """插件与应用均优先使用 Google Maven，只有 CI 在原站前查 Central 镜像。"""
    source = (REPO_ROOT / "apps/android/settings.gradle.kts").read_text()
    plugins, dependencies = source.split("dependencyResolutionManagement {")
    assert "RepositoriesMode.FAIL_ON_PROJECT_REPOS" in dependencies
    mirror = "https://maven-central.storage-download.googleapis.com/maven2/"
    for repositories in (plugins, dependencies):
        local, central = repositories.split("google()")
        assert 'val ci = providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)' in local
        assert "if (!ci)" in local and mirror not in local
        ci, fallback = central.split("mavenCentral()")
        assert ci.index("if (ci)") < ci.index(mirror) < ci.index("allowInsecureContinueWhenDisabled.set(true)")
        assert mirror not in fallback and "maven.aliyun.com" not in central
    assert source.count("allowInsecureContinueWhenDisabled") == 2
    assert "isAllowInsecureProtocol" not in source

    # 截图与普通模块的 Robolectric 都由测试进程自行解析运行时。
    build = (REPO_ROOT / "apps/android/build.gradle.kts").read_text(encoding="utf-8")
    tests = build.split("tasks.withType<Test>().configureEach {", 1)[1].split("\n    }", 1)[0]
    guard = 'if (providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)) {'
    assert guard in tests
    ci_tests = tests.split(guard, 1)[1].split("}", 1)[0]
    assert f'systemProperty("robolectric.dependency.repo.url", "{mirror.rstrip("/")}")' in ci_tests
