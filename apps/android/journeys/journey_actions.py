"""从 Journey XML 读取动作，执行可以由设备证据判定的步骤。"""

import re
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from enum import StrEnum

from journey_device import CommandError


class Status(StrEnum):
    PASSED = "PASSED"
    FAILED = "FAILED"
    UNVERIFIED = "UNVERIFIED"


@dataclass
class StepResult:
    action: str
    status: Status
    comment: str
    commands: list[str] = field(default_factory=list)


class StepAssertionError(RuntimeError):
    """已执行的设备查询未满足动作要求。"""


class UnverifiedActionError(RuntimeError):
    """动作超出当前执行器能核验的范围。"""


# 完整匹配简单语句，避免把复杂断言里的引号误当作可见性要求。
LABEL = r'"([^"\n]+)"'
LABELS = r'"[^"\n]+"(?: and "[^"\n]+")*'
VISIBILITY = re.compile(
    rf"(?:Verify that|Check if) (?:the )?(?P<labels>{LABELS})"
    r"(?: (?:title|input field|button|option|text|label))? (?:is|are) "
    r"(?:(?:visible(?: on screen)?|displayed|present)(?: and (?P<visible_flag>enabled|clickable))?"
    r"|(?P<flag>enabled|clickable))\.?",
    re.IGNORECASE,
)
TAP = re.compile(
    r'(?:Click|Tap) (?:the )?(?P<prefix>message input field |navigation menu icon )?"(?P<label>[^"\n]+)"'
    r"(?: (?P<kind>input field|field|button|icon|action icon|option))?"
    r"(?: in (?:the )?top bar| next to the composer input)?(?: again)?\.?",
    re.IGNORECASE,
)
TYPE = re.compile(rf'Type {LABEL}(?: into (?:the )?(?:"(?P<field>[^"\n]+)" )?(?:input field|field))?\.?', re.IGNORECASE)
CENTER = re.compile(r"\[(\d+),\s*(\d+)\]")
BOUNDS = re.compile(r"\[(\d+),\s*(\d+)\]\[(\d+),\s*(\d+)\]")

# 旧 XML 登录标签与现有登录表单标签的对应关系。
LABEL_ALIASES = {
    "连接你的 Agent Gateway": ("连接 DSH Remote，发现已接入的 Agent", "登录 OAI 服务器"),
    "网关地址": ("Gateway 地址", "Bridge 地址", "服务器地址", "Remote 服务地址", "remote-login-origin-input"),
    "用户名 / 账号": ("账号名", "邮箱 / 账号", "remote-login-account-input"),
    "访问凭据 / 密码": ("密码", "remote-login-password-input"),
    "连接至网关": ("登录并配对", "连接服务器", "登录 Remote 服务器", "remote-login-submit"),
    "输入消息或 / 命令...": ("chat-composer-input",),
}
PASSWORD_MASK = re.compile(r"[•●*]+")


def read_actions(path):
    root = ET.parse(path).getroot()
    if root.tag != "journey":
        raise ValueError("XML 根节点须为 <journey>")
    return [(element.text or "").strip() for element in root.findall("actions/action")]


def layout_nodes(value):
    if isinstance(value, list):
        for item in value:
            yield from layout_nodes(item)
    elif isinstance(value, dict):
        yield value
        yield from layout_nodes(value.get("children") or value.get("nodes"))


def node_flag(node, flag):
    value = node.get(flag, node.get(f"is{flag.capitalize()}"))
    if value is True or value == "true":
        return True
    if value is False or value == "false":
        return False
    attributes = node.get("state" if flag in {"checked", "focused"} else "interactions")
    return True if isinstance(attributes, list) and flag in attributes else None


def node_labels(node):
    for key in ("text", "content-desc", "contentDescription", "hint", "hintText", "label", "resource-id", "resourceId"):
        value = node.get(key)
        if isinstance(value, str):
            yield value.split(":id/")[-1] if key in {"resource-id", "resourceId"} else value


def matching_nodes(layout, *labels):
    expected = {label.casefold() for label in labels}
    return [
        node
        for node in layout_nodes(layout)
        if not node.get("off-screen")
        and node_flag(node, "visible") is not False
        and any(value.strip().casefold() in expected for value in node_labels(node))
    ]


def editable(node):
    value = node_flag(node, "editable")
    kind = node.get("class") or node.get("className") or ""
    return value is True or (value is None and kind.endswith("EditText"))


def field_text(node, label):
    text = node.get("text")
    if not isinstance(text, str):
        raise UnverifiedActionError(f"布局未提供「{label}」的输入值")
    if node_flag(node, "showingHintText") is True or text in (label, *LABEL_ALIASES.get(label, ())):
        return ""
    return text


def node_center(node):
    if center := CENTER.fullmatch(str(node.get("center", ""))):
        return tuple(map(int, center.groups()))
    bounds = BOUNDS.fullmatch(str(node.get("bounds", "")))
    if not bounds:
        return None
    left, top, right, bottom = map(int, bounds.groups())
    if left >= right or top >= bottom:
        return None
    return (left + right) // 2, (top + bottom) // 2


