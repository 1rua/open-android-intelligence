"""真实验收仅替换设备，检查目录歧义和切换中途是否还会误点。"""

from types import SimpleNamespace

import pytest

from tools.e2e.core import E2ERuntimeContext, EvidenceRecorder, SemanticNode, SmartWait
from tools.e2e.real_agent import RealChat


def row(tag, text="", y=20, **flags):
    return SemanticNode(tag, "", text, "", (0, y - 10, 80, y + 10), (40, y), **flags)


def drawer(*items):
    search = row("search", editable=True)
    return [
        row("chat-workbench-root"),
        row("workspace-conversation-browser", children=(search,)),
        row("drawer-host-switcher", "验收"),
        row("drawer-agent-switcher", "Pi", 300),
        row("workspace-group-header:test", children=(row("", "验收"), row("", "当前"))),
        *items,
    ]


class DirectoryDevice:
    def __init__(self, roots):
        self.roots = roots
        self.taps = []
        self.sent = []
        self.substitute = None
        self.written = []
        self.after_input = []

    def dump_semantics(self):
        return self.roots

    def start_app(self, **options):
        assert not options["clear_data"]

    def hide_keyboard(self):
        return False

    def capture_screenshot_bytes(self):
        return b""

    def input_text(self, value, *, clear_first):
        assert clear_first
        self.written.append(value)
        self.roots = [
            row("chat-composer-input", self.substitute or value, y=120),
            row("chat-composer-send", y=160, clickable=True),
            *self.after_input,
        ]

    def tap_point(self, _x, y):
        self.taps.append(y)
        if y == 160:
            self.sent.append(self.roots[0].text)
            self.roots = [row("chat-timeline"), row("chat-composer-input")]
        elif y == 120:
            if self.roots[0].tag == "chat-composer-input":
                return
            self.roots = [
                row("chat-composer-input", y=120),
                row("unified_composer_model_selector", "测试模型"),
                row("unified_composer_effort_selector", "高"),
                row("chat-welcome-empty"),
            ]
        else:
            self.roots = drawer()


def real_chat(tmp_path, roots):
    driver = DirectoryDevice(roots)
    context = E2ERuntimeContext(driver, SmartWait(driver, poll_interval=0), EvidenceRecorder(),
                                SimpleNamespace(), report_dir=tmp_path)
    chat = RealChat(context)
    chat.host = "验收"
    chat.agent = "pi"
    chat.verified_answers = []
    return chat, driver


def test_connect_uses_the_configured_host_even_when_it_is_second(tmp_path):
    chat, driver = real_chat(tmp_path, [
        row("remote-login-root"),
        row("remote-host-item:b", "验收B", 50, clickable=True),
        row("remote-host-item:a", "验收", 100, clickable=True),
    ])
    chat.connect("pi")
    assert driver.taps == [100]


@pytest.mark.parametrize("extra", [
    row("workspace-group-header:duplicate", "验收"),
    row("drawer-agent-switcher", "OpenCode"),
    row("drawer-host-switcher", "验收B"),
    row("drawer-host-switching-indicator"),
    row("drawer-agent-switching-indicator"),
])
def test_prepare_does_not_create_when_the_target_is_uncertain(tmp_path, extra):
    chat, driver = real_chat(tmp_path, drawer(extra, row("workspace-group-create:test", y=120, clickable=True)))
    with pytest.raises(AssertionError, match="工作区|助手|电脑"):
        chat.prepare()
    assert not driver.taps


def test_workspace_must_belong_to_the_current_agent_even_if_the_description_matches(tmp_path):
    chat, driver = real_chat(tmp_path, drawer())
    driver.roots[3] = SemanticNode("drawer-agent-switcher", "切换助手 Pi", "OpenCode", "", (1, 1, 80, 15), (40, 8))
    assert not chat.active_agent(driver.roots, "pi")
    with pytest.raises(AssertionError, match="助手"):
        chat.project(driver.roots)


def test_workspace_accepts_the_only_matching_title_with_a_single_agent(tmp_path):
    chat, driver = real_chat(tmp_path, drawer(row("workspace-group-header:other", "其他电脑")))
    assert chat.project(driver.roots).tag == "workspace-group-header:test"


PROMPT = "Reply only OK12345678. No tools."


