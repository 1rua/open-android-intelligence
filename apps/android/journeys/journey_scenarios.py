"""执行旧专项用例中需要设备准备或有明确界面锚点的动作。"""

import re
from collections import Counter
from functools import partial

from journey_actions import (
    JourneyActions,
    Status,
    StepAssertionError,
    StepResult,
    UnverifiedActionError,
    editable,
    field_text,
    layout_nodes,
    matching_nodes,
    node_center,
    node_flag,
)
from journey_device import CommandError, DeviceUnavailableError

# 这些动作来自现有 XML，每个复合动作只在可核对的条件都成立时通过。
SETTINGS_OVERVIEW = (
    "打开“设置”，确认依次显示“外观与交互”“连接与账号”“通知与提醒”“设备能力（测试中）”"
    "“安全与隐私”“高级设置与关于”，首页不直接展示开关。"
)
SETTINGS_SECURITY = "进入“安全与隐私”，确认真实信任/紧急停止状态与操作记录入口；未经本次明确确认不得执行危险操作。"
SETTINGS_CATEGORIES = (
    "外观与交互",
    "连接与账号",
    "通知与提醒",
    "设备能力（测试中）",
    "安全与隐私",
    "高级设置与关于",
)
SECURITY = ("安全与隐私", "内核安全")
AUDIT = ("授权与调用记录", "审计记录", "安全审计日志")
COMPOSER = "输入消息或 / 命令..."
AUDIT_COUNT = re.compile(r"全部记录（[0-9]+ 条）")
OFFLINE_EDITABLE = "Verify that the login form remains editable and the app has not crashed"


def visible(layout, *labels):
    nodes = matching_nodes(layout, *labels)
    if not nodes:
        raise StepAssertionError(f"界面中缺少「{' / '.join(labels)}」")
    return nodes


class SettingsJourney:
    def __init__(self, runner):
        self.runner = runner
        self.device = runner.device

    def overview(self, commands):
        self.runner.tap_label("设置", commands)
        layout = self.device.layout_attributes(commands)
        rows = [visible(layout, label) for label in SETTINGS_CATEGORIES]
        points = [next((point for node in row if (point := node_center(node))), None) for row in rows]
        if any(point is None for point in points):
            raise UnverifiedActionError("布局缺少分类坐标，无法核对顺序")
        positions = [point[1] for point in points]
        if positions != sorted(set(positions)):
            raise StepAssertionError("设置六分类的顺序与 XML 不符")
        for node in layout_nodes(layout):
            kind = node.get("class") or node.get("className") or ""
            if node_flag(node, "checkable") is True or kind.endswith("Switch"):
                raise StepAssertionError("设置首页直接展示了开关")
        return "已核对设置首页六分类、顺序和开关布局"

    def open_security(self, commands):
        layout = self.device.layout(commands)
        self.device.tap(self.runner.tap_point(visible(layout, *SECURITY), SECURITY[0]), commands)
        return self.device.layout_attributes(commands)

    def security(self, commands):
        layout = self.open_security(commands)
        try:
            trust = visible(layout, "开发者信任模式")
            stop = visible(layout, "紧急停止所有插件", "一键紧急停用", "紧急熔断所有插件")
            visible(layout, *AUDIT)
            if not any(node_flag(node, "checked") is not None for node in trust):
                raise UnverifiedActionError("布局未提供开发者信任模式的选中状态")
            if not any(node_flag(node, "enabled") is not None for node in stop):
                raise UnverifiedActionError("布局未提供紧急停止按钮的可用状态")
            return "已读取信任开关、紧急停止按钮和操作记录入口"
        finally:
            self.back(commands, SETTINGS_CATEGORIES[0])
            self.back(commands, "设置", COMPOSER)

    def back(self, commands, *expected):
        self.device.keyevent("KEYCODE_BACK", commands=commands)
        return visible(self.device.layout(commands), *expected)

    def open_audit(self, commands):
        layout = self.open_security(commands)
        # 旧版在安全页内展示日志，新版的操作记录是独立页面。
        if entry := matching_nodes(layout, AUDIT[0]):
            self.device.tap(self.runner.tap_point(entry, AUDIT[0]), commands)
        return self.check_audit(commands)

    def check_audit(self, commands):
        layout = self.device.layout(commands)
        if matching_nodes(layout, *AUDIT[1:]):
            return "已看到安全页内的审计记录"
        visible(layout, AUDIT[0])
        if not any(AUDIT_COUNT.fullmatch(node.get("text") or "") for node in layout_nodes(layout)):
            raise StepAssertionError("未观察到操作记录列表")
        return "已打开操作记录并看到记录计数"

    def leave_audit(self, commands):
        for _ in range(3):
            layout = self.device.layout(commands)
            if self.runner.nodes_for(layout, COMPOSER) and not matching_nodes(layout, *AUDIT, *SECURITY):
                return "已返回会话工作台"
            self.device.keyevent("KEYCODE_BACK", commands=commands)
        return check_workbench(self.device, commands)


