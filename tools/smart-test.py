#!/usr/bin/env python3
"""
智能增量测试与多级验证运行器 (Smart Incremental Test & Multi-Level Verification Runner)

支持策略等级:
  --level fast: 快速自测阶段 (只跑变更相关模块和轻量单元测试，针对 Agent 快速反馈设计)
  --level pr:   PR 合并前验证 (基于影响图分析，包含协议、安全性、网关与受影响模块)
  --level full: 全量回归与发布验证 (跑所有测试集与完整构建检查)
  --since <ref>: 对比基线 (默认自动检测 origin/dev 或 HEAD~1)
"""

from __future__ import annotations

import argparse
import importlib.util
import itertools
import os
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
Impact = dict[str, bool | list[str]]


def _load_ci_tool(name: str):
    path = Path(__file__).resolve().with_name("ci") / f"{name}.py"
    spec = importlib.util.spec_from_file_location(f"ci_{name}", path)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def get_git_diff_files(since_ref: str | None) -> list[str]:
    classifier = _load_ci_tool("impact")
    try:
        return sorted({path for _, path in classifier.local_changed_paths(REPO_ROOT, since_ref)})
    except classifier.GitInspectionError as error:
        print(f"警告: {error}，将回退为全量范围。", file=sys.stderr)
        return []


def analyze_impact(changed_files: list[str]) -> Impact:
    """本地与 CI 使用同一影响图，未知改动扩大范围且不再启动旧服务。"""
    classifier = _load_ci_tool("impact")
    plan = classifier.classify(
        [("M", path) for path in changed_files],
        allow_app_regressions=True,
    )
    lanes = plan["lanes"]
    full = bool(plan["full_required"])
    return {
        "is_full_required": full,
        "affects_security_or_contract": full,
        "affects_configuration": bool(lanes["fast"]),
        "affects_distribution": bool(lanes["distribution"]),
        "affects_remote": bool(lanes["remote"]),
        "affects_android_platform": bool(lanes["android-platform"]),
        "affects_android_conversation": bool(lanes["android-conversation"]),
        "affects_android_gateway": bool(lanes["android-gateway"]),
        "affects_android_storage": bool(lanes["android-storage"]),
        "affects_android_app": bool(lanes["android-app"]),
        "affects_android_settings": "settings" in plan["app_sections"],
        "app_checks": plan["app_checks"],
    }

def run_command(cmd: list[str], cwd: Path | None = None, env: dict[str, str] | None = None) -> int:
    cmd_str = " ".join(cmd)
    print(f"\n[EXEC] {cmd_str} (cwd: {cwd or REPO_ROOT})")
    merged_env = os.environ.copy()
    if env:
        merged_env.update(env)
    # 和单独运行 Android 任务共用一把锁，其他检查仍可并行。
    if cmd[0] == "./gradlew" and cwd == REPO_ROOT / "apps/android":
        cmd = ["bash", "tools/run-smart-test.sh", "gradle", *cmd[1:]]
        cwd = REPO_ROOT
    res = subprocess.run(cmd, cwd=cwd or REPO_ROOT, env=merged_env)
    return res.returncode


# 旧的布尔影响标记到 CI lane 的映射。保留这层映射是为了不改变
# analyze_impact 的既有语义（以及据此写成的回归测试），同时让真正的
# 任务清单只存在一份。
IMPACT_TO_ANDROID_LANES = (
    ("affects_android_platform", "android-platform"),
    ("affects_android_storage", "android-storage"),
    ("affects_android_conversation", "android-conversation"),
    ("affects_android_gateway", "android-gateway"),
)


def android_app_sections(changed_files: list[str]) -> list[str] | None:
    """App-test sections the local PR run should cover.

    Returns None (meaning "every section") whenever the shared classifier says
    the change is full-scope or cannot be classified — the local runner must not
    be more optimistic than CI.
    """
    result = _load_ci_tool("impact").classify(
        [("M", changed) for changed in changed_files],
        allow_app_regressions=True,
    )
    if result["full_required"]:
        return None
    sections = result.get("app_sections") or set()
    return sorted(sections)


def android_test_invocations(
    level: str, impact: Impact, app_sections: list[str] | None = None
) -> list[list[str]]:
    """依次运行安全检查、模块测试和 App 回归。

    所有级别都保留安全检查。每个带过滤条件的测试任务须单独执行，
    以免其他变体或不应收窄的模块测试套用同一过滤条件。
    """
    planner = _load_ci_tool("android_tasks")
    invocations: list[list[str]] = []

    if level == "full":
        module_tasks = planner.full_module_tasks()
        invocations.append(["noVpnSurfaceCheck"] + module_tasks)
        invocations.append([":app:testFullDebugUnitTest", ":app:testPlayDebugUnitTest"])
        return invocations

    if level == "fast":
        # 本地快速反馈只跑与编译无关的越权面门禁。
        return [["noVpnSurfaceCheck"]]

    # `is_full_required` (build config, contracts, security) means "the affected
    # module set cannot be narrowed": run every module suite plus the app suite,
    # rather than falling through to a gate-only invocation.
    full_required = bool(impact.get("is_full_required"))

    module_tasks: list[str] = []
    if full_required:
        module_tasks.extend(planner.full_module_tasks())
    else:
        for flag, lane in IMPACT_TO_ANDROID_LANES:
            if impact.get(flag):
                module_tasks.extend(planner.module_lane_args(lane))
    module_tasks = list(dict.fromkeys(module_tasks))

    # Always keep the safety gate, even when no module or app task is selected.
    invocations.append(["noVpnSurfaceCheck"] + module_tasks)

    if full_required or impact.get("affects_android_app") or impact.get("affects_android_settings"):
        # Full 原有范围保持不变，变体测试按类名去重。Play 使用单独的过滤任务。
        checks = impact.get("app_checks", [])
        invocations.append(planner.pr_args_for_sections(None if full_required else app_sections, checks=checks))
        if checks:
            invocations.append(planner.play_args(checks, targeted=True))

    return invocations


