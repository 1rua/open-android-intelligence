"""真实 Host 场景绝不能误连模拟后端或清空日用机。"""

import json
import os
import shutil
import subprocess
from pathlib import Path

import pytest

from tools.e2e import run as cli


def verify_archive(tmp_path, events, *, fail=False, block_local=False):
    """只替换外部 Host 插件，按正式命令读取报告并检查进程返回值。"""
    plugin = tmp_path / "host.mjs"
    plugin.write_text("""
import { statSync } from 'node:fs'
export class IdentityStore {}
export const resolveConfig = config => config
export class HostPluginRuntime {
  constructor(config) {
    const folder = config.acp.backends[0].cwd
    if ((statSync(folder).mode & 0o777) !== 0o700) throw new Error('身份目录权限错误')
  }
  async start() { if (process.env.CHECK_FAILURE === 'both') Date.now = () => this.time = (this.time || 0) + 60000 }
  async close() { if (process.env.CHECK_FAILURE === 'both') throw new Error('外部清理详情') }
  acpStatus() { return {state: process.env.CHECK_FAILURE === 'both' ? 'starting' : 'ready'} }
  async acpCall() {
    if (process.env.CHECK_FAILURE) throw new Error('private upstream details')
    return {events: JSON.parse(process.env.CHECK_EVENTS)}
  }
}
""", encoding="utf-8")
    steps = [
        {"name": "Reply only OK123. No tools."},
        {"name": "从历史列表重新打开本轮会话", "target_desc": "BySemantics(tag='workspace-thread:test:remote_c2Vzc2lvbg')"},
    ]
    (tmp_path / "report.json").write_text(json.dumps({"steps": steps}), encoding="utf-8")
    env = dict(os.environ, TMPDIR=str(tmp_path), OAI_E2E_HOST_PLUGIN=str(plugin), CHECK_EVENTS=json.dumps(events),
               CHECK_FAILURE=str(fail) if fail else "")
    command = tmp_path / "tools/e2e/verify_agent_history.mjs"
    command.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(Path(__file__).with_name(command.name), command)
    if block_local:
        (tmp_path / ".worktrees").write_text("private local path", encoding="utf-8")
    return subprocess.run(["node", command, "pi", tmp_path], capture_output=True, text=True, env=env, timeout=10)


@pytest.mark.parametrize("block_local", [False, True])
def test_archive_skips_tool_only_frames_without_hiding_duplicate_replies(tmp_path, block_local):
    def event(role, content):
        return {"event": {"data": {"message": {"role": role, "content": content}}}}

    records = [
        event("user", [{"type": "text", "text": "Reply only OK123. No tools."}]),
        event("assistant", [{"type": "tool_call"}]), event("assistant", None),
        event("assistant", [{"type": "text", "text": "OK123"}]),
    ]
    checked = verify_archive(tmp_path, records, block_local=block_local)
    assert checked.returncode == 0, checked.stderr
    assert json.loads((tmp_path / "archive.json").read_text())["observed"] == 2
    repeated = verify_archive(tmp_path, [*records, records[-1]], block_local=block_local)
    assert repeated.returncode != 0
    assert not json.loads((tmp_path / "archive.json").read_text())["passed"]


def test_archive_failure_names_the_phase_without_external_error_text(tmp_path):
    failure = verify_archive(tmp_path, [], fail=True)
    assert failure.returncode != 0
    assert "读取原生历史" in failure.stderr
    assert "undefined" not in failure.stderr and "private upstream details" not in failure.stderr


def test_archive_reports_when_both_private_recovery_directories_are_unavailable(tmp_path):
    (tmp_path / "open-android-intelligence-trash").write_text("private fallback path", encoding="utf-8")
    failure = verify_archive(tmp_path, [], block_local=True)
    assert failure.returncode == 1
    assert failure.stderr.strip() == "只读复核失败 启动只读验收电脑 找不到仅当前用户可读写的验收回收目录"
    assert not (tmp_path / "archive.json").exists()