@pytest.mark.parametrize("threads", [
    [row("workspace-thread:test:a", PROMPT), row("workspace-thread:test:b", PROMPT, selected=True)],
    [row("workspace-thread:test:a", PROMPT), row("workspace-thread:test:b", "其他", selected=True)],
    [row("workspace-thread:test:a", PROMPT), row("workspace-thread:other:b", "其他", selected=True)],
    [row("workspace-thread:test:old", PROMPT, selected=True)],
])
def test_history_does_not_reopen_a_conflict_or_an_existing_thread(tmp_path, threads):
    chat, driver = prepared_history(tmp_path, threads)
    with pytest.raises(AssertionError, match="会话"):
        chat.locate_sent_thread()
    assert not driver.taps


def prepared_history(tmp_path, threads):
    chat, driver = real_chat(tmp_path, drawer(
        row("workspace-thread:test:old", "先前会话"),
        row("workspace-group-create:test", y=120, clickable=True),
    ))
    chat.prepare()
    chat.first_prompt = PROMPT
    driver.roots = drawer(*threads)
    driver.taps = []
    return chat, driver


@pytest.mark.parametrize("title,selected", [(PROMPT, False), ("助手生成的标题", True), (PROMPT, True)])
def test_history_keeps_a_unique_new_thread(tmp_path, title, selected):
    target = row("workspace-thread:test:current", title, selected=selected)
    chat, _ = prepared_history(tmp_path, [target])
    assert chat.locate_sent_thread() == target.tag


def test_send_accepts_only_the_original_input(tmp_path):
    chat, driver = real_chat(tmp_path, [row("chat-composer-input", y=120), row("chat-welcome-empty")])
    chat.send_message(PROMPT)
    assert driver.sent == [PROMPT]
    driver.roots = [row("chat-composer-input", y=120), row("chat-welcome-empty")]
    driver.substitute = "其他原稿"
    with pytest.raises(AssertionError, match="原稿"):
        chat.send_message(PROMPT)
    assert driver.sent == [PROMPT]


def test_draft_replaced_during_the_last_capture_cannot_be_sent(tmp_path):
    chat, driver = real_chat(tmp_path, [row("chat-composer-input", y=120), row("chat-welcome-empty")])
    seen_draft = False

    def capture():
        nonlocal seen_draft
        if driver.roots[0].text == PROMPT:
            if seen_draft:
                driver.roots[0] = row("chat-composer-input", "稍后恢复的原稿", y=120)
            seen_draft = True
        return b""

    driver.capture_screenshot_bytes = capture
    with pytest.raises(AssertionError, match="原稿"):
        chat.send_message(PROMPT)
    assert not driver.sent


def test_workspace_changed_during_capture_cannot_be_used(tmp_path):
    chat, driver = real_chat(tmp_path, drawer(row("workspace-group-create:test", y=120, clickable=True)))

    def capture():
        if driver.roots[2].tag == "drawer-host-switcher":
            driver.roots[2] = row("drawer-host-switcher", "验收B")
        return b""

    driver.capture_screenshot_bytes = capture
    with pytest.raises(AssertionError, match="电脑"):
        chat.prepare()
    assert not driver.taps


def test_host_reordering_during_capture_cannot_connect_to_the_first_row(tmp_path):
    chat, driver = real_chat(tmp_path, [
        row("remote-login-root"),
        row("remote-host-item:b", "验收B", 50, clickable=True),
        row("remote-host-item:a", "验收", 100, clickable=True),
    ])

    def reorder():
        driver.roots[1:] = [
            row("remote-host-item:a", "验收", 50, clickable=True),
            row("remote-host-item:b", "验收B", 100, clickable=True),
        ]
        return b""

    driver.capture_screenshot_bytes = reorder
    driver.tap_point = lambda *_: pytest.fail("误点重排的电脑")
    with pytest.raises(AssertionError, match="目标|电脑"):
        chat.connect("pi")
    assert not driver.taps


def test_create_cannot_accept_the_old_conversation(tmp_path):
    chat, driver = real_chat(tmp_path, drawer(row("workspace-group-create:test", y=120, clickable=True)))
    original = driver.tap_point

    def stale(x, y):
        original(x, y)
        driver.roots.append(row("message-bubble:old", "旧会话"))

    driver.tap_point = stale
    with pytest.raises(AssertionError, match="会话"):
        chat.prepare()
    assert not driver.written


