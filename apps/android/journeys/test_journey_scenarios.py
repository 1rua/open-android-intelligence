"""从生产 Journey XML 驱动专项用例的 CLI 黑盒回归。"""

import json
import xml.etree.ElementTree as ET

from test_run_test_suite import JOURNEYS, JourneyCliFixture


class JourneyScenarioTest(JourneyCliFixture):
    def test_mod_07_opens_settings_and_safe_security_page(self):
        case = self.real_journey("MOD-07")
        categories = ["外观与交互", "连接与账号", "通知与提醒", "设备能力（测试中）", "安全与隐私", "高级设置与关于"]
        pages = {
            "main": [{"content-desc": "设置", "center": "[10, 10]"}],
            "settings": [
                {"text": label, "center": f"[20, {20 + index * 20}]"} for index, label in enumerate(categories)
            ],
            "security": [
                {"text": "开发者信任模式", "checked": False},
                {"text": "紧急停止所有插件", "enabled": True},
                {"text": "授权与调用记录"},
            ],
        }
        completed = self.run_suite(
            [case],
            pages=pages,
            transitions={
                "main": {"10,10": "settings"},
                "settings": {"20,100": "security", "KEYCODE_BACK": "main"},
                "security": {"KEYCODE_BACK": "settings"},
            },
        )
        result = self.case_result("MOD-07")
        actions = ET.parse(JOURNEYS / case["journeyFile"]).getroot().findall("actions/action")
        self.assertEqual([step["action"] for step in result["results"]], [action.text.strip() for action in actions])
        self.assertEqual(result["results"][0]["status"], "PASSED")
        self.assertEqual(result["results"][5]["status"], "PASSED")
        self.assertEqual(result["status"], "UNVERIFIED")
        taps = [call[4:] for call in self.calls() if call[:4] == ["adb", "shell", "input", "tap"]]
        self.assertEqual(taps, [["10", "10"], ["20", "100"]])
        self.assertNotEqual(completed.returncode, 0)

    def test_multiple_online_devices_without_a_target_do_not_change_network(self):
        case = self.real_journey("EXC-01")
        completed = self.run_suite([case], serial="", devices="serial-a\tdevice\nserial-b\tdevice")
        self.assertEqual(self.case_result("EXC-01")["status"], "UNVERIFIED")
        self.assertEqual(self.calls(), [["adb", "devices"]])
        self.assertNotEqual(completed.returncode, 0)

    def test_offline_case_restores_both_radios_after_partial_command_failure(self):
        case = self.real_journey("EXC-01")
        completed = self.run_suite([case], adb_failures=[(["shell", "svc", "data", "disable"], 32)])
        radio_commands = [call[3:] for call in self.calls() if call[:3] == ["adb", "shell", "svc"]]
        self.assertEqual(
            radio_commands, [["wifi", "disable"], ["data", "disable"], ["wifi", "enable"], ["data", "enable"]]
        )
        self.assertEqual(self.case_result("EXC-01")["status"], "FAILED")
        self.assertEqual(
            json.loads((self.root / "device-state.json").read_text())["radios"], {"wifi": "1", "data": "1"}
        )
        self.assertNotEqual(completed.returncode, 0)

    def test_focus_is_required_even_when_tap_exits_zero(self):
        case = self.write_journey(
            "EXC-08",
            [
                'Click the "网关地址" input field',
                'Type "https://server-error-500.example.local:8443" into the "网关地址" field',
            ],
        )
        self.run_suite([case], pages={"main": [self.address_field()]}, skip_focus_effect=True)
        result = self.case_result("EXC-08")
        self.assertEqual([step["status"] for step in result["results"]], ["FAILED", "UNVERIFIED"])
        self.assertFalse(any(call[:4] == ["adb", "shell", "input", "text"] for call in self.calls()))

    def test_input_exit_zero_with_no_field_change_is_failed(self):
        case = self.write_journey(
            "EXC-08",
            [
                'Click the "网关地址" input field',
                'Type "https://server-error-500.example.local:8443" into the "网关地址" field',
            ],
        )
        self.run_suite([case], pages={"main": [self.address_field()]}, skip_input_effect=True)
        result = self.case_result("EXC-08")
        self.assertEqual([step["status"] for step in result["results"]], ["PASSED", "FAILED"])
        self.assertTrue(any(call[:4] == ["adb", "shell", "input", "text"] for call in self.calls()))

    @staticmethod
    def address_field():
        return {"content-desc": "网关地址", "editable": True, "focused": False, "center": "[20, 30]", "text": ""}

    def test_offline_restores_original_disabled_state_after_actions(self):
        case = self.real_journey("EXC-01")
        field = self.address_field()
        completed = self.run_suite([case], pages={"main": [field]}, radios={"wifi": "1", "data": "0"})
        result = self.case_result("EXC-01")
        self.assertEqual([step["status"] for step in result["results"][:4]], ["PASSED", "PASSED", "PASSED", "FAILED"])
        self.assertEqual(result["status"], "FAILED")
        self.assertIn(["adb", "shell", "dumpsys", "connectivity"], self.calls())
        self.assertIn(["adb", "shell", "svc", "wifi", "enable"], self.calls())
        self.assertNotIn(["adb", "shell", "svc", "data", "enable"], self.calls())
        state = json.loads((self.root / "device-state.json").read_text())
        self.assertEqual(state["radios"], {"wifi": "1", "data": "0"})
        self.assertEqual(state["layout"][0]["text"], "https://192.0.2.1:8443")
        self.assertNotEqual(completed.returncode, 0)

    def test_offline_rejects_remote_transport_before_disabling_radios(self):
        case = self.real_journey("EXC-01")
        completed = self.run_suite([case], devpath="unknown")
        self.assertEqual(self.case_result("EXC-01")["status"], "UNVERIFIED")
        self.assertFalse(any(call[:3] == ["adb", "shell", "svc"] for call in self.calls()))
        self.assertNotEqual(completed.returncode, 0)

    def test_rapid_send_checks_crash_log_and_composer_without_claiming_deduplication(self):
        case = self.real_journey("EXC-05")
        composer = {**self.address_field(), "content-desc": "输入消息或 / 命令..."}
        pages = {
            "main": [composer, {"text": "发送", "center": "[80, 90]"}],
            "sent": [{**composer, "text": ""}],
        }
        completed = self.run_suite([case], pages=pages, transitions={"main": {"rapid taps": "sent"}}, crash_page="sent")
        result = self.case_result("EXC-05")
        self.assertEqual([step["status"] for step in result["results"]], ["PASSED"] * 4 + ["UNVERIFIED"] * 2)
        self.assertEqual(self.calls().count(["adb", "logcat", "-b", "crash", "-d"]), 2)
        self.assertIn(["adb", "shell", " && ".join(["input tap 80 90"] * 5)], self.calls())
        self.assertEqual(result["status"], "FAILED")
        self.assertNotEqual(completed.returncode, 0)
