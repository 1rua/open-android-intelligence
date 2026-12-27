"""按 Android 模块依赖和 App 回归清单选择测试通道与分组。"""

import re
from pathlib import Path

from android_tasks import (
    CONVERSATION_REGRESSION_TESTS,
    FULL_EXTRA_TESTS,
    VARIANT_BASE,
    VARIANT_TESTS,
    read_regression_sections,
)

# 分组与 app-regression.txt 一致，core 总是运行。
APP_SECTIONS = ("core", "settings", "conversations", "phone")
ALL_APP_SECTIONS = set(APP_SECTIONS)

# 没有独立 App 回归分组的模块会影响多个页面，因此覆盖全部分组。
MODULE_LANE_TO_APP_SECTION = {"conversation": "conversations"}

# 依赖改动同时运行对应消费模块测试，包括助理使用的对话界面与存储测试夹具。
MODULE_DEPENDENTS = {
    "gateway-client": ("conversation", "platform"),
    "core-model": ("storage", "gateway"),
    "encrypted-store": ("gateway", "conversation"),
    "conversation-domain": ("storage", "gateway", "platform"),
    "conversation-ui": ("platform",),
    "ui-resources": ("conversation",),
    "design-system": ("conversation",),
}

ANDROID_MODULE_LANES = {
    "core-model": "platform",
    "assistant-holder": "platform",
    "ui-resources": "platform",
    "design-system": "platform",
    "encrypted-store": "storage",
    "conversation-domain": "conversation",
    "conversation-data": "conversation",
    "conversation-ui": "conversation",
    "gateway-client": "gateway",
}

# 分发签名检查依赖真实 SDK。只测量安装占用的 Node 用例由快速门禁直接运行。
DISTRIBUTION_INPUTS = {
    "tools/build_distribution_apk.sh", "tools/distribution_apk.py", "tools/test_distribution_apk.py",
    "tools/verify-debug-signing.sh", "tools/app_release_metadata.py",
}
FAST_INPUTS = {
    "tools/sync_release_tag.py", "tools/test_sync_release_tag.py",
    "tools/measure-installed-apk.mjs", "tools/measure-installed-apk.test.mjs", "tools/InstalledApkStorageProbe.java",
}

# 构建配置常会直接扩大通道范围，变体选测仍须独立读取原始路径。
DISTRIBUTION_CONFIG = DISTRIBUTION_INPUTS | {
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle/libs.versions.toml",
    "app/build.gradle.kts", "app/version.properties",
}
VARIANT_HINTS = {
    "permissions": (
        "/phone/shared/DeviceCapabilityPermission", "/phone/shared/PreviousPhonePermissions",
        "/phone/shared/PhoneSettings", "/phone/PhoneActions", "/phone/notifications/NotificationScope",
        "/phone/screen/AccessibilityServiceState", "/settings/capabilities/", "/settings/security/",
        "/SettingsCapabilityUi", "/settings/SettingsNavHost", "/settings/SettingsDestinations",
        "/settings/SettingsAdaptivePanes", "/onboarding/Permission", "/onboarding/screens/PermissionsScreen",
        "/onboarding/OnboardingFlow", "/onboarding/OnboardingSystemSettings", "/onboarding/OnboardingState",
        "/strings_capabilities.xml", "/strings_permissions.xml", "/strings_onboarding.xml",
    ),
    "standby": (
        "/phone/standby/", "/RemoteHostStandby", "/RemoteConnectionSettingsScreen", "/RemoteRuntimeAccount",
        "/RemoteAccountConnection", "/phone/transport/RemotePhoneRuntime", "/strings_phone_standby.xml",
        "/RemoteRuntime.kt", "/RemoteRuntimeNotifications.kt", "/RemoteRuntimeObservers.kt",
        "/RemoteRuntimeNetwork.kt", "/RemoteClientActivity.kt",
        "/remote/runtime/RemoteAccountRuntime.kt", "/remote/runtime/RemoteAccountRestore.kt",
        "/remote/runtime/RemoteAccountRevocation.kt", "/remote/runtime/RemoteSharedHistoryPrefetch.kt",
    ),
    "backup": ("/settings/backup/", "/phone/shared/PhoneSettings", "/phone/notifications/NotificationScope"),
    "distribution": ("/OpenAndroidIntelligenceApplication.",),
}


def variant_checks(paths: list[str], unknown: bool) -> list[str]:
    """按原始变更取并集，跨组变更、删除以及重命名均不能被首个命中覆盖。"""
    if unknown:
        return sorted(VARIANT_TESTS)
    checks: set[str] = set()
    for path in paths:
        if not path.startswith("apps/android/"):
            continue
        rest = path.removeprefix("apps/android/")
        if rest in DISTRIBUTION_CONFIG or re.fullmatch(r"[^/]+/src/(?!androidTest|test)[^/]+/AndroidManifest\.xml", rest):
            checks.add("distribution")
        if rest.endswith((".kt", ".java", ".xml")):
            checks.update(group for group, hints in VARIANT_HINTS.items() if any(hint in rest for hint in hints))
        if rest.startswith("app/src/test/"):
            checks.update(_variant_test_groups(Path(rest).stem))
    return sorted(checks)


def _variant_test_groups(name: str) -> set[str]:
    if name in VARIANT_BASE:
        return {"distribution"}
    return {
        group for group, tests in VARIANT_TESTS.items()
        if name in tests or name in FULL_EXTRA_TESTS.get(group, ())
    }