def _static_checks(level: str, impact: Impact):
    yield "阶段 1: 静态安全与契约门禁", ["npm", "run", "lock:check"]
    has_android_impact = impact.get("is_full_required") or any(
        value for key, value in impact.items() if key.startswith("affects_android_")
    )
    if not has_android_impact and level != "full":
        return
    yield "阶段 1.1: 源码级硬编码中文扫描", [sys.executable, "tools/check_hardcoded_chinese.py"]
    if level in ("pr", "full"):
        yield "阶段 1.2: XML 资源完整性校验", [sys.executable, "tools/test_string_resources_integrity.py"]


def _component_checks(level: str, impact: Impact):
    if impact.get("affects_remote") or level == "full":
        yield "手机 Skill 操作、配置和回传", ["npm", "run", "test:phone-skill"]
    if impact.get("affects_distribution") or level == "full":
        # 本地仅运行脚本与边界测试。完整临时 APK 由 CI 配置真实 SDK 后签名并验证。
        yield "分发签名脚本和包体边界", [
            sys.executable, "-m", "unittest", "discover", "-s", "apps/android/tools",
            "-p", "test_distribution_apk.py", "-k", "DistributionBoundaryTest", "-k", "DistributionScriptTest",
        ]
    if impact.get("affects_configuration") or level == "full":
        yield "根工具与安装包预算回归", ["npm", "test"]
        yield "CI 规划与门禁自身回归", [
            sys.executable, "-m", "pytest", "-q", "-p", "no:cacheprovider",
            "tools/test_smart_test.py", "tools/test_ci_planning.py", "tools/test_ci_android_planning.py",
            "tools/test_ci_workflow_wiring.py", "tools/test_android_ui_checks.py", "tools/test_android_jvm_reuse.py",
            "tools/test_android_app_performance.py", "tools/test_download_latest_apk.py",
            "tools/test_developer_quality.py", "tools/e2e/test_streaming_acceptance.py", "tools/e2e/test_real_agent.py",
            "tools/e2e/test_real_checks.py", "tools/e2e/test_real_process.py", "tools/e2e/test_login_keyboard.py",
            "tools/test_check_hardcoded_chinese.py",
            "tools/test_check_hardcoded_chinese_assertions.py", "tools/test_check_hardcoded_chinese_syntax.py",
            "tools/test_test_string_resources_integrity.py", "tools/test_verify_pr_source.py",
        ]
    if impact.get("affects_remote") or level == "full":
        # 固定 ACP 投影观察独立于旧 Core，不作为后台委派放行门禁。
        yield "固定 ACP 投影关闭风险观察", ["npm", "run", "test:remote"]
        yield "固定 Remote 服务端回归", ["npm", "test", "--prefix", "tools/remote-server"]


def _run_android_checks(level: str, impact: Impact, app_sections: list[str] | None) -> int:
    android_dir = REPO_ROOT / "apps/android"
    invocations = android_test_invocations(level, impact, app_sections)
    if not (android_dir / "gradlew").is_file():
        print("验证失败: 找不到 apps/android/gradlew，无法执行 Android 门禁。", file=sys.stderr)
        return 1
    for android_tasks in invocations:
        print(f"\n--- 阶段 4: Android 增量测试 [{len(android_tasks)} 个参数] ---")
        return_code = run_command(["./gradlew", *android_tasks], cwd=android_dir)
        if return_code != 0:
            return return_code
    return 0


def execute_strategy(
    level: str, impact: Impact, app_sections: list[str] | None = None
) -> int:
    print(f"=== 智能测试验证计划 [Level: {level.upper()}] ===")
    print(f"影响范围评估: {impact}")

    for heading, command in itertools.chain(_static_checks(level, impact), _component_checks(level, impact)):
        print(f"\n--- {heading} ---")
        return_code = run_command(command)
        if return_code != 0:
            return return_code

    return_code = _run_android_checks(level, impact, app_sections)
    if return_code != 0:
        return return_code
    print("\n✅ 所有阶段验证通过！")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="智能增量测试与多级验证运行器")
    parser.add_argument("--level", choices=["fast", "pr", "full"], default="pr", help="验证等级: fast(快速), pr(PR准入), full(全量)")
    parser.add_argument("--since", default=None, help="Git 对比基准 (默认自动检测)")
    args = parser.parse_args()

    changed_files = get_git_diff_files(args.since)
    print(f"检测到变更文件数量: {len(changed_files)}")
    for f in changed_files[:10]:
        print(f"  - {f}")
    if len(changed_files) > 10:
        print(f"  ... 及其余 {len(changed_files) - 10} 个文件")

    impact = analyze_impact(changed_files)
    # PR 级与 CI 取同一份域选择：CI 收窄到什么范围，本地就复现什么范围。
    sections = android_app_sections(changed_files) if args.level == "pr" else None
    return execute_strategy(args.level, impact, sections)


if __name__ == "__main__":
    sys.exit(main())
