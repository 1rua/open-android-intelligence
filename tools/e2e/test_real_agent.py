"""真实 Host 场景绝不能误连模拟后端或清空日用机。"""

import json
import os
import shutil
import subprocess
from pathlib import Path

import pytest

from tools.e2e import run as cli


def verify_archive(tmp_path, events, *, fail=False):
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
  async start() {}
  async close() {}
  acpStatus() { return {state: 'ready'} }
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
               CHECK_FAILURE="yes" if fail else "")
    command = Path(__file__).with_name("verify_agent_history.mjs")
    return subprocess.run(["node", command, "pi", tmp_path], capture_output=True, text=True, env=env, timeout=10)


def test_archive_skips_tool_only_frames_without_hiding_duplicate_replies(tmp_path):
    def event(role, content):
        return {"event": {"data": {"message": {"role": role, "content": content}}}}

    records = [
        event("user", [{"type": "text", "text": "Reply only OK123. No tools."}]),
        event("assistant", [{"type": "tool_call"}]), event("assistant", None),
        event("assistant", [{"type": "text", "text": "OK123"}]),
    ]
    checked = verify_archive(tmp_path, records)
    assert checked.returncode == 0, checked.stderr
    assert json.loads((tmp_path / "archive.json").read_text())["observed"] == 2
    repeated = verify_archive(tmp_path, [*records, records[-1]])
    assert repeated.returncode != 0
    assert not json.loads((tmp_path / "archive.json").read_text())["passed"]


def test_archive_failure_names_the_phase_without_external_error_text(tmp_path):
    failure = verify_archive(tmp_path, [], fail=True)
    assert failure.returncode != 0
    assert "读取原生历史" in failure.stderr
    assert "undefined" not in failure.stderr and "private upstream details" not in failure.stderr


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
    from tools.e2e.real_agent import assert_unique_turn

    assert len([s for s in cli._available_scenarios() if s.startswith("agent_")]) >= 6
    turn = [SemanticNode(f"message-bubble:{text}", "", text, "", (1, 1, 80, 15), (40, 8)) for text in ("question", "answer")]
    assert_unique_turn(turn, "question", "answer")
    for index in (0, 1):
        with pytest.raises(AssertionError):
            assert_unique_turn([*turn, turn[index]], "question", "answer")
        with pytest.raises(AssertionError):
            assert_unique_turn(turn[index:], "question", "missing")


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


def test_offline_retry_must_send_the_original_draft(monkeypatch):
    from contextlib import nullcontext
    from types import SimpleNamespace

    from tools.e2e import real_agent

    monkeypatch.setattr(real_agent, "temporary_outage", lambda _: nullcontext())
    draft, clicked, verified = [], [], []
    driver = SimpleNamespace(hide_keyboard=lambda: None, dump_semantics=lambda: [])
    chat = SimpleNamespace(
        ctx=SimpleNamespace(driver=driver), events=Path(__file__), COMPOSER_INPUT="input",
        fill=lambda _, text, *__: draft.append(text), assert_visible=lambda *_, **__: SimpleNamespace(enabled=False),
        snapshot=lambda *_: None, events_after=lambda *_: [], click=lambda target, *_: clicked.append(target.tag),
        finish_turn=lambda _, prompt, answer: verified.append((prompt, answer)), send_once=lambda: pytest.fail("替换了原稿"),
    )
    real_agent.unsent_draft(chat)
    assert clicked == ["chat-composer-send"]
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


def test_switch_after_outage_waits_for_relay_and_uses_second_hosts_only_agent(monkeypatch):
    from contextlib import nullcontext
    from types import SimpleNamespace

    from tools.e2e import real_agent
    from tools.e2e.core import SemanticNode

    events = []
    host = SemanticNode("drawer-host-option:b", "", "测试B", "", (0, 0, 80, 40), (40, 20))
    driver = SimpleNamespace(foreground_process=lambda: 456)
    wait = SimpleNamespace(wait_for_predicate=lambda _, check, **kw: check([host]))
    chat = SimpleNamespace(
        agent="pi", host="测试", ctx=SimpleNamespace(driver=driver, auth=SimpleNamespace(host_name="测试"), wait=wait),
        AGENTS="助手", HOSTS="电脑", DRAWER_CLOSE_BUTTON="关闭侧栏", ensure_drawer=lambda: None,
        click=lambda *_: None, snapshot=lambda *_: None, prepare=lambda *_: None,
        assert_visible=lambda loc, *_, **kw: events.append(loc.text_contains) if loc.text_contains else None,
        send_once=lambda: events.append((chat.host, chat.agent)),
    )

    def switch(agent):
        chat.agent = agent
        events.append(agent)

    chat.switch_agent = switch
    monkeypatch.setattr(real_agent, "temporary_outage", lambda chat: nullcontext())
    monkeypatch.setattr(real_agent.real_controls, "select_host", lambda chat, host: setattr(chat, "host", host))
    real_agent.switch_during_disconnect(chat)
    assert events[:2] == ["Relay", "antigravity"]
    assert events[-1] == ("测试B", "pi")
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