def test_host_log_is_readable_before_the_next_call_and_server_shuts_down(tmp_path):
    """用独立的标准输入输出进程替代外部服务，不依赖网络、账号或真实模型。"""
    entry = tmp_path / "tools/e2e/real_remote_host.mjs"
    server = tmp_path / "tools/remote-server/fixed-server.mjs"
    entry.parent.mkdir(parents=True)
    server.parent.mkdir()
    shutil.copyfile(Path(__file__).with_name(entry.name), entry)
    server.write_text("""
import { writeFile } from 'node:fs/promises'
console.log('{}')
for await (const chunk of process.stdin) { void chunk }
await writeFile('closed', 'ok')
""", encoding="utf-8")
    plugin = tmp_path / "host.mjs"
    plugin.write_text("""
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
export class IdentityStore {}
export const resolveConfig = config => config
export class HostPluginRuntime {
  constructor(config, ids, log) {
    this.file = join(dirname(config.acp.backends[0].cwd), 'events.jsonl')
    this.log = log
  }
  async start() {
    this.log.info('call', {method: 'session/prompt', body: 'private text'})
    this.log.info('ACP prompt finished', {stopReason: 'end_turn'})
    const text = readFileSync(this.file, 'utf8')
    const rows = text.trim().split('\\n').map(line => JSON.parse(line))
    if (text.includes('private text') || rows.at(-2)?.method !== 'session/prompt' ||
        rows.at(-1)?.stop !== 'end_turn') throw new Error('日志不可按顺序读取')
  }
  async authorizeHostWithAccount() {}
  hostStatus() { return {online: true} }
  acpStatus() { return {state: 'ready', availableBackends: []} }
  async close() {}
}
""", encoding="utf-8")
    manifest = tmp_path / "package.json"
    manifest.write_text('{"version":"1.0"}', encoding="utf-8")
    env = dict(os.environ, TMPDIR=str(tmp_path), OAI_E2E_HOST_PLUGIN=str(plugin), OAI_E2E_DSH_MANIFEST=str(manifest))
    checked = subprocess.run(["node", entry], capture_output=True, text=True, env=env, timeout=10)
    assert checked.returncode == 0, checked.stderr
    assert (tmp_path / "closed").read_text() == "ok"


def test_real_agent_requires_explicit_emulator_and_host():
    name = "agent_history_and_send"
    assert cli._parse_scenarios([name]) == [name]
    for args in ([], ["--auth-mode", "real-host", "--device", "physical-device"]):
        with pytest.raises(SystemExit):
            list(cli.run_scenarios(["--scenario", name, *args]))


def test_real_chain_routes_and_repeated_bubbles_fail():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import assert_unique_turn

    assert len([s for s in cli._available_scenarios() if s.startswith("agent_")]) >= 6
    turn = [SemanticNode(f"message-bubble:{text}", "", text, "", (1, 1, 80, 15), (40, 8)) for text in ("question", "answer")]
    assert_unique_turn(turn, "question", "answer")
    for index in (0, 1):
        with pytest.raises(AssertionError):
            assert_unique_turn([*turn, turn[index]], "question", "answer")
        with pytest.raises(AssertionError):
            assert_unique_turn(turn[index:], "question", "missing")


def test_history_acceptance_requires_a_followup_before_device_access(capsys, monkeypatch):
    from tools.e2e import real_agent

    monkeypatch.setattr(real_agent, "RealDevice", lambda **_: pytest.fail("只有首发却开始访问设备"))
    args = ["--scenario", "agent_history_and_send", "--agent", "pi", "--rounds", "1",
            "--auth-mode", "real-host", "--device", "emulator-1234"]
    with pytest.raises(SystemExit):
        list(cli.run_scenarios(args))
    assert "至少两轮" in capsys.readouterr().err


def test_missing_process_does_not_mask_application_crash_as_timeline_timeout():
    from types import SimpleNamespace

    from tools.e2e.real_agent import RealDevice

    device = RealDevice.__new__(RealDevice)
    pid = "17509"
    exits = "pid=17508 reason=16 (PACKAGE UPDATED)\npid=17509\n reason=4 (APP CRASH(EXCEPTION)) description=保密"

    def adb(args, **kwargs):
        return SimpleNamespace(stdout=pid if "pidof" in args else exits, returncode=int("pidof" in args and not pid), stderr="")

    device._run = adb
    with pytest.raises(AssertionError, match="崩溃") as failure:
        with device.require_same_process():
            pid = ""
            raise AssertionError("等待语义条件超时")
    assert "保密" not in str(failure.value)
    assert "PACKAGE UPDATED" not in str(failure.value)
    device._run = lambda *_, **__: SimpleNamespace(stdout="", returncode=1, stderr="adb: device offline")
    with pytest.raises(AssertionError, match="设备通信"):
        device.foreground_process()
    device._run = adb
    pid = "17509"
    with pytest.raises(AssertionError, match="等待语义条件超时"):
        with device.require_same_process():
            raise AssertionError("等待语义条件超时")