class JourneyActions:
    def __init__(self, device):
        self.device = device
        self.field_label = None

    def check_layout(self, match, commands):
        flag = match["visible_flag"] or match["flag"]
        if flag:
            layout = self.device.layout_attributes(commands)
        else:
            layout = self.device.layout(commands)
        for label in re.findall(LABEL, match["labels"]):
            candidates = self.nodes_for(layout, label)
            if not candidates:
                raise StepAssertionError(f"界面中缺少可见控件「{label}」")
            if flag:
                self.check_flag(candidates, flag.lower(), label)
        return "界面布局满足该断言"

    @staticmethod
    def check_flag(candidates, flag, label):
        states = [node_flag(node, flag) for node in candidates]
        if True in states:
            return
        if None in states:
            raise UnverifiedActionError(f"布局未提供「{label}」的 {flag} 状态")
        raise StepAssertionError(f"控件「{label}」的 {flag} 状态为 false")

    @staticmethod
    def nodes_for(layout, label):
        return matching_nodes(layout, label, *LABEL_ALIASES.get(label, ()))

    @staticmethod
    def tap_point(nodes, label):
        points = {node_center(node) for node in nodes if node_flag(node, "enabled") is not False} - {None}
        if len(points) != 1:
            raise StepAssertionError(f"无法确定「{label}」唯一可用的点击坐标")
        return points.pop()

    def tap_label(self, label, commands, *, layout=None):
        layout = self.device.layout(commands) if layout is None else layout
        nodes = self.nodes_for(layout, label)
        if not nodes:
            raise StepAssertionError(f"界面中找不到点击目标「{label}」")
        self.device.tap(self.tap_point(nodes, label), commands)

    def focused_field(self, label, commands):
        layout = self.device.layout_attributes(commands)
        nodes = self.nodes_for(layout, label) if label else list(layout_nodes(layout))
        return self.require_focused(nodes, label or "当前输入框")

    @staticmethod
    def require_focused(nodes, label):
        fields = [node for node in nodes if editable(node)]
        focused = [node for node in fields if node_flag(node, "focused") is True]
        if len(focused) == 1 and node_flag(focused[0], "enabled") is not False:
            return focused[0]
        if not fields or any(node_flag(node, "focused") is None for node in fields):
            raise UnverifiedActionError(f"无法从布局核对「{label}」的可编辑性与焦点")
        raise StepAssertionError(f"未观察到「{label}」获得唯一输入焦点")

    def tap_field(self, label, commands):
        layout = self.device.layout_attributes(commands)
        nodes = self.nodes_for(layout, label)
        fields = [node for node in nodes if editable(node)]
        if nodes and not fields:
            raise UnverifiedActionError(f"布局未证明「{label}」是可编辑输入框")
        self.device.tap(self.tap_point(fields, label), commands)
        self.focused_field(label, commands)
        self.field_label = label
        return "已确认目标输入框获得焦点"

    def tap(self, match, commands):
        label = match["label"]
        if match["kind"] in {"input field", "field"} or match["prefix"] == "message input field ":
            return self.tap_field(label, commands)
        self.tap_label(label, commands)
        self.field_label = None
        return "已执行点击命令"

    def clear_field(self, label, value, commands):
        # 先定位末尾再逐字符清空，覆盖 XML 中同一字段多次输入的用例。
        self.device.keyevent("KEYCODE_MOVE_END", *(["KEYCODE_DEL"] * len(value)), commands=commands)
        if field_text(self.focused_field(label, commands), label):
            raise StepAssertionError(f"未观察到「{label}」清空")

    def type_text(self, match, commands):
        label = match["field"] or self.field_label
        field = self.focused_field(label, commands)
        identity = label or "当前输入框"
        old = field_text(field, identity)
        if old:
            self.clear_field(label, old, commands)
        value = match[1]
        self.device.type_text(value, commands)
        after = self.focused_field(label, commands)
        observed = field_text(after, identity)
        if observed == value:
            return "已核对目标输入框的输入值"
        if node_flag(after, "password") and PASSWORD_MASK.fullmatch(observed) and len(observed) == len(value):
            return "已确认同一密码输入框清空后显示与输入等长的掩码"
        raise StepAssertionError(f"「{identity}」未显示预期输入结果")

    def run_step(self, action, special):
        commands = []
        if not action:
            return StepResult(action, Status.FAILED, "XML 动作为空")
        try:
            if action in special:
                return StepResult(action, Status.PASSED, special[action](commands), commands)
            for pattern, execute in ((VISIBILITY, self.check_layout), (TAP, self.tap), (TYPE, self.type_text)):
                if match := pattern.fullmatch(action):
                    return StepResult(action, Status.PASSED, execute(match, commands), commands)
        except (StepAssertionError, CommandError) as error:
            return StepResult(action, Status.FAILED, str(error), commands)
        except UnverifiedActionError as error:
            return StepResult(action, Status.UNVERIFIED, str(error), commands)
        return StepResult(action, Status.UNVERIFIED, "该动作或断言尚无可用的自动验证方式")

    def run(self, actions, special=None, *, independent=False):
        results = []
        blocked = False
        for action in actions:
            if blocked:
                results.append(StepResult(action, Status.UNVERIFIED, "前置动作未通过，本步骤未执行"))
                continue
            result = self.run_step(action, special or {})
            results.append(result)
            # 无法自动核验的纯断言不改变界面，仍可继续执行后续动作。
            if result.status == Status.FAILED:
                blocked = True
            elif result.status == Status.UNVERIFIED and not independent and not action.startswith(("Verify", "Check")):
                blocked = True
        return results