def check_workbench(device, commands):
    layout = device.layout(commands)
    visible(layout, "打开会话抽屉", "更多操作")
    visible(layout, COMPOSER, "chat-composer-input")
    return "已看到工作台导航和消息输入框"


def check_http_validation(device, commands):
    layout = device.layout(commands)
    if matching_nodes(layout, "必须使用 HTTPS", "网关地址必须使用 HTTPS", "HTTPS is required"):
        return "已看到禁止 HTTP 的校验提示"
    # HTTP 风险文案不等同于拒绝该协议。
    raise UnverifiedActionError("未观察到明确要求 HTTPS 的校验提示")


def check_login_blocked(runner, commands, *, missing_credentials=False):
    layout = runner.device.layout_attributes(commands)
    nodes = runner.nodes_for(layout, "连接至网关")
    if not nodes or not all(node_flag(node, "enabled") is False for node in nodes):
        raise UnverifiedActionError("尚无法证明提交被阻止")
    if missing_credentials:
        fields = (
            (label, node)
            for label in ("用户名 / 账号", "访问凭据 / 密码")
            for node in runner.nodes_for(layout, label)
            if editable(node)
        )
        if not any(not field_text(node, label) for label, node in fields):
            raise UnverifiedActionError("提交按钮已禁用，未核实到空凭据")
    return "已确认提交按钮禁用"


def rapid_send(runner, commands):
    layout = runner.device.layout(commands)
    point = runner.tap_point(visible(layout, "发送"), "发送")
    runner.device.tap_repeatedly(point, 5, commands)
    return "已向发送按钮执行 5 次连续点击"


def composer_cleared(runner, commands):
    layout = runner.device.layout_attributes(commands)
    fields = [node for node in runner.nodes_for(layout, COMPOSER) if editable(node)]
    if len(fields) != 1:
        raise UnverifiedActionError("未找到唯一可读取的消息输入框")
    if field_text(fields[0], COMPOSER):
        raise StepAssertionError("发送后消息输入框仍有内容")
    return "已确认发送后消息输入框清空"


def check_offline_error(device, commands):
    layout = device.layout(commands)
    visible(layout, "连接失败", "连接失败，请检查服务器地址、网络及账号", "无法连接服务器")
    return "已观察到连接失败提示"


def retry_offline(runner, commands):
    runner.tap_label("重试", commands)
    layout = runner.device.layout(commands)
    if matching_nodes(layout, "正在重新连接服务器…", "正在连接服务器…", "正在验证凭据…"):
        return "点击重试后已看到重新连接状态"
    raise UnverifiedActionError("已点击重试，尚无法确认离线重试的状态变化")


def login_remains_editable(runner, commands):
    layout = runner.device.layout_attributes(commands)
    for label in ("网关地址", "用户名 / 账号", "访问凭据 / 密码"):
        if not any(editable(node) and node_flag(node, "enabled") is True for node in runner.nodes_for(layout, label)):
            raise UnverifiedActionError(f"无法确认「{label}」仍然可编辑")
    return "已确认登录表单仍可编辑，崩溃另由设备日志检查"