def test_focus_cannot_overwrite_a_restored_draft(tmp_path):
    chat, driver = real_chat(tmp_path, [row("chat-composer-input", y=120), row("chat-welcome-empty")])
    original = driver.tap_point

    def restore(x, y):
        original(x, y)
        if y == 120:
            driver.roots[0] = row("chat-composer-input", "原有输入", y=120)

    driver.tap_point = restore
    with pytest.raises(AssertionError, match="原稿"):
        chat.send_message(PROMPT)
    assert not driver.written and not driver.sent


@pytest.mark.parametrize("changed", [
    row("drawer-host-switcher", "验收B"),
    row("drawer-agent-switcher", "OpenCode"),
    row("workspace-thread:test:other", "旧会话", selected=True),
    row("message-bubble:old", "旧会话"),
])
def test_changed_destination_after_input_blocks_send(tmp_path, changed):
    chat, driver = real_chat(tmp_path, [row("chat-composer-input", y=120), row("chat-welcome-empty")])
    driver.after_input = [changed]
    with pytest.raises(AssertionError, match="电脑|助手|会话"):
        chat.send_message(PROMPT)
    assert not driver.sent


def test_followup_requires_last_reply_and_rejects_conflicting_history(tmp_path):
    previous = row("message-bubble:last", "OK12345678")
    chat, driver = real_chat(tmp_path, [row("chat-composer-input", y=120), previous])
    chat.verified_answers = [previous.text]
    driver.after_input = [row("message-bubble:other", "其他内容")]
    with pytest.raises(AssertionError, match="会话"):
        chat.send_message(PROMPT)
    assert not driver.sent


@pytest.mark.parametrize("title,selected", [
    ("Reply only OK11111111. No tools.", True),
    ("Reply only OK123456789. No tools.", True),
])
def test_selected_thread_with_a_different_round_is_not_our_turn(tmp_path, title, selected):
    chat, driver = prepared_history(tmp_path, [row("workspace-thread:test:wrong", title, selected=selected)])
    with pytest.raises(AssertionError, match="会话"):
        chat.locate_sent_thread()
    assert not driver.taps


def test_longer_round_number_is_not_matched_by_prefix(tmp_path):
    wrong = row("workspace-thread:test:wrong", "Reply only OK123456789. No tools.")
    ours = row("workspace-thread:test:ours", "助手生成的标题", selected=True)
    chat, _ = prepared_history(tmp_path, [wrong, ours])
    assert chat.locate_sent_thread() == ours.tag


def test_host_renamed_during_capture_cannot_be_selected(tmp_path):
    from tools.e2e.real_controls import select_host

    chat, driver = real_chat(tmp_path, drawer(row("drawer-host-refresh", y=40),
                                             row("drawer-host-option:b", "验收B", 50, clickable=True)))
    def click(_, y):
        driver.taps.append(y)
        if y == 50:
            raise AssertionError("误点")

    driver.tap_point = click

    captures = []

    def switch():
        captures.append(len(driver.taps))
        if driver.taps == [20, 40] and captures.count(2) == 2:
            driver.roots[-1] = row("drawer-host-option:b", "其他", 50, clickable=True)
        return b""

    driver.capture_screenshot_bytes = switch
    chat.wait_visible = lambda *_args, **_kwargs: None
    with pytest.raises(AssertionError, match="电脑"):
        select_host(chat, "验收B")
    assert 50 not in driver.taps


def test_outage_followup_accepts_our_visible_selected_thread(tmp_path):
    chat, driver = real_chat(tmp_path, drawer(row("workspace-group-create:test", y=120)))
    chat.prepare()
    chat.events = tmp_path / "events.jsonl"
    chat.events.touch()
    chat.finish_turn = lambda _offset, _prompt, answer: chat.verified_answers.append(answer)
    chat.send_once()
    driver.roots = [row("chat-composer-input", y=120), row("message-bubble:last", chat.verified_answers[-1]),
                    row("workspace-thread:test:new", driver.sent[0], selected=True)]
    chat.send_message(PROMPT)
    assert len(driver.sent) == 2
