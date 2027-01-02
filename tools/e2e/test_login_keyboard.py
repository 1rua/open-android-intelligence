"""自建登录时，虚拟键盘会把后续输入框挤出可访问窗口。"""

from tools.e2e.core import E2ERuntimeContext, EvidenceRecorder, IsolatedAuthEndpoint, SemanticNode, SmartWait
from tools.e2e.pages import HomeScreen


class LoginWindow:
    def __init__(self):
        self.values = []
        self.keyboard = False
        self.submitted = False

    def dump_semantics(self):
        if self.submitted:
            tags = ["chat-workbench-root"]
        else:
            tags = ["remote-login-card", "remote-self-hosted-login", "remote-login-origin-input"]
            if not self.keyboard or len(self.values) >= 2:
                tags.append("remote-login-account-input")
            if not self.keyboard or len(self.values) >= 3:
                tags.append("remote-login-password-input")
            if not self.keyboard and len(self.values) == 3:
                tags.append("remote-login-submit")
        return [SemanticNode(tag, "", "", "", (0, 0, 80, 80), (40, 40)) for tag in tags]

    def tap_point(self, _x, _y):
        self.submitted = len(self.values) == 3 and not self.keyboard

    def input_text(self, value, *, clear_first):
        assert clear_first
        self.values.append(value)
        self.keyboard = True

    def hide_keyboard(self):
        self.keyboard = False
        return True

    def capture_screenshot_bytes(self):
        return b""


def test_keyboard_never_hides_next_credential_or_submit_button():
    window = LoginWindow()
    auth = IsolatedAuthEndpoint("local-sim", "http://127.0.0.1", "fixture", "fixture-pass")
    wait = SmartWait(window, default_timeout=0.25, poll_interval=0.01)
    page = HomeScreen(E2ERuntimeContext(window, wait, EvidenceRecorder(), auth))
    page.connect_with_isolated_endpoint(auth, timeout=1.0)
    assert window.values == [auth.origin, auth.fixture_account, auth.fixture_token]
    assert window.submitted


def test_partly_obscured_password_must_not_overwrite_account():
    class Overlap(LoginWindow):
        def dump_semantics(self):
            nodes = super().dump_semantics()
            if self.keyboard:
                for tag in ("remote-login-account-input", "remote-login-password-input"):
                    nodes.append(SemanticNode(tag, "", "", "", (0, 80, 80, 84), (40, 82)))
            return nodes

        def tap_point(self, x, y):
            assert not self.keyboard, "键盘遮住了输入框的可点击区域"
            super().tap_point(x, y)

    window = Overlap()
    auth = IsolatedAuthEndpoint("local-sim", "http://127.0.0.1", "fixture", "fixture-pass")
    wait = SmartWait(window, default_timeout=0.25, poll_interval=0.01)
    page = HomeScreen(E2ERuntimeContext(window, wait, EvidenceRecorder(), auth))
    page.connect_with_isolated_endpoint(auth, timeout=1.0)
    assert window.submitted