def test_active_agent_requires_full_visible_name():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_agent import RealChat

    row = SemanticNode("drawer-agent-switcher", "切换助手 Pi", "OpenCode", "", (1, 1, 80, 15), (40, 8))
    chat = RealChat.__new__(RealChat)
    assert chat.active_agent([row], "opencode")
    assert not chat.active_agent([row], "code")
    assert not chat.active_agent([row], "pi")


@pytest.mark.parametrize("flags", [{"selected": True}, {"checked": True}, {"clickable": False}, {"enabled": False}])
def test_control_check_requires_actual_permission_change(flags):
    from types import SimpleNamespace

    from tools.e2e import real_controls
    from tools.e2e.core import SemanticNode

    model = SemanticNode("pill", "", "Default", "", (1, 1, 80, 15), (40, 8))
    row = SemanticNode("session_quick_control_permission_option_plan", "", "Plan", "", (1, 1, 80, 15), (40, 8),
                       **{"clickable": True, **flags})
    clicked = []
    chat = SimpleNamespace(
        MODEL="model", EFFORT="effort", PERMISSION="permission", click=lambda target, _: clicked.append(target),
        snapshot=lambda *_: None, assert_visible=lambda *_: row, wait_visible=lambda target: model if target == "permission" else row,
        press_back=lambda *_: None,
    )
    with pytest.raises(AssertionError, match="无法验证权限切换"):
        real_controls.select_plan(chat)
    assert clicked == ["permission"]


def test_available_menu_without_actual_value_is_not_ready():
    from tools.e2e.core import BySemantics, SemanticNode
    from tools.e2e.real_controls import ready_label

    def read(value):
        node = SemanticNode("picker", "", value, "", (1, 1, 80, 15), (40, 8))
        return ready_label([node], BySemantics(tag="picker"))

    assert read("跟随后端默认") is None
    assert read("Follow backend default") is None
    assert read("  ") is None
    assert read("Select model") is None
    assert read("思考强度") is None
    assert read("Permissions") is None
    assert read("2api/deepseek-flash") == "2api/deepseek-flash"


def test_changed_control_requires_exact_visible_value():
    from types import SimpleNamespace

    from tools.e2e.core import BySemantics, SemanticNode
    from tools.e2e.real_controls import check_selection

    def verify(display):
        row = SemanticNode("picker", "模型 " + display, display, "", (1, 1, 80, 15), (40, 8))

        def wait_until(_, match):
            if not match([row]):
                raise TimeoutError

        context = SimpleNamespace(wait=SimpleNamespace(wait_for_predicate=wait_until))
        chat = SimpleNamespace(ctx=context, snapshot=lambda *_: None, assert_visible=lambda *_: None)
        check_selection(chat, BySemantics(tag="picker"), "flash", "模型")

    verify("flash")
    with pytest.raises(TimeoutError):
        verify("other-flash")


def outage_driver(actions):
    from types import SimpleNamespace

    return SimpleNamespace(
        ui=SimpleNamespace(press=lambda _: None), is_stopped=lambda: True, foreground_process=lambda: 456,
        remove_reverse_tcp=lambda _: actions.append("断线"), reverse_tcp=lambda *_: actions.append("恢复"),
        start_app=lambda **_: None, hide_keyboard=lambda: None, dump_semantics=lambda: [],
    )


