"""从 Journey XML 读取动作，执行可以由设备证据判定的步骤。"""

import re
import time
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
    rf"(?:Click|Tap) (?:the )?(?:message input field |navigation menu icon )?{LABEL}"
    r"(?: (?:input field|field|button|icon|action icon|option))?"
    r"(?: in (?:the )?top bar| next to the composer input)?(?: again)?\.?",
    re.IGNORECASE,
)
TYPE = re.compile(rf'Type {LABEL}(?: into (?:the )?(?:"[^"\n]+" )?(?:input field|field))?\.?', re.IGNORECASE)
CENTER = re.compile(r"\[(\d+),\s*(\d+)\]")
BOUNDS = re.compile(r"\[(\d+),\s*(\d+)\]\[(\d+),\s*(\d+)\]")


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
    return None


def matching_nodes(layout, label):
    expected = label.casefold()
    return [
        node
        for node in layout_nodes(layout)
        if node_flag(node, "visible") is not False
        and any(
            str(node.get(key) or "").strip().casefold() == expected
            for key in ("text", "content-desc", "contentDescription")
        )
    ]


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

    def check_layout(self, match, commands):
        layout = self.device.layout(commands)
        flag = match["visible_flag"] or match["flag"]
        for label in re.findall(LABEL, match["labels"]):
            candidates = matching_nodes(layout, label)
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

    def tap(self, match, commands):
        label = match[1]
        nodes = matching_nodes(self.device.layout(commands), label)
        if not nodes:
            raise StepAssertionError(f"界面中找不到点击目标「{label}」")
        points = {node_center(node) for node in nodes if node_flag(node, "enabled") is not False} - {None}
        if len(points) != 1:
            raise StepAssertionError(f"无法确定「{label}」唯一可用的点击坐标")
        self.device.tap(points.pop(), commands)
        time.sleep(1)
        return "已执行点击命令"

    def type_text(self, match, commands):
        self.device.type_text(match[1], commands)
        return "已向当前焦点执行输入命令"

    def run_step(self, action):
        commands = []
        if not action:
            return StepResult(action, Status.FAILED, "XML 动作为空")
        try:
            for pattern, execute in ((VISIBILITY, self.check_layout), (TAP, self.tap), (TYPE, self.type_text)):
                if match := pattern.fullmatch(action):
                    return StepResult(action, Status.PASSED, execute(match, commands), commands)
        except (StepAssertionError, CommandError) as error:
            return StepResult(action, Status.FAILED, str(error), commands)
        except UnverifiedActionError as error:
            return StepResult(action, Status.UNVERIFIED, str(error), commands)
        return StepResult(action, Status.UNVERIFIED, "该动作或断言尚无可用的自动验证方式")

    def run(self, actions):
        results = []
        for action in actions:
            # 后续步骤依赖前面建立的界面状态。
            if results and results[-1].status != Status.PASSED:
                results.append(StepResult(action, Status.UNVERIFIED, "前置动作未通过，本步骤未执行"))
            else:
                results.append(self.run_step(action))
        return results