def classify_android(
    path: str, lanes: dict[str, bool], sections: set[str], repository: Path,
) -> bool:
    rest = path[len("apps/android/"):]
    module = rest.split("/", 1)[0]

    lane = ANDROID_MODULE_LANES.get(module)
    if lane:
        _mark_android_module(module, lane, lanes, sections)
        return True
    if rest.startswith("app/"):
        _mark_android_app(path, rest, lanes, sections, repository)
        return True
    if rest in DISTRIBUTION_INPUTS:
        lanes["fast"] = lanes["distribution"] = True
        return True
    if rest in FAST_INPUTS:
        lanes["fast"] = True
        return True
    # 其余发布工具由发布工作流验证。
    return rest.startswith(("tools/", "keystore/"))


def _mark_android_module(module: str, lane: str, lanes: dict[str, bool], sections: set[str]) -> None:
    # 消费模块及 App 不在依赖模块的测试任务中执行。
    for affected in (lane, *MODULE_DEPENDENTS.get(module, ()), "app", "play"):
        lanes[f"android-{affected}"] = True
    section = MODULE_LANE_TO_APP_SECTION.get(lane)
    sections.update((section,) if section else ALL_APP_SECTIONS)


def _mark_android_app(
    path: str, rest: str, lanes: dict[str, bool], sections: set[str], repository: Path,
) -> None:
    lanes["android-app"] = lanes["android-play"] = True
    if rest.startswith("app/src/test/"):
        # 快速门禁检查新测试是否登记，分组以回归清单为准。
        lanes["fast"] = True
        sections.update(app_test_sections(path, repository))
    if rest.startswith("app/src/main/"):
        _add_app_source_sections(rest, sections)
    for section, lane, hints in APP_FEATURE_HINTS:
        if any(hint in rest for hint in hints):
            lanes[lane] = True
            sections.add(section)
            return


def _add_app_source_sections(rest: str, sections: set[str]) -> None:
    # 工作台装配、离线恢复和权限控制都由 App 根包接入对话模块。
    name = Path(rest).stem
    if name.startswith((
        "RemoteWorkbench", "RemoteWorkspace", "RemoteQuickControl", "RemoteRuntime",
        "RemoteHistory", "RemoteDraft", "RemoteTimeline", "RemoteSessionCarrier",
    )) or name in {
        "RemoteNetworkContinuity", "RemoteConnectionModels", "RemoteClientActivity",
    }:
        sections.add("conversations")
    if "/onboarding/" in rest or "/updates/" in rest:
        sections.add("settings")
    if any(part in rest for part in ("/phone/", "/screen/", "/notifications/")):
        sections.add("phone")
    if rest.endswith("/AccessibilityServiceState.kt"):
        sections.add("settings")


def app_test_classes(path: str, repository: Path, registered: set[str]) -> set[str]:
    """同一文件可声明多个测试类，删除的旧路径不能再产生 Gradle 过滤条件。"""
    try:
        source = (repository / path).read_text(encoding="utf-8")
    except (OSError, UnicodeError):
        return set()
    classes = re.findall(r"^\s*(?:(?:internal|abstract|open|public)\s+)*class\s+(\w+)\b", source, re.MULTILINE)
    return {name for name in classes if name in registered or name.endswith("Test")}


def app_test_sections(path: str, repository: Path) -> set[str]:
    """测试改动按共享清单归组，未知类、辅助文件和已删除路径覆盖全部组。"""
    owners = {name: section for section, names in read_regression_sections().items() for name in names}
    names = app_test_classes(path, repository, set(owners))
    if not names or names - owners.keys():
        return set(ALL_APP_SECTIONS)
    return {owners[name] for name in names}


def changed_app_tests(paths: list[str], repository: Path) -> list[str]:
    """只输出源码中仍存在的测试类名，路径和辅助文件不直接传给工作流。"""
    registered = {name for names in read_regression_sections().values() for name in names}
    return sorted({
        name for path in paths if path.startswith("apps/android/app/src/test/") and path.endswith(".kt")
        for name in app_test_classes(path, repository, registered)
    })


def touches_conversation_regression(paths: list[str]) -> bool:
    """日常 PR 单改核心组的流式用例时补跑对话检查，保留完整回归的清单归属。"""
    return any(
        path.startswith("apps/android/app/src/test/") and Path(path).stem in CONVERSATION_REGRESSION_TESTS
        for path in paths
    )


# 从较窄的能力路径到较宽的目录依次匹配，采用第一个命中。
APP_FEATURE_HINTS = (
    ("phone", "android-gateway", ("/phone/",)),
    ("phone", "android-platform", ("/screen/", "/notifications/")),
    ("settings", "android-platform", (
        "/settings/", "SettingsScreen", "SettingsNavHost", "SettingsViewModel",
    )),
    ("conversations", "android-conversation", (
        "/conversations/", "/conversation/", "Conversation",
    )),
    ("core", "android-gateway", (
        "/gateway/", "/connection/", "/auth/", "Gateway",
    )),
    ("core", "android-platform", (
        "/screen/", "/onboarding/", "Screen",
    )),
)


def app_section(rest: str) -> str | None:
    """查找 App 路径按专属规则命中的回归分组。"""
    for section, _lane, hints in APP_FEATURE_HINTS:
        if any(hint in rest for hint in hints):
            return section
    return None