def special_actions(case_id, runner):
    device = runner.device
    if case_id == "MOD-07":
        settings = SettingsJourney(runner)
        return {SETTINGS_OVERVIEW: settings.overview, SETTINGS_SECURITY: settings.security}
    if case_id == "MOD-08":
        settings = SettingsJourney(runner)
        return {
            "Swipe down to the audit log section": settings.open_audit,
            'Verify that the "审计记录" card or header is displayed': settings.check_audit,
            'Click the "返回" icon to return to workbench': settings.leave_audit,
            "Verify that the workbench is displayed": partial(check_workbench, device),
        }
    if case_id in {"MOD-01", "E2E-01"}:
        return {
            "Verify that the login screen transitions and the main workbench top bar is visible": partial(
                check_workbench, device
            ),
        }
    if case_id == "EXC-01":
        return {
            "Verify that a readable error message indicating connection failure is displayed": partial(
                check_offline_error, device
            ),
            'Click the "重试" button to confirm state recovery': partial(retry_offline, runner),
            OFFLINE_EDITABLE: partial(login_remains_editable, runner),
        }
    if case_id == "EXC-05":
        return {
            'Quickly click the "发送" button 5 times in rapid succession': partial(rapid_send, runner),
            "Verify that the message input field is cleared after the first dispatch": partial(
                composer_cleared, runner
            ),
        }
    if case_id == "EXC-07":
        return {
            "Verify that the field displays validation error stating HTTPS is required": partial(
                check_http_validation, device
            ),
            'Verify that the "连接至网关" button is disabled or blocks submission': partial(
                check_login_blocked, runner
            ),
            "Verify that leaving username or password empty prevents login": partial(
                check_login_blocked, runner, missing_credentials=True
            ),
        }
    return {}


def unchecked(actions, reason):
    return [StepResult(action, Status.UNVERIFIED, reason) for action in actions]


def snapshot_radios(device, commands):
    if not device.has_local_transport(commands):
        raise UnverifiedActionError("断网测试需要 USB ADB 或本地模拟器，以便恢复开关")
    settings = {"wifi": "wifi_on", "data": device.mobile_data_key(commands)}
    states = {radio: (key, device.setting(key, commands)) for radio, key in settings.items()}
    if any(state not in {b"0", b"1"} for _, state in states.values()):
        raise UnverifiedActionError("无法确认原始网络开关状态")
    return states


def restore_radios(device, originals, diagnostics):
    for radio, (key, state) in originals.items():
        commands = []
        try:
            device.set_radio(radio, key, state, commands)
        except CommandError as error:
            diagnostics.append(StepResult(f"恢复 {radio} 开关", Status.FAILED, str(error), commands))
        else:
            diagnostics.append(StepResult(f"恢复 {radio} 开关", Status.PASSED, "已核对恢复为原值", commands))


def run_offline(case, actions, execute, device):
    commands = []
    touched = {}
    try:
        originals = snapshot_radios(device, commands)
        for radio, (key, state) in originals.items():
            # 即使禁用命令返回失败，也可能已改变设备状态。
            touched[radio] = key, state
            device.set_radio(radio, key, b"0", commands)
        device.wait_until_offline(commands)
        case.diagnostics.append(StepResult("断开网络", Status.PASSED, "已确认无线开关关闭且没有默认网络", commands))
        return execute()
    except (CommandError, DeviceUnavailableError, UnverifiedActionError) as error:
        status = Status.FAILED if isinstance(error, CommandError) else Status.UNVERIFIED
        case.diagnostics.append(StepResult("断开网络", status, str(error), commands))
        return unchecked(actions, "未能建立断网条件")
    finally:
        restore_radios(device, touched, case.diagnostics)


def crash_entries(device, package, commands):
    return Counter(line for line in device.crash_log(commands).splitlines() if package in line)


def observe_crashes(case, actions, execute, device, package):
    commands = []
    try:
        before = crash_entries(device, package, commands)
    except CommandError as error:
        case.diagnostics.append(StepResult("读取崩溃日志", Status.FAILED, str(error), commands))
        return unchecked(actions, "无法读取崩溃日志")
    results = execute()
    try:
        new = crash_entries(device, package, commands) - before
    except CommandError as error:
        status, detail = Status.FAILED, str(error)
    else:
        status = Status.FAILED if new else Status.PASSED
        detail = "发现待测应用的新崩溃日志" if new else "未观察到待测应用的新崩溃日志"
    case.diagnostics.append(StepResult("核对崩溃日志", status, detail, commands))
    for result in results:
        if result.action == OFFLINE_EDITABLE and result.status == Status.PASSED:
            result.status = status
            result.comment = f"{result.comment}。{detail}"
            result.commands.extend(commands)
    return results


def run_case_actions(case, actions, device, target):
    runner = JourneyActions(device)
    special = special_actions(case.case_id, runner)

    def execute():
        # 设置页的人工核验与安全页入口探测互相独立。
        return runner.run(actions, special, independent=case.case_id == "MOD-07")

    if case.case_id == "EXC-01":
        return observe_crashes(
            case, actions, lambda: run_offline(case, actions, execute, device), device, target["applicationId"]
        )
    if case.case_id == "EXC-05":
        return observe_crashes(case, actions, execute, device, target["applicationId"])
    return execute()
