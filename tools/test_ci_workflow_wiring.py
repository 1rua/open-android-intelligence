"""验证 GitHub Actions 如何消费任务计划并保留发布门禁。"""

import shlex
import subprocess

import pytest
from ci_planning_test_support import REPO_ROOT
from ci_planning_test_support import impact as impact


def _android_sdk_packages(steps):
    import yaml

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
    import yaml

    config = yaml.safe_load((REPO_ROOT / workflow).read_text(encoding="utf-8"))
    steps = config["jobs"][job]["steps"] if job else config["runs"]["steps"]
    build = next(i for i, step in enumerate(steps)
                 if any(tool in step.get("run", "") for tool in ("./gradlew", "build_distribution_apk.sh")))
    packages = _android_sdk_packages(steps[:build])
    assert {"platform-tools", "platforms;android-37.1", "build-tools;36.0.0"} <= packages


def test_ci_workflow_gates_each_lane_on_its_own_output():
    import yaml

    workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8")
    )
    jobs = workflow["jobs"]
    assert "changes" in jobs
    # 汇总门禁需要处理被取消的任务，普通标签空事件除外。
    gate_if = jobs["gate"].get("if") or ""
    assert gate_if.startswith("always()")
    for name, job in jobs.items():
        if not name.startswith("android-") or name in {"android-setup", "android-preflight"}:
            continue
        condition = job.get("if") or ""
        assert "needs.changes.outputs." in condition, name


def test_ci_gate_depends_on_every_android_prerequisite():
    """汇总门禁直接依赖夹具构建，避免后续任务跳过掩盖构建失败。"""
    import yaml

    jobs = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8")
    )["jobs"]
    gate_needs = set(jobs["gate"]["needs"])
    assert "android-setup" in gate_needs
    assert "android-preflight" in gate_needs
    assert "android-app-compile" in gate_needs
    assert "changes" in gate_needs


def test_android_preflight_executes_i18n_gates_and_fast_tests_the_checkers():
    """PR 实际执行的预检须调用文案门禁，快速通道同时验证门禁自身的回归。"""
    import yaml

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


def test_clippy_policy_change_prepares_rust_before_lint(tmp_path):
    import yaml

    workflow = REPO_ROOT / ".github/workflows/remote-client.yml"
    quality = yaml.safe_load(workflow.read_text(encoding="utf-8"))["jobs"]["quality"]
    check = next(step["run"] for step in quality["steps"] if "QUALITY_BASE" in step.get("env", {}))
    policy = tmp_path / "tools/quality/clippy.toml"
    policy.parent.mkdir(parents=True)
    subprocess.run(["git", "init", "--quiet"], cwd=tmp_path, check=True)
    for limit in (4, 3):
        policy.write_text(f"excessive-nesting-threshold = {limit}\n", encoding="utf-8")
        subprocess.run(["git", "add", "--", str(policy.relative_to(tmp_path))], cwd=tmp_path, check=True)
        # 两个提交之间只有 Clippy 配置发生变化。
        commit = [
            "git", "-c", "user.name=CI Test", "-c", "user.email=ci@example.invalid", "-c", "core.hooksPath=.githooks",
            "commit", "--quiet", "-m", "测试: 调整 Clippy 规则",
        ]
        subprocess.run(commit, cwd=tmp_path, check=True)
    python = tmp_path / ".toolchains/code-quality/venv/bin/python"
    python.parent.mkdir(parents=True)
    python.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
    python.chmod(0o755)
    # 真实 Git 提交驱动工作流，仅替换工具安装与 lint 这两个外部步骤。
    setup = 'QUALITY_BASE=HEAD^\nrustup() { touch rust-ready; }\nnpm() { test -f rust-ready; }\n'
    result = subprocess.run(["bash", "-e", "-c", setup + check], cwd=tmp_path, capture_output=True, text=True, check=False)
    assert result.returncode == 0, result.stdout + result.stderr


def test_artifact_consumers_cannot_outlive_their_producer():
    """下载夹具的通道必须依赖其构建任务，并受相同开关控制。"""
    import yaml

    jobs = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/remote-client.yml").read_text(encoding="utf-8")
    )["jobs"]
    setup_condition = jobs["android-setup"]["if"]
    for name, job in jobs.items():
        uses_wasm = any(
            "needs.android-setup.outputs.wasm" in str((step.get("with") or {}).get("wasm-artifact", ""))
            for step in (job.get("steps") or [])
        )
        if uses_wasm:
            assert "android-setup" in (job.get("needs") or []), name
            # 消费者启用时，生产者也必须能被同一输出启用。
            import re as _re

            lane_outputs = set(_re.findall(r"needs\.changes\.outputs\.([a-z_]+)", job.get("if") or ""))
            producer_outputs = set(_re.findall(r"needs\.changes\.outputs\.([a-z_]+)", setup_condition))
            assert lane_outputs, f"{name} has no lane condition"
            assert lane_outputs <= producer_outputs, (
                f"{name} can run while android-setup is skipped: {lane_outputs - producer_outputs}"
            )


def test_release_workflows_decouple_dev_preview_and_keep_stable_gate():
    import yaml

    dev_workflow = yaml.safe_load(
        (REPO_ROOT / ".github/workflows/dev-release.yml").read_text(encoding="utf-8")
    )
    dev_jobs = dev_workflow["jobs"]
    assert "verify-ci" not in dev_jobs
    assert dev_workflow["concurrency"] == {
        "group": "dev-release",
        "cancel-in-progress": True,
    }
    assert "sign-plugin-packages" in dev_jobs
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
    import yaml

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
    import yaml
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
    import yaml
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())["jobs"]
    assert "runs_fast" in jobs["remote-sources"]["if"]
    commands = "\n".join(step.get("run", "") for step in jobs["remote-sources"]["steps"])
    assert "npm run lock:check" in commands


