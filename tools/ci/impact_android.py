"""按 Android 模块依赖和 App 回归清单选择测试通道与分组。"""

import re
from pathlib import Path

from android_tasks import read_regression_sections

# 分组与 app-regression.txt 一致，core 总是运行。
APP_SECTIONS = ("core", "settings", "conversations", "plugins", "push-notifications")
ALL_APP_SECTIONS = set(APP_SECTIONS)


# 没有独立 App 回归分组的模块会影响多个页面，因此覆盖全部分组。
MODULE_LANE_TO_APP_SECTION = {
    "notifications": "settings",
    "conversation": "conversations",
    "plugins": "plugins",
}

# 库改动也应触发消费模块的测试，按各模块 Gradle 声明的依赖维护。
MODULE_DEPENDENTS = {
    "gateway-client": ("device", "conversation", "plugins"),
    "control-ports": ("gateway", "conversation", "plugins", "notifications"),
    "capability-ports": ("plugins", "notifications"),
    "platform-kernel": ("conversation", "plugins", "notifications", "device"),
    "plugin-package": ("plugins",),
    "plugin-runtime-wasm": ("plugins",),
    "encrypted-store": ("notifications", "conversation"),
    "policy-engine": ("notifications", "plugins"),
    "device-primitives": ("device", "plugins"),
    "conversation-domain": ("conversation", "plugins"),
    "ui-resources": ("conversation", "device"),
    "design-system": ("conversation", "plugins"),
}

ANDROID_MODULE_LANES = {
    "control-ports": "device",
    "capability-ports": "device",
    "screen-control": "device",
    "device-primitives": "device",
    "platform-kernel": "platform",
    "plugin-package": "plugins",
    "plugin-runtime-wasm": "plugins",
    "plugin-ui": "plugins",
    "core-model": "platform",
    "capability-sync-runtime": "platform",
    "artifact-ports": "platform",
    "assistant-holder": "platform",
    "ui-resources": "platform",
    "design-system": "platform",
    "notification-control": "notifications",
    "notification-host": "notifications",
    "notification-collector": "notifications",
    "sms-collector": "notifications",
    "call-log-collector": "notifications",
    "policy-engine": "notifications",
    "encrypted-store": "notifications",
    "conversation-domain": "conversation",
    "conversation-data": "conversation",
    "conversation-ui": "conversation",
    "gateway-client": "gateway",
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
    if rest in {"tools/sync_release_tag.py", "tools/test_sync_release_tag.py"}:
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
    # 入门和更新功能由设置组覆盖。屏幕授权状态与控制审批还影响其他组。
    if "/onboarding/" in rest or "/updates/" in rest:
        sections.add("settings")
    if "/screen/" not in rest:
        return
    sections.add("push-notifications")
    if rest.endswith("/AccessibilityServiceState.kt"):
        sections.add("settings")
    if rest.endswith("/TemporaryApprovalCopy.kt"):
        sections.add("plugins")


def app_test_sections(path: str, repository: Path) -> set[str]:
    """测试改动按共享清单归组；新类、辅助文件和无法确认的路径覆盖全部组。"""
    owners = {
        name: section
        for section, names in read_regression_sections().items()
        for name in names
    }

    try:
        source = (repository / path).read_text(encoding="utf-8")
    except (OSError, UnicodeError):
        # 删除后仅凭文件名无法还原文件内的其他类，必须覆盖所有可能的所属组。
        return set(ALL_APP_SECTIONS)
    else:
        # 一个 Kotlin 文件可以有多个测试类，必须合并它们各自的所属组。
        names = set(re.findall(
            r"^\s*(?:(?:internal|abstract|open)\s+)*class\s+(\w+Test)\b",
            source,
            re.MULTILINE,
        )) or {Path(path).stem}
    if names - owners.keys():
        return set(ALL_APP_SECTIONS)
    return {owners[name] for name in names}


# 从较窄的能力路径到较宽的目录依次匹配，采用第一个命中。
APP_FEATURE_HINTS = (
    # 推送和通知也可能在设置目录下，先匹配它们。
    ("push-notifications", "android-notifications", (
        "/push/", "/notifications/",
    )),
    ("settings", "android-notifications", (
        "/settings/", "SettingsScreen", "SettingsNavHost", "SettingsViewModel",
    )),
    ("conversations", "android-conversation", (
        "/conversations/", "/conversation/", "Conversation",
    )),
    ("plugins", "android-device", (
        "/plugins/", "Plugin",
    )),
    ("core", "android-gateway", (
        "/gateway/", "/connection/", "/auth/", "Gateway",
    )),
    ("core", "android-device", (
        "/screen/", "/onboarding/", "Screen",
    )),
)


def app_section(rest: str) -> str | None:
    """查找 App 路径按专属规则命中的回归分组。"""
    for section, _lane, hints in APP_FEATURE_HINTS:
        if any(hint in rest for hint in hints):
            return section
    return None
