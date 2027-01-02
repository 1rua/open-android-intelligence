#!/usr/bin/env python3
"""
Turn a CI impact classification into Gradle arguments.

One place decides which Android tasks a lane runs, so a local `npm run test:pr`
and a CI job cannot drift apart.

    python3 tools/ci/android_tasks.py --group modules --impact-impact impact.json
    python3 tools/ci/android_tasks.py --group app-shard --shard shard-a
    python3 tools/ci/android_tasks.py --group play
    python3 tools/ci/android_tasks.py --group lint

Output is one shell-quoted argument per line; callers use `mapfile`/`xargs`.

每次只输出一个带过滤条件的测试任务，避免不同变体和模块误用相同过滤条件。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
REGRESSION_MANIFEST = REPO_ROOT / "apps/android/ci/app-regression.txt"
JVM_REUSE_MANIFEST = REPO_ROOT / "apps/android/ci/app-jvm-reuse.txt"
JVM_REUSE_GROUP_PREFIX = "com.openandroidintelligence.mobile.ci.ReusableAppTestGroup"

# Module tests grouped by lane. Keep in sync with impact.ANDROID_MODULE_LANES.
MODULE_TASKS = {
    "android-storage": [":encrypted-store:testDebugUnitTest"],
    "android-conversation": [
        ":conversation-domain:testDebugUnitTest",
        ":conversation-ui:testDebugUnitTest",
        ":conversation-data:testDebugUnitTest",
    ],
    "android-gateway": [":gateway-client:testDebugUnitTest"],
    "android-platform": [
        ":core-model:testDebugUnitTest",
        ":assistant-holder:testDebugUnitTest",
        ":ui-resources:testDebugUnitTest",
        ":design-system:testDebugUnitTest",
    ],
}

# These tests must always run for any Android change: they assert the
# distribution policy and the forbidden-surface gate that every variant shares.
ALWAYS_TASKS = ["noVpnSurfaceCheck", ":app:compileFullDebugKotlin"]

# 同时验证归档重开、附件提交、草稿恢复和权限写入，覆盖工作台到仓储的交互。
CONVERSATION_REGRESSION_TESTS = (
    # 仅修改仓储时也要验证隐藏记录、失联和明确查无回执的区别。
    "ConversationFailureMirrorTest",
    "CrossAgentTimelineContractTest", "MirrorStreamingPersistenceTest", "ProgressiveHistoryMirrorTest",
    "RemoteAttachmentMessageRecoveryTest", "RemoteRuntimeRedesignQuickControlTest", "RemoteWorkbenchRecoveryUiTest",
    "RemoteConnectionRetryTest", "RemoteNetworkContinuityTest", "RemoteDraftSessionTest",
)

# Tests that assert Play-variant policy and cross-variant UI behaviour.
PLAY_TESTS = [
    ":app:testPlayDebugUnitTest",
    "--tests=SettingsResponsiveHostRegressionTest",
    "--tests=NativePhoneScreenTest",
    "--tests=PhoneActionsTest",
    "--tests=ScreenEffectConfirmationTest",
    "--tests=DeviceCapabilityPermissionsTest",
    "--tests=DistributionVariantTest",
    "--tests=SettingsCapabilityUiTest",
    "--tests=ApplicationCompositionTest",
    "--tests=AndroidApiCompatibilityTest",
    "--tests=RemoteRuntimeTest",
    "--tests=RemoteLocalEntryPointsTest",
    "--tests=LocalProfileStoreTest",
    "--tests=IndependentConnectionDiscoveryTest",
    "--tests=SettingsViewModelTest",
]

# 变体策略涉及不同功能域，按用途跨清单取并集。每组都验证实际合并后的清单及构建开关。
VARIANT_BASE = ("DistributionVariantTest", "AndroidApiCompatibilityTest")
VARIANT_TESTS = {
    "permissions": (
        "DeviceCapabilityPermissionsTest", "PhoneSettingsTest", "PhoneActionsTest",
        "SettingsCapabilityUiTest", "BuiltInCapabilityNavigationTest", "BuiltInCapabilityTransitionTest",
        "PermissionCatalogTest", "OnboardingSystemAccessTest", "OnboardingControlsTest", "PhoneBackgroundAccessTest",
    ),
    "standby": (
        "RemoteHostStandbyServiceTest", "RemoteHostStandbySettingTest", "PhoneBackgroundAccessTest",
        "RemoteRuntimePhoneTest", "PhoneActionsTest",
    ),
    "backup": ("SettingsBackupAuthorizationRollbackTest", "SettingsBackupCoordinatorTest", "PhoneSettingsTest"),
    "distribution": (
        "PhoneActionsTest", "PhoneSettingsTest", "SettingsCapabilityUiTest", "PermissionCatalogTest",
        "PhoneBackgroundAccessTest", "RemoteHostStandbyServiceTest", "SettingsBackupAuthorizationRollbackTest",
        "InstalledNotificationAppsTest",
    ),
}
# 完整版可点击短信授权卡、触发操控通知。Play 对应验证入口隐藏及服务未注册。
FULL_EXTRA_TESTS = {
    "permissions": ("BuiltInCapabilitySystemPermissionsTest",),
    "standby": ("PhoneControlNotificationsTest",),
    "backup": ("SettingsBackupCodecTest",),
}


def read_regression_sections() -> dict[str, list[str]]:
    """The regression manifest as {section: [class, ...]}, in file order."""
    sections: dict[str, list[str]] = {}
    current = ""
    for raw in REGRESSION_MANIFEST.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("[") and line.endswith("]"):
            current = line[1:-1]
            sections.setdefault(current, [])
            continue
        if not current:
            raise SystemExit(f"manifest entry outside a section: {line!r}")
        sections[current].append(line)
    if not sections or not sections.get("core"):
        raise SystemExit(f"manifest is missing its [core] section: {REGRESSION_MANIFEST}")
    return sections


def read_regression_manifest() -> list[str]:
    """Every class in the PR app regression set, in file order."""
    entries: list[str] = []
    for section in read_regression_sections().values():
        entries.extend(section)
    if not entries:
        raise SystemExit(f"empty regression manifest: {REGRESSION_MANIFEST}")
    return entries


def modules(impact: dict[str, object]) -> list[str]:
    lanes = impact.get("lanes") or {}
    assert isinstance(lanes, dict)
    if lanes.get("full_required") or impact.get("full_required"):
        return full_module_tasks()
    return list(dict.fromkeys(task for lane, tasks in MODULE_TASKS.items() if lanes.get(lane) for task in tasks))


def read_shard_args(name: str) -> list[str]:
    """Gradle arguments for one app shard: the Test task, then its filters."""
    return [":app:testFullDebugUnitTest"] + [f"--tests={entry}" for entry in read_shard(name)]


def module_lane_args(lane: str) -> list[str]:
    if lane not in MODULE_TASKS:
        raise SystemExit(f"unknown module lane: {lane!r} (have: {sorted(MODULE_TASKS)})")
    return list(MODULE_TASKS[lane])


def full_module_tasks() -> list[str]:
    """Every module test task, deduplicated, in a stable order."""
    return list(dict.fromkeys(task for tasks in MODULE_TASKS.values() for task in tasks))


def read_jvm_reuse_manifest() -> list[str]:
    """读取显式审计清单；错误配置必须失败，不能静默扩大复用范围。"""
    names = [line.split("#", 1)[0].strip() for line in JVM_REUSE_MANIFEST.read_text(encoding="utf-8").splitlines()]
    names = [name for name in names if name]
    if not names or len(names) != len(set(names)):
        raise SystemExit("JVM 复用清单为空或存在重复类")
    known = set(read_regression_manifest())
    short_names: set[str] = set()
    for name in names:
        short_name = name.rsplit(".", 1)[-1]
        if not re.fullmatch(r"com\.openandroidintelligence\.mobile\.(?:[A-Za-z_][\w]*\.)*[A-Za-z_][\w]*Test", name):
            raise SystemExit(f"无效的 JVM 复用类名: {name!r}")
        if short_name not in known or short_name in short_names:
            raise SystemExit(f"JVM 复用类未登记或短类名冲突: {name}")
        short_names.add(short_name)
    return names


def jvm_reuse_group(name: str) -> int:
    """与 Java String.hashCode/floorMod 完全一致，保证清单只分配一次。"""
    value = 0
    for character in name:
        value = (31 * value + ord(character)) & 0xFFFFFFFF
    if value >= 0x80000000:
        value -= 0x100000000
    return value % 4


def variant_names(checks: list[str] | None, *, full: bool) -> list[str]:
    """只向 Gradle 传递已登记的类名，避免拼错分组后悄悄退回编译。"""
    if not checks:
        return []
    names = list(VARIANT_BASE)
    for check in sorted(set(checks)):
        if check not in VARIANT_TESTS:
            raise SystemExit(f"未知的变体检查分组 {check!r}")
        names.extend(VARIANT_TESTS[check])
        if full:
            names.extend(FULL_EXTRA_TESTS.get(check, ()))
    missing = set(names) - set(read_regression_manifest())
    if missing:
        raise SystemExit(f"变体测试未登记到回归清单 {sorted(missing)}")
    return list(dict.fromkeys(names))


def pr_args_for_sections(
    sections: list[str] | None, *, jvm_reuse: bool = False, seed: int = 0, checks: list[str] | None = None,
) -> list[str]:
    """One Test task plus filters for [core] + the requested sections.

    `sections=None` means "everything" (no narrowing).
    """
    available = read_regression_sections()
    if not sections:
        names = read_regression_manifest()
    else:
        unknown = sorted(set(sections) - set(available))
        if unknown:
            raise SystemExit(f"unknown app-test sections: {unknown} (have: {sorted(available)})")
        names = []
        for section in ("core", *sorted(set(sections) - {"core"})):
            names.extend(available[section])
    names.extend(variant_names(checks, full=True))
    ordered = list(dict.fromkeys(names))
    arguments = [":app:testFullDebugUnitTest"] + [f"--tests={name}" for name in ordered]
    if jvm_reuse:
        selected = [name for name in read_jvm_reuse_manifest() if name.rsplit(".", 1)[-1] in ordered]
        if selected:
            groups = sorted({jvm_reuse_group(name) for name in selected})
            arguments.extend(f"--tests={JVM_REUSE_GROUP_PREFIX}{group}" for group in groups)
            arguments.extend([
                f"-Poai.testReuseClasses={','.join(selected)}",
                f"-Poai.testReuseSeed={seed}",
            ])
    return arguments


def pr_app_args() -> list[str]:
    """同一任务覆盖完整 PR 清单，只编译一次；按实际阶段测量决定后续调度。

    使用大写开头的简单类名，让 Gradle 在测试发现前排除未选中的类。
    前导通配符会使未选中的类也启动 JVM，定向两个类曾实际启动 166 个进程。
    """
    ordered = read_regression_manifest()
    return [":app:testFullDebugUnitTest"] + [f"--tests={name}" for name in ordered]


def pr_app_shard_names() -> list[str]:
    """Every class in the PR app regression set."""
    return read_regression_manifest()


def app_variant_tasks() -> list[str]:
    """Both app variants, unfiltered: the complete app regression."""
    return [":app:testFullDebugUnitTest", ":app:testPlayDebugUnitTest"]


def app_compile_args(
    sections: list[str] | None = None, checks: list[str] | None = None, changed_tests: list[str] | None = None,
) -> list[str]:
    """测试任务已编译主代码及测试源码，只有无定向用例时才单独编译。"""
    sections = sections or []
    names = variant_names(checks, full=True)
    if "conversations" in sections:
        names.extend(CONVERSATION_REGRESSION_TESTS)
    if "phone" in sections:
        phone = read_regression_sections()["phone"]
        if not phone:
            raise SystemExit("缺少手机回归测试")
        names.extend(phone)
    names.extend(changed_tests or [])
    if names:
        missing = set(names) - set(read_regression_manifest())
        if missing:
            raise SystemExit(f"请在 apps/android/ci/app-regression.txt 登记测试类 {sorted(missing)}")
        return [":app:testFullDebugUnitTest", *(f"--tests={name}" for name in dict.fromkeys(names))]
    return [":app:compileFullDebugKotlin", ":app:compileFullDebugUnitTestKotlin"]


def phone_args() -> list[str]:
    """单独运行已有的完整手机分组。"""
    return app_compile_args(["phone"])


def play_args(checks: list[str] | None = None, *, targeted: bool = False) -> list[str]:
    """日常 PR 仅执行涉及的变体用例，发布通道仍包含全部已有 Play 验证。"""
    names = variant_names(checks, full=False)
    if targeted and not names:
        raise SystemExit("定向 Play 验证缺少测试分组")
    arguments = PLAY_TESTS[:1] if targeted else list(PLAY_TESTS)
    arguments.extend(f"--tests={name}" for name in names)
    return list(dict.fromkeys(arguments))


def emit(arguments: list[str]) -> None:
    # One argument per line, unquoted. Consumers read this with `mapfile` and
    # pass the array to Gradle without shell parsing, so shell quoting would be
    # delivered literally. Arguments here never contain newlines.
    for argument in arguments:
        if "\n" in argument:
            raise SystemExit(f"argument contains a newline: {argument!r}")
        print(argument)


def selected_modules(args: argparse.Namespace) -> list[str]:
    # 单通道由预检完成安全检查，按变更范围执行时仍保留公共任务。
    if args.lane:
        return module_lane_args(args.lane)
    impact = json.loads(Path(args.impact).read_text(encoding="utf-8")) if args.impact else {}
    return ALWAYS_TASKS + modules(impact)


def parse_args(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Emit Gradle arguments for one CI lane.")
    parser.add_argument(
        "--group", required=True,
        choices=["modules", "app-shard", "app-pr", "app-compile", "phone", "play", "play-checks", "lint", "full"],
    )
    parser.add_argument("--shard", default=None, help="shard name for --group app-shard")
    parser.add_argument("--jvm-reuse", action="store_true", help="仅让显式审计清单中的 App 测试复用 JVM")
    parser.add_argument("--seed", type=int, default=0, help="JVM 复用组内测试乱序的固定种子")
    parser.add_argument(
        "--sections",
        default=None,
        help=(
            "Comma-separated app-test sections for --group app-pr; empty means "
            "all sections. 'core' is always included."
        ),
    )
    parser.add_argument("--checks", default="", help="逗号分隔的 Android 变体行为检查分组")
    parser.add_argument("--changed-tests", default="", help="日常 PR 新增或修改的 App 测试类")
    parser.add_argument("--lane", default=None,
                        help="single lane name for --group modules (CI job granularity)")
    parser.add_argument("--impact", default=None, help="impact JSON path for --group modules")
    return parser.parse_args(argv)


def _group_names(value: str | None) -> list[str]:
    return [part.strip() for part in (value or "").split(",") if part.strip()]


def selected_arguments(args: argparse.Namespace) -> list[str]:
    if args.group == "modules":
        return selected_modules(args)
    if args.group == "app-shard":
        if not args.shard:
            raise SystemExit("--group app-shard requires --shard")
        return read_shard_args(args.shard)
    sections = _group_names(args.sections)
    checks = _group_names(args.checks)
    if args.group == "app-pr":
        return pr_args_for_sections(sections, jvm_reuse=args.jvm_reuse, seed=args.seed, checks=checks)
    if args.group == "app-compile":
        return app_compile_args(sections, checks, _group_names(args.changed_tests))
    if args.group == "phone":
        return phone_args()
    if args.group in ("play", "play-checks"):
        return play_args(checks, targeted=args.group == "play-checks")
    if args.group == "lint":
        return ["noVpnSurfaceCheck", ":app:lintFullDebug"]
    return ["noVpnSurfaceCheck", ":app:testFullDebugUnitTest", ":app:testPlayDebugUnitTest"]


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    emit(selected_arguments(args))
    return 0


if __name__ == "__main__":
    sys.exit(main())