def test_full_ci_preserves_android_release_tool_regressions():
    import yaml
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/ci.yml").read_text())["jobs"]
    commands = "\n".join(step.get("run", "") for job in jobs.values() for step in job.get("steps", []))
    for filename in ("test_app_release_metadata.py", "test_extract_package_version.py",
                     "test_prepare_release_notes.py", "test_bundled_plugins.py",
                     "test_sync_release_tag.py", "test_distribution_apk.py"):
        assert f"unittest discover -s apps/android/tools -p '{filename}'" in commands


def test_remote_ci_installs_isolated_dependencies_before_remote_tests():
    """互通与媒体探针从各自的锁文件解析依赖，不能依赖其它任务的安装结果。"""
    import yaml

    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())["jobs"]
    commands = [
        shlex.split(line)
        for step in jobs["remote"]["steps"]
        if not step.get("if")
        for line in step.get("run", "").splitlines()
    ]
    before_tests = commands[:commands.index(["npm", "run", "test:remote"])]
    for directory in ("tools/remote-interop", "integrations/oai-android-mcp"):
        assert any(cmd[:4] == ["npm", "ci", "--prefix", directory] for cmd in before_tests), directory


def test_remote_ci_prepares_real_jvm_in_the_same_job_before_original_probe():
    import json

    import yaml
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/remote-client.yml").read_text())["jobs"]
    steps = jobs["remote"]["steps"]
    unit = next(i for i, step in enumerate(steps) if step.get("run") == "npm run test:phone-mcp:unit")
    media = next(i for i, step in enumerate(steps) if step.get("run") == "npm run test:remote")
    interop = next(i for i, step in enumerate(steps) if step.get("with", {}).get("lane") == "phone-mcp-interop")
    assert unit < interop and media < interop
    action = yaml.safe_load((REPO_ROOT / ".github/actions/android-lane/action.yml").read_text())
    action_steps = action["runs"]["steps"]
    setup = next(i for i, step in enumerate(action_steps) if step.get("uses", "").startswith("gradle/actions/setup-gradle@"))
    run = next(i for i, step in enumerate(action_steps) if "phone-mcp-interop.ts" in step.get("run", ""))
    assert setup < run
    assert any(step.get("with", {}).get("java-version") == "21" for step in action_steps[:run])
    assert "platform-tools" in _android_sdk_packages(action_steps[:run])
    scripts = json.loads((REPO_ROOT / "package.json").read_text())["scripts"]
    assert scripts["test:phone-mcp"] == "npm run test:phone-mcp:unit && npm run test:phone-mcp:interop"
    assert "media-source.test.mjs" in scripts["test:remote"]
    assert "phone-mcp-interop.test.mjs" in scripts["test:remote"]


def test_full_ci_original_tools_runs_in_android_job_after_current_checkout_build():
    import yaml
    jobs = yaml.safe_load((REPO_ROOT / ".github/workflows/ci.yml").read_text())["jobs"]
    node_commands = "\n".join(step.get("run", "") for step in jobs["gateway-and-protocol"]["steps"])
    assert "npm run test:phone-mcp:unit" in node_commands
    assert "npm run test:phone-mcp:interop" not in node_commands
    assert "npm run test:remote" in node_commands
    steps = jobs["android"]["steps"]
    build = next(i for i, step in enumerate(steps) if "./gradlew check " in step.get("run", ""))
    interop = next(i for i, step in enumerate(steps) if "npm run test:phone-mcp:interop" in step.get("run", ""))
    assert build < interop


def test_typecheck_excludes_only_pinned_typescript_and_keeps_probe_source():
    import json
    config = json.loads((REPO_ROOT / "tsconfig.json").read_text())
    assert config["include"] == ["tools/**/*.ts"]
    assert set(config["exclude"]) == {
        "tools/remote/fixtures/dsh-remote/**/*.ts",
        "tools/remote/fixtures/media-upstream/**/*.ts",
        "tools/remote-server/fixtures/**/*.ts",
        "tools/remote-interop/fixtures/**/*.ts",
        "tools/remote-interop/release-fixtures/**/*.ts",
    }


def test_remote_client_enables_app_performance_only_on_workflow_dispatch():
    import yaml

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
    import yaml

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

    # 5. android-app-compile 兜底日常 PR 的 :app 编译且不依赖 android-setup（WASM）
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
    import yaml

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
    import yaml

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
    import yaml

    jobs = yaml.safe_load((REPO_ROOT / f".github/workflows/{workflow}.yml").read_text())["jobs"]
    plugin_job = jobs["sign-plugin-packages"]
    assert "secrets.OAI_PLUGIN_SIGNING_KEY_BASE64" in str(plugin_job)
    assert "secrets.OAI_RELEASE_" not in str(plugin_job)
    steps = jobs[job]["steps"]
    assert "sign-plugin-packages" in jobs[job]["needs"]
    assert "secrets.OAI_PLUGIN_SIGNING_KEY_BASE64" not in str(steps)
    build = next(i for i, s in enumerate(steps) if s.get("run") == f"bash apps/android/tools/build_distribution_apk.sh {variant}")
    assert not steps[build].get("if")
    assert "secrets.OAI_RELEASE_KEYSTORE_BASE64" in str(steps[build]["env"])
    assert "secrets.OAI_RELEASE_" not in str(steps[build + 1:])
    for name, config in jobs.items():
        for step in config.get("steps", []):
            if step.get("uses", "").startswith("actions/upload-artifact@") and name != "sign-plugin-packages":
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