def outage_screen():
    """仅替换设备、界面采样与本机测试通道。实际断线、重连和电脑选择仍走验收入口。"""
    from types import SimpleNamespace

    from tools.e2e.core import BySemantics, SemanticNode

    def node(tag, label):
        return SemanticNode(tag, "", label, "", (0, 0, 80, 40), (40, 20), clickable=True)

    hosts = [node("drawer-host-option:a", "测试"), node("drawer-host-option:b", "测试B")]
    active = hosts[0]
    actions = []

    def click(target, *_):
        nonlocal active
        actions.append(target.tag)
        for row in hosts:
            if row.tag == target.tag:
                active = row

    def wait_until(_, check, **kwargs):
        roots = [*hosts, node("drawer-host-switcher", active.text), node("message-bubble:last", "OK123")]
        result = check(roots)
        assert result
        return result

    ctx = SimpleNamespace(driver=outage_driver(actions), auth=SimpleNamespace(host_name="测试", origin="http://127.0.0.1:1234"),
                          wait=SimpleNamespace(wait_for_predicate=wait_until),
                          evidence=SimpleNamespace(record_assertion=lambda *_: None))
    chat = SimpleNamespace(
        agent="pi", host="测试", ctx=ctx, events=Path(__file__), verified_answers=["OK123"],
        COMPOSER_INPUT="input", AGENTS=BySemantics(tag="agents"), HOSTS=BySemantics(tag="drawer-host-switcher"),
        DRAWER_CLOSE_BUTTON=BySemantics(tag="close"), OPEN_DRAWER_BUTTON="open",
        ensure_drawer=lambda: None, prepare=lambda *_: None, wait_visible=lambda *_, **__: None,
        wait_any=lambda options, **_: (options[0], None), snapshot=lambda *_: None, click=click,
        events_after=lambda *_: [{"code": "CONNECTION_FAILED"}],
        send_once=lambda: actions.append((chat.host, chat.agent)),
    )

    chat.assert_visible = lambda loc, *_, **kw: sample_status(actions, loc)

    def switch(agent):
        chat.agent = agent
        actions.append(agent)

    chat.switch_agent = switch
    return chat, actions


def sample_status(actions, loc):
    from types import SimpleNamespace

    if loc.text_contains:
        actions.append(loc.text_contains)
    return SimpleNamespace(enabled=False)


def test_offline_retry_must_send_the_original_draft():
    from tools.e2e import real_agent

    chat, actions = outage_screen()
    draft, verified = [], []
    chat.fill = lambda _, text, *__: draft.append(text)
    chat.finish_turn = lambda _, prompt, answer: verified.append((prompt, answer))
    real_agent.unsent_draft(chat)
    assert actions.count(("测试", "pi")) == 1
    assert actions[-1] == "chat-composer-send"
    assert actions.index("恢复") < actions.index("chat-composer-send")
    assert len(verified) == 1
    assert draft == [verified[0][0]] == [f"Reply only {verified[0][1]}. No tools."]


