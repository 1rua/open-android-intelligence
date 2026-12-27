#!/usr/bin/env python3
"""为 GitHub Actions 与本地增量测试选择回归通道。

使用 `--base origin/dev --head HEAD --github-output` 输出通道及 App 预检标记。
保留新增、删除与重命名两侧的路径。无法读取或分类的差异扩大至所有可运行的通道。
日常 PR 推迟耗时的 App/Play 回归，保留定向行为测试、其他相关通道和 App 编译。
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

# 直接执行和 importlib 按路径加载都能定位同目录的职责模块。
_CI_DIR = str(Path(__file__).resolve().parent)
if _CI_DIR not in sys.path:
    sys.path.insert(0, _CI_DIR)

import impact_android
import impact_git

REPO_ROOT = Path(__file__).resolve().parents[2]

# 保留 Python 调用者使用的影响图常量和函数。
ALL_APP_SECTIONS = impact_android.ALL_APP_SECTIONS
ANDROID_MODULE_LANES = impact_android.ANDROID_MODULE_LANES
APP_FEATURE_HINTS = impact_android.APP_FEATURE_HINTS
APP_SECTIONS = impact_android.APP_SECTIONS
MODULE_DEPENDENTS = impact_android.MODULE_DEPENDENTS
MODULE_LANE_TO_APP_SECTION = impact_android.MODULE_LANE_TO_APP_SECTION
app_section = impact_android.app_section
GitInspectionError = impact_git.GitInspectionError
local_changed_paths = impact_git.local_changed_paths

# Contract, protocol, auth, build-config and safety-gate paths.
# A match here widens the matrix to everything: these changes can invalidate any
# lane's assumptions, so narrowing by "which file changed" would be unsound.
SECURITY_OR_CONTRACT_PREFIXES = (
    "apps/android/gateway-client/src/main/kotlin/com/openandroidintelligence/gateway/remote/security/",
    "apps/android/gradle/mvp-forbidden-surfaces.gradle.kts",
    "apps/android/gradle/wrapper/",
    "apps/android/gradle.properties",
)
SECURITY_OR_CONTRACT_PATHS = {
    "apps/android/build.gradle.kts",
    "apps/android/settings.gradle.kts",
    "apps/android/gradle/libs.versions.toml",
    "apps/android/gradle/i18n-quality-gates.gradle.kts",
    "apps/android/tools/prepare_ci_gradle.sh",
    "apps/android/app/build.gradle.kts",
    "package.json",
    "package-lock.json",
    "tools/check-remote-sources.mjs",
    "tools/remote-source-integrity.ts",
    "tools/check-remote-sources.test.mjs",
    "apps/android/gateway-client/src/main/assets/licenses/remote/sources.json",
    "tools/smart-test.py",
    "tools/ci/impact.py",
    "tools/ci/impact_android.py",
    "tools/ci/impact_git.py",
    "tools/ci_planning_test_support.py",
    "tools/ci/android_tasks.py",
    "tools/ci/android_app_performance.py",
    "tools/ci/android_gradle_profile.py",
    "tools/ci/android_performance_sampler.py",
    "tools/test_android_app_performance.py",
    "tools/test_android_jvm_reuse.py",
    "tools/test_ci_android_planning.py",
    "tools/test_ci_planning.py",
    "tools/test_ci_workflow_wiring.py",
    "tools/test_smart_test.py",
    ".github/workflows/remote-client.yml",
    ".github/workflows/ci.yml",
    ".github/workflows/android-apk.yml",
    ".github/workflows/release-gate.yml",
    ".github/actions/android-lane/action.yml",
    ".github/actions/android-sdk/action.yml",
    "apps/android/ci/material-token-baseline.txt",
    "apps/android/ci/ui-source-sets.txt",
    "tools/ci/android_ui_checks.py",
    "tools/test_android_ui_checks.py",
    "apps/android/ci/app-regression.txt",
    "apps/android/ci/app-jvm-reuse.txt",
}

# 耗时的 App 全量回归与 Play 变体通道，仅在推送/合并到 main、dev（金丝雀预览发布）、
# release* 分支或 Git Tag、发版 PR、显式打标签或手动调度时放行。
APP_REGRESSION_LANES = ("android-app", "android-play")
FULL_CI_LABELS = frozenset({
    "run-full-ci",
    "full-regression",
    "full-ci",
    "release",
})
RELEASE_BRANCH_PREFIXES = ("release/", "release-")

# Lanes are the unit of CI scheduling. Each maps to one or more GitHub jobs.
LANES = (
    "fast",                   # 固定原文、工具与发布检查
    "distribution",           # 快速门禁中需要 Android SDK 的分发测试
    "remote",                 # 电脑 Skill、固定 ACP 与媒体原文回归
    "android-platform",       # 核心模型、设计系统和助理
    "android-storage",        # 本机加密存储
    "android-conversation",   # 对话、渲染和持久化
    "android-gateway",        # Remote 客户端传输与连接
    "android-app",            # full app unit tests (heaviest lane)
    "android-play",           # Play variant integration
)


def _normalize_branch_name(ref_or_branch: str | None) -> str:
    """去除 refs/heads/ 前缀并统一小写，保证分支/引用匹配对称。"""
    text = (ref_or_branch or "").strip()
    if text.lower().startswith("refs/heads/"):
        text = text[len("refs/heads/"):]
    return text.lower()


def should_run_app_regressions(
    *,
    event_name: str | None = None,
    ref: str | None = None,
    base_ref: str | None = None,
    head_ref: str | None = None,
    labels: list[str] | tuple[str, ...] | set[str] | None = None,
) -> bool:
    """判断当前触发上下文是否允许执行耗时的 Android App / Play 回归通道。

    仅在以下场景放行：
    1. 合并/推送到发布分支（main 稳定分支、dev 金丝雀预览发布分支、release/* / release-* 分支）或 Git Tag；
    2. 发版 PR（目标为 main 或 release/* / release-*，或源分支以 release/ / release- 开头）；
    3. PR 带有显式全量或发版标签（run-full-ci / full-regression / full-ci / release）；
    4. 手动触发（workflow_dispatch）。
    日常 PR 仍由轻量通道运行涉及的手机及变体行为测试。
    """
    event = (event_name or "").strip().lower()
    raw_ref = (ref or "").strip().lower()
    ref_branch = _normalize_branch_name(ref)
    base_branch = _normalize_branch_name(base_ref)
    head_branch = _normalize_branch_name(head_ref)
    normalized_labels = {
        label.strip().lower()
        for label in (labels or ())
        if isinstance(label, str) and label.strip()
    }

    is_release_push_ref = (
        ref_branch in {"main", "dev"}
        or ref_branch.startswith(RELEASE_BRANCH_PREFIXES)
        or raw_ref.startswith("refs/tags/")
    )
    is_release_or_labeled_pr = (
        base_branch == "main"
        or base_branch.startswith(RELEASE_BRANCH_PREFIXES)
        or head_branch.startswith(RELEASE_BRANCH_PREFIXES)
        or bool(normalized_labels & FULL_CI_LABELS)
    )

    if event == "workflow_dispatch":
        return True
    if event == "push":
        return is_release_push_ref
    if event == "pull_request":
        return is_release_or_labeled_pr
    if not event:
        return is_release_push_ref or is_release_or_labeled_pr
    return False


def _parse_labels_json(raw: str | None) -> list[str]:
    text = (raw or "").strip()
    if not text or text == "null":
        return []
    try:
        data = json.loads(text)
    except json.JSONDecodeError as exc:
        raise SystemExit(f"invalid --labels-json payload: {exc}") from exc
    if data is None:
        return []
    if not isinstance(data, list):
        raise SystemExit(
            f"invalid --labels-json payload: expected JSON array, got {type(data).__name__}"
        )
    return [item.strip() for item in data if isinstance(item, str) and item.strip()]


def _apply_app_regression_gate(
    result: dict[str, object], allow_app_regressions: bool
) -> dict[str, object]:
    lanes = result["lanes"]
    assert isinstance(lanes, dict)
    result["app_checks"] = impact_android.variant_checks(result["paths"], result["unknown"])
    if result["app_checks"]:
        # 分发工具原先只运行签名测试，同时补验实际构建开关和合并清单。
        lanes["android-app"] = lanes["android-play"] = True
    app_impacted = any(lanes[lane] for lane in APP_REGRESSION_LANES)
    result["app_impacted"] = app_impacted
    result["app_regressions_allowed"] = bool(allow_app_regressions)
    result["app_tests"] = [] if allow_app_regressions else impact_android.changed_app_tests(result["paths"], REPO_ROOT)
    if not allow_app_regressions:
        for lane in APP_REGRESSION_LANES:
            lanes[lane] = False
        # 仅给日常选测补充分组，本地 PR 和发布以回归清单为准。
        if impact_android.touches_conversation_regression(result["paths"]):
            result["app_sections"].add("conversations")
    # 当日常 PR 跳过重型 android-app 回归但改动影响 :app 时，启用轻量编译兜底，
    # 防止带 Kotlin 语法/签名错误的改动绿灯合入 dev 并打断预览发布。
    result["android_app_compile"] = bool(app_impacted and not lanes["android-app"])
    android_lane_active = any(
        enabled for name, enabled in lanes.items() if name.startswith("android-")
    )
    # 只要涉及任意 Android 模块或 app 改动（即使日常 PR 关闭了 App 大回归），
    # 安全预检（硬编码中文、资源完整性、禁用表面）仍必须执行。
    result["android_preflight"] = bool(
        result.get("android_preflight") or android_lane_active or app_impacted
    )
    return result


def changed_paths(base: str | None, head: str | None, staged: bool = False) -> list[tuple[str, str]]:
    return impact_git.changed_paths(REPO_ROOT, base, head, staged)


def empty_lanes() -> dict[str, bool]:
    return {lane: False for lane in LANES}


def classify(
    pairs: list[tuple[str, str]],
    *,
    allow_app_regressions: bool = False,
) -> dict[str, object]:
    lanes = empty_lanes()
    # App-test sections this diff touches. "core" is always included; the CI app
    # job runs [core] plus these sections so a UI copy change does not drag the
    # whole app regression set into the critical path.
    sections: set[str] = {"core"}
    result: dict[str, object] = {
        "lanes": lanes,
        "unknown": False,
        "full_required": False,
        "app_impacted": False,
        "app_regressions_allowed": bool(allow_app_regressions),
        "android_preflight": False,
        "android_app_compile": False,
        "app_sections": sections,
        "paths": sorted({path for _, path in pairs}),
    }
    if not pairs:
        # No diff information at all: never claim "nothing to test".
        result["unknown"] = True
        result["full_required"] = True
    else:
        # 先命中强制全量路径时仍检查其余文件，未知文件需要额外补齐两种变体。
        unclassified = []
        for status, path in pairs:
            if path in SECURITY_OR_CONTRACT_PATHS or path.startswith(SECURITY_OR_CONTRACT_PREFIXES):
                result["full_required"] = True
            elif not classify_path(status, path, lanes, sections):
                unclassified.append(path)
        if unclassified:
            result["unknown"] = True
            result["full_required"] = True
            result["unclassified_paths"] = unclassified

    if result["full_required"]:
        for lane in LANES:
            lanes[lane] = True
        result["app_sections"] = set(ALL_APP_SECTIONS)
    return _apply_app_regression_gate(result, allow_app_regressions)


def _is_document_path(path: str) -> bool:
    return path.startswith(("docs/", "tmp/")) or (
        path.endswith((".md", ".txt")) and not path.startswith("apps/android/app/src/test/")
    )


def _classify_remote_path(path: str, lanes: dict[str, bool]) -> bool:
    if path == "tools/run-node24":
        lanes["fast"] = lanes["remote"] = True
        return True
    if path.startswith("tools/remote-interop/"):
        lanes["android-gateway"] = True
    elif not path.startswith(("tools/remote/", "tools/remote-server/")):
        return False
    lanes["remote"] = True
    return True


def _phone_input(path: str, lanes: dict[str, bool], sections: set[str]) -> bool:
    if path.startswith("integrations/skills/oai-phone-control/"):
        lanes["remote"] = True
        if not path.endswith(".mjs"):
            return True
    elif path not in ("tools/remote-interop/phone-loopback.mjs", "tools/remote/shared-vm-loader.mjs") and not path.startswith((
        "tools/remote-interop/plugin-fixtures/", "tools/remote-interop/upstream-modules.",
        "tools/remote-server/fixtures/packages/protocol/",
    )):
        return False
    # JVM 互通直接运行脚本和固定上游。同一输入发生变化时重新选中这组 App 测试。
    lanes["remote"] = True
    if path.startswith("tools/remote-interop/"):
        lanes["android-gateway"] = True
    lanes["android-app"] = True
    sections.add("phone")
    return True


def classify_path(status: str, path: str, lanes: dict[str, bool], sections: set[str]) -> bool:
    """标记单个路径影响的通道，返回是否找到归属。"""
    # 许可和固定上游原文虽有 .txt/.md 扩展名，仍是必须逐字节验证的输入。
    if path.startswith("apps/android/gateway-client/src/main/assets/licenses/remote/"):
        lanes["fast"] = True
        return True
    # Skill 正文也是实际入口，修改参数说明时同步运行传输与配置回归。
    if _phone_input(path, lanes, sections):
        return True
    if _is_document_path(path):
        return True
    if _classify_remote_path(path, lanes):
        return True

    if path.startswith("apps/android/"):
        # 手机和电脑共享传输参数，两个入口均触发协议回归。
        if path.startswith("apps/android/gateway-client/") or "/phone/" in path:
            lanes["remote"] = True
        return classify_android(status, path, lanes, sections)

    # 根工程配置文件及非生产归档/端到端目录交由快速门禁验证，避免误判为 unknown 触发全量矩阵。
    if path in {
        ".gitignore",
        ".gitattributes",
        ".editorconfig",
        ".env.example",
        ".nvmrc",
        "Makefile",
        "pyproject.toml",
    } or path.startswith((".githooks/", "legacy/", "e2e/")):
        lanes["fast"] = True
        return True

    # 其余工具脚本（已排除前面处理的 tools/remote* 与安全/契约清单）触发快速门禁。
    if path.startswith("tools/") and path not in SECURITY_OR_CONTRACT_PATHS:
        lanes["fast"] = True
        return True

    return False


def classify_android(status: str, path: str, lanes: dict[str, bool], sections: set[str]) -> bool:
    return impact_android.classify_android(path, lanes, sections, REPO_ROOT)


def app_test_sections(path: str) -> set[str]:
    return impact_android.app_test_sections(path, REPO_ROOT)


def to_serializable(result: dict[str, object]) -> dict[str, object]:
    """JSON-safe copy: `app_sections` is an internal set, exported as a list."""
    copy = dict(result)
    sections = copy.get("app_sections")
    if isinstance(sections, set):
        copy["app_sections"] = sorted(sections)
    return copy


def to_github_output(result: dict[str, object]) -> str:
    lanes = result["lanes"]
    assert isinstance(lanes, dict)
    # GitHub job conditions cannot reference dashed output names reliably, so
    # lane ids are exported with underscores.
    lines = [
        f"runs_{lane.replace('-', '_')}={'true' if value else 'false'}"
        for lane, value in lanes.items()
    ]
    sections = result.get("app_sections") or set()
    assert isinstance(sections, set)
    lines.append("app_sections=" + ",".join(sorted(sections)))
    lines.append("app_checks=" + ",".join(result["app_checks"]))
    lines.append("app_tests=" + ",".join(result["app_tests"]))
    lines.append(
        f"runs_android_preflight={'true' if result.get('android_preflight') else 'false'}"
    )
    lines.append(
        f"runs_android_app_compile={'true' if result.get('android_app_compile') else 'false'}"
    )
    lines.append(
        f"app_regressions_allowed={'true' if result.get('app_regressions_allowed') else 'false'}"
    )
    lines.append(f"full_required={'true' if result['full_required'] else 'false'}")
    lines.append(f"unknown_diff={'true' if result['unknown'] else 'false'}")
    # Any lane, preflight, or compile check running means the aggregate gate has real work to wait for.
    any_lane = (
        any(lanes.values())
        or bool(result.get("android_preflight"))
        or bool(result.get("android_app_compile"))
    )
    lines.append(f"any_lane={'true' if any_lane else 'false'}")
    return "\n".join(lines)


def _parse_args(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Classify a diff into CI test lanes.")
    parser.add_argument("--base", default=None, help="Base ref/SHA (merge base used)")
    parser.add_argument("--head", default="HEAD", help="Head ref/SHA")
    parser.add_argument(
        "--unknown-diff",
        action="store_true",
        help="Treat diff as unavailable and expand to full lane matrix for current trigger context",
    )
    parser.add_argument(
        "--event",
        default=None,
        help="CI trigger event name (e.g. pull_request, push, workflow_dispatch)",
    )
    parser.add_argument("--ref", default=None, help="Git ref (e.g. refs/heads/main)")
    parser.add_argument("--base-ref", default=None, help="PR base branch name (e.g. dev, main)")
    parser.add_argument(
        "--head-ref",
        default=None,
        help="PR head branch name (e.g. feature/foo, release/1.0)",
    )
    parser.add_argument(
        "--labels-json",
        default=None,
        help="JSON array of PR label names",
    )
    parser.add_argument("--github-output", action="store_true", help="Emit GITHUB_OUTPUT lines")
    parser.add_argument("--json", action="store_true", help="Emit the raw classification")
    parser.add_argument("--json-out", default=None, help="Also write the classification to this path")
    return parser.parse_args(argv)


def _classify_arguments(args: argparse.Namespace) -> tuple[int, dict[str, object]]:
    labels = _parse_labels_json(args.labels_json)
    allow_app_regressions = should_run_app_regressions(
        event_name=args.event,
        ref=args.ref,
        base_ref=args.base_ref,
        head_ref=args.head_ref,
        labels=labels,
    )
    pairs = [] if args.unknown_diff else changed_paths(args.base, args.head)
    return len(pairs), classify(pairs, allow_app_regressions=allow_app_regressions)


def _print_summary(count: int, result: dict[str, object]) -> None:
    lanes = result["lanes"]
    assert isinstance(lanes, dict)
    print(f"changed files: {count}")
    for path in result["paths"]:
        print(f"  {path}")
    print("lanes:")
    for lane, value in lanes.items():
        print(f"  {lane}: {'yes' if value else 'no'}")
    print(f"app/play regressions allowed: {'yes' if result['app_regressions_allowed'] else 'no'}")
    if result["full_required"]:
        print("full matrix required: yes")
    if result["unknown"]:
        print("unclassified diff: yes (conservative full run)")


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    count, result = _classify_arguments(args)
    if args.json_out:
        Path(args.json_out).write_text(
            json.dumps(to_serializable(result), indent=2, sort_keys=True), encoding="utf-8"
        )
    if args.json:
        print(json.dumps(to_serializable(result), indent=2, sort_keys=True))
    if args.github_output:
        print(to_github_output(result))

    if not args.json and not args.github_output:
        _print_summary(count, result)
    return 0


if __name__ == "__main__":
    sys.exit(main())
