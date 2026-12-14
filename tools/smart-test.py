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


def analyze_impact(changed_files: list[str]) -> dict[str, bool]:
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
        "affects_remote": bool(lanes["remote"]),
        "affects_phone_mcp": bool(lanes["remote"]),
        "affects_plugins": any(path.startswith(("plugins/", "plugin-tooling/")) for path in changed_files) or full,
        "affects_android_control": bool(lanes["android-device"]),
        "affects_android_kernel": bool(lanes["android-platform"]),
        "affects_android_conversation": bool(lanes["android-conversation"]),
        "affects_android_gateway": bool(lanes["android-gateway"]),
        "affects_android_notifications": bool(lanes["android-notifications"]),
        "affects_android_app": bool(lanes["android-app"]),
        "affects_android_settings": "settings" in plan["app_sections"],
    }

def run_command(cmd: list[str], cwd: Path | None = None, env: dict[str, str] | None = None) -> int:
    cmd_str = " ".join(cmd)
    print(f"\n[EXEC] {cmd_str} (cwd: {cwd or REPO_ROOT})")
    merged_env = os.environ.copy()
    if env:
        merged_env.update(env)
    res = subprocess.run(cmd, cwd=cwd or REPO_ROOT, env=merged_env)
    return res.returncode


# 旧的布尔影响标记到 CI lane 的映射。保留这层映射是为了不改变
# analyze_impact 的既有语义（以及据此写成的回归测试），同时让真正的
# 任务清单只存在一份。
IMPACT_TO_ANDROID_LANES = (
    ("affects_android_control", "android-device"),
    ("affects_android_kernel", "android-platform"),
    ("affects_android_notifications", "android-notifications"),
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
    level: str, impact: dict[str, bool], app_sections: list[str] | None = None
) -> list[list[str]]:
    """Gradle invocations to run, in order.

    Gradle binds `--tests` to the last Test task named before it, so a filtered
    task must be alone in its invocation. Module tasks (unfiltered) can share
    one invocation; the filtered app task cannot share with anything.

    The forbidden-surface gate is scheduled for every non-`full` level,
    independently of which lanes were selected: it is the repository's core
    safety check and must not disappear just because a change happened to be
    app-only or module-only.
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
        # Same section selection CI uses, so local PR admission and the PR gate
        # test the same classes. A full-required change widens to every section.
        invocations.append(planner.pr_args_for_sections(None if full_required else app_sections))

    return invocations


def _static_checks(level: str, impact: dict[str, bool]):
    yield "阶段 1: 静态安全与契约门禁", ["npm", "run", "lock:check"]
    has_android_impact = impact.get("is_full_required") or any(
        value for key, value in impact.items() if key.startswith("affects_android_")
    )
    if not has_android_impact and level != "full":
        return
    yield "阶段 1.1: 源码级硬编码中文扫描", [sys.executable, "tools/check_hardcoded_chinese.py"]
    if level in ("pr", "full"):
        yield "阶段 1.2: XML 资源完整性校验", [sys.executable, "tools/test_string_resources_integrity.py"]


def _component_checks(level: str, impact: dict[str, bool]):
    if impact["affects_plugins"] or level == "full":
        yield "插件工具与清单回归", ["npm", "test", "--prefix", "plugin-tooling"]
    if impact.get("affects_phone_mcp") or level == "full":
        # 快速反馈不编译 Android，PR 和全量验证包含 Kotlin 门面互通。
        phone_mcp_task = "test:phone-mcp:unit" if level == "fast" else "test:phone-mcp"
        yield "手机 MCP 官方 SDK 与桥接回归", ["npm", "run", phone_mcp_task]
    if impact.get("affects_configuration") or level == "full":
        yield "CI 规划与门禁自身回归", [
            sys.executable, "-m", "pytest", "-q", "-p", "no:cacheprovider",
            "tools/test_smart_test.py", "tools/test_ci_planning.py", "tools/test_ci_android_planning.py",
            "tools/test_ci_workflow_wiring.py", "tools/test_android_ui_checks.py", "tools/test_android_jvm_reuse.py",
            "tools/test_android_app_performance.py", "tools/test_download_latest_apk.py",
            "tools/test_check_hardcoded_chinese.py",
            "tools/test_check_hardcoded_chinese_assertions.py", "tools/test_check_hardcoded_chinese_syntax.py",
            "tools/test_test_string_resources_integrity.py", "tools/test_verify_pr_source.py",
        ]
    if impact.get("affects_remote") or level == "full":
        # 固定 ACP 投影观察独立于旧 Core，不作为后台委派放行门禁。
        yield "固定 ACP 投影关闭风险观察", ["npm", "run", "test:remote"]
        yield "固定 Remote 服务端回归", ["npm", "test", "--prefix", "tools/remote-server"]


def _run_android_checks(level: str, impact: dict[str, bool], app_sections: list[str] | None) -> int:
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
    level: str, impact: dict[str, bool], app_sections: list[str] | None = None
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