def test_preloaded_thread_below_footer_is_not_a_click_target():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import row_in_view

    def element(tag, top, bottom):
        return SemanticNode(tag, "", "", "", (10, top, 400, bottom), (205, (top + bottom) // 2))

    browser = element("workspace-conversation-browser", 510, 2020)
    footer = element("drawer-agent-switcher", 2021, 2160)
    assert not row_in_view(element("thread", 2017, 2149), browser, footer)
    assert row_in_view(element("thread", 1300, 1410), browser, footer)


def test_switch_after_outage_waits_for_relay_and_uses_second_hosts_only_agent():
    from tools.e2e import real_agent

    chat, events = outage_screen()
    real_agent.switch_during_disconnect(chat)
    assert events.index("恢复") < events.index("Relay") < events.index("antigravity")
    assert events.index("drawer-host-option:b") < events.index(("测试B", "pi")) < events.index("drawer-host-option:a")
    assert chat.host == "测试"


def test_message_order_is_checked_during_list_repositioning():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import ordered_turn

    def row(text, y):
        return SemanticNode("message-bubble:" + text, "", text, "", (1, y, 90, y + 40), (45, y + 20))

    question, answer = row("question", 140), row("answer", 300)
    assert ordered_turn([answer], "question", "answer") is False
    assert ordered_turn([question, answer], "question", "answer")
    with pytest.raises(AssertionError):
        ordered_turn([row("question", 550), answer], "question", "answer")
    with pytest.raises(AssertionError):
        ordered_turn([question, row("question", 190), answer], "question", "answer")


def test_named_option_ignores_earlier_host_and_identical_labels_outside_menu():
    from tools.e2e.core import BySemantics, SemanticNode
    from tools.e2e.real_controls import named_option

    def row(tag, label="", **flags):
        return SemanticNode(tag, "", label, "", (0, 0, 80, 40), (40, 20), **flags)

    selector = BySemantics(tag_prefix="remote-host-item:", clickable=True)
    other = row("remote-host-item:b", "验收B", clickable=True)
    label = row("标题", "验收")
    primary = row("remote-host-item:a", children=(label,), clickable=True)
    assert named_option([other, label, primary], selector, "验收") == primary.tag
    assert named_option([label, other], selector, "验收") is None
    assert named_option([primary, primary], selector, "验收") is None


def test_model_target_never_uses_composer_label_or_substring_of_another_model():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_agent import RealChat

    def row(tag, text):
        return SemanticNode(tag, "", text, "", (0, 0, 80, 40), (40, 20), clickable=True)

    selector = row("unified_composer_model_selector", "flash")
    other = row("unified_composer_model_option_p/other-flash", "other-flash")
    exact = row("unified_composer_model_option_p/flash", "Flash")
    assert RealChat.model_row([selector, other], "flash") is None
    assert RealChat.model_row([selector, other, exact], "flash").tag == exact.tag
    assert RealChat.model_row([selector, other, exact], "p/flash").tag == exact.tag
    nested = row("unified_composer_model_option_other/p/flash", "Flash")
    alias = row("unified_composer_model_option_other/flash", "p/flash")
    assert RealChat.model_row([nested], "p/flash") is None
    assert RealChat.model_row([alias], "p/flash") is None


def test_foreground_cannot_send_to_a_different_thread():
    from types import SimpleNamespace

    from tools.e2e import real_agent
    from tools.e2e.core import SemanticNode

    previous = "OK10203040"
    other = SemanticNode("message-bubble:other", "", "OK50607080", "", (1, 1, 80, 15), (40, 8))
    driver = SimpleNamespace(
        foreground_process=lambda: 100, is_stopped=lambda: True, start_app=lambda **_: None,
        ui=SimpleNamespace(press=lambda _: None),
    )

    def wait_until(_, check, **kwargs):
        if not check([other]):
            raise TimeoutError

    ctx = SimpleNamespace(driver=driver, wait=SimpleNamespace(wait_for_predicate=wait_until),
                          evidence=SimpleNamespace(record_assertion=lambda *_: None))
    chat = SimpleNamespace(
        ctx=ctx, verified_answers=[previous], send_once=lambda: pytest.fail("未确认原会话便尝试发送"),
        assert_visible=lambda *_, **__: None,
    )
    with pytest.raises(TimeoutError):
        real_agent.background_cycle(chat, False)


def test_native_choice_needs_operable_row_and_keeps_current_selection():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import visible_choice

    def entry(value, **flags):
        return SemanticNode("option_" + value, "", value, "", (0, 0, 80, 40), (40, 20), **flags)

    rows = [
        entry("当前", clickable=True), entry("已选", clickable=True, checked=True),
        entry("只有文案"), entry("不可用", clickable=True, enabled=False),
    ]
    assert visible_choice(rows, "option_", "当前") is None
    target = entry("可切换", clickable=True)
    assert visible_choice([*rows, target], "option_", "当前") == (target, "可切换")


def test_older_reply_cannot_jump_to_the_bottom_when_history_pages_move():
    from tools.e2e.core import SemanticNode
    from tools.e2e.real_controls import ordered_turn

    def row(value, y):
        return SemanticNode("message-bubble:" + value, "", value, "", (1, y, 90, y + 12), (45, y + 6))

    replies = ["OK" + str(i) for i in range(1, 10)]
    current = [row("问10", 140), row("OK10", 210)]
    assert ordered_turn(current, "问10", "OK10", replies)
    assert ordered_turn([row("OK9", 70), *current], "问10", "OK10", replies)
    with pytest.raises(AssertionError, match="上一轮"):
        ordered_turn([row("OK3", 70), *current], "问10", "OK10", replies)


def test_recording_rotates_before_emulator_deadline_and_checks_every_segment(tmp_path, monkeypatch):
    import time
    from types import SimpleNamespace

    from tools.e2e.real_agent import RealDevice

    now = [0.0]
    device = RealDevice("emulator-example")
    calls = []
    device.recording_command = lambda *args: calls.append(args)
    device.ui = SimpleNamespace(dump_hierarchy=lambda **kwargs: "<hierarchy/>")
    monkeypatch.setattr("shutil.which", lambda command: command)
    monkeypatch.setattr(time, "monotonic", lambda: now[0])
    checked = []
    monkeypatch.setattr("tools.e2e.streaming.subprocess.run", lambda args, **kwargs:
                        checked.append(args[-1]) or SimpleNamespace(stdout="2", returncode=0))
    first = tmp_path / "screen.webm"
    with device.recording(first):
        for now[0] in (4, 130, 140, 270):
            device.dump_semantics()
    assert [c[0] for c in calls] == ["start", "stop"] * 3
    names = [c[-1] for c in calls if c[0] == "start"]
    assert names[0] == str(first) and len(set(names)) == 3
    assert checked == names
