"""通过原 CLI、清单和 XML 验证执行结果，只替换外部 Android 工具。"""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

JOURNEYS = Path(__file__).resolve().parent

# 设备替身在各个子进程间保留页面、输入框和网络状态。
FAKE_TOOL = r"""
import json
import os
import re
import shlex
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

name = Path(sys.argv[0]).name
args = sys.argv[1:]
config_file = Path(os.environ["JOURNEY_FIXTURE"])
config = json.loads(config_file.read_text())
state_file = config_file.with_name("device-state.json")
state = json.loads(state_file.read_text()) if state_file.exists() else {
    "page": "main", "layout": config.get("pages", {}).get("main", []),
    "radios": config.get("radios", {"wifi": "1", "data": "1"}),
}
with Path(config["calls"]).open("a") as calls:
    calls.write(json.dumps([name, *args]) + "\n")

if name == "android":
    print(config.get("layout", json.dumps(state["layout"])))
    sys.exit(config.get("layout_exit", 0))
if args == ["devices"]:
    print("List of devices attached")
    print(config["devices"])
elif config.get("expected_serial") and os.environ.get("ANDROID_SERIAL") != config["expected_serial"]:
    print("adb operation is not pinned to the selected device", file=sys.stderr)
    sys.exit(2)
elif args == ["get-devpath"]:
    print(config.get("devpath", "usb:1-1"))
elif args[:3] == ["shell", "am", "start"]:
    print(config.get("launch_output", "Status: ok"))
elif args[:2] == ["exec-out", "screencap"]:
    sys.stdout.buffer.write(b"\x89PNG\r\n\x1a\nfixture")
elif args[:1] == ["logcat"]:
    print("fixture logcat")
    if args[1:3] == ["-b", "crash"] and state["page"] == config.get("crash_page"):
        print("Process: com.openandroidintelligence.mobile, PID: 1234")
elif args == ["exec-out", "uiautomator", "dump", "/dev/tty"]:
    tree = ET.Element("hierarchy")
    layout = json.loads(config["layout"]) if "layout" in config else state["layout"]
    for node in layout.get("nodes", []) if isinstance(layout, dict) else layout:
        attrs = {key: str(value).lower() if isinstance(value, bool) else str(value) for key, value in node.items()}
        if "center" in node:
            x, y = map(int, re.findall(r"\d+", node["center"]))
            attrs["bounds"] = f"[{x-5},{y-5}][{x+5},{y+5}]"
        ET.SubElement(tree, "node", attrs)
    print(ET.tostring(tree, encoding="unicode"))
elif args == ["shell", "dumpsys", "connectivity"]:
    default = config.get("default_network", "none" if set(state["radios"].values()) == {"0"} else "101")
    print(f"Active default network: {default}")
elif args[:2] == ["shell", "getprop"]:
    print(config.get("multisim", ""))
elif args[:4] == ["shell", "settings", "get", "global"]:
    if args[4] == "multi_sim_data_call":
        print(config.get("subscription", "null"))
    else:
        settings = {"wifi_on": "wifi", "mobile_data": "data", "mobile_data2": "data"}
        print(state["radios"].get(settings.get(args[4]), "null"))
elif args[:2] == ["shell", "svc"] and args[2:] != config.get("skip_radio_effect"):
    state["radios"][args[2]] = "1" if args[3] == "enable" else "0"
elif args[:3] == ["shell", "input", "tap"]:
    page = config.get("transitions", {}).get(state["page"], {}).get(",".join(args[3:]))
    if page:
        state.update(page=page, layout=config["pages"][page])
    elif not config.get("skip_focus_effect"):
        for field in state["layout"]:
            if field.get("editable"):
                field["focused"] = re.findall(r"\d+", field.get("center", "")) == args[3:]
elif args[:3] == ["shell", "input", "keyevent"]:
    page = config.get("transitions", {}).get(state["page"], {}).get(args[3])
    if page:
        state.update(page=page, layout=config["pages"][page])
    elif args[3] == "KEYCODE_MOVE_END" and all(key == "KEYCODE_DEL" for key in args[4:]):
        for field in state["layout"]:
            if field.get("focused"):
                field["text"] = ""
elif args[:3] == ["shell", "input", "text"] and not config.get("skip_input_effect"):
    for field in state["layout"]:
        if field.get("focused"):
            value = shlex.split(args[3])[0].replace("%s", " ")
            field["text"] = field.get("text", "") + ("•" * len(value) if field.get("password") else value)

elif len(args) == 2 and args[0] == "shell" and args[1].startswith("input tap "):
    page = config.get("transitions", {}).get(state["page"], {}).get("rapid taps")
    if page:
        state.update(page=page, layout=config["pages"][page])

state_file.write_text(json.dumps(state))
for prefix, exit_code in config.get("adb_failures", []):
    if args[:len(prefix)] == prefix:
        print("fixture command failure", file=sys.stderr)
        sys.exit(exit_code)
"""


class JourneyCliFixture(unittest.TestCase):
    def setUp(self):
        # 临时输入和产物放在已忽略的回收目录，保留失败现场供复核。
        trash = JOURNEYS.parents[2] / ".worktrees/trash"
        trash.mkdir(parents=True, exist_ok=True)
        self.root = Path(tempfile.mkdtemp(prefix="journey-cli-", dir=trash))
        self.journeys = self.root / "apps/android/journeys"
        self.journeys.mkdir(parents=True)
        for source in JOURNEYS.glob("*.py"):
            if not source.name.startswith("test_"):
                shutil.copyfile(source, self.journeys / source.name)
        self.bin_dir = self.root / "fake bin"
        self.bin_dir.mkdir()
        for name in ("adb", "android"):
            tool = self.bin_dir / name
            tool.write_text(f"#!{sys.executable}\n{FAKE_TOOL}", encoding="utf-8")
            tool.chmod(0o755)
        self.calls_file = self.root / "calls.jsonl"

    def write_journey(self, case_id, actions):
        journey = ET.Element("journey", name=case_id)
        ET.SubElement(journey, "description").text = "CLI 回归用例"
        steps = ET.SubElement(journey, "actions")
        for action in actions:
            ET.SubElement(steps, "action").text = action
        filename = f"{case_id}.journey.xml"
        ET.ElementTree(journey).write(self.journeys / filename, encoding="utf-8")
        return {"id": case_id, "name": case_id, "journeyFile": filename}

    def run_suite(self, cases, *, serial="test-serial", **config):
        manifest = json.loads((JOURNEYS / "test_plan_manifest.json").read_text(encoding="utf-8"))
        manifest["modules"], manifest["abnormalScenarios"] = cases, []
        (self.journeys / "test_plan_manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
        fixture = self.root / "tool-config.json"
        fixture.write_text(
            json.dumps(
                {
                    "devices": "test-serial\tdevice",
                    "calls": str(self.calls_file),
                    **config,
                }
            ),
            encoding="utf-8",
        )
        env = {
            **os.environ,
            "ANDROID_CLI_BIN": str(self.bin_dir / "android"),
            "ANDROID_HOME": str(self.root / "sdk"),
            "ANDROID_SDK_ROOT": str(self.root / "sdk"),
            "ANDROID_SERIAL": serial,
            "JOURNEY_FIXTURE": str(fixture),
            "PATH": str(self.bin_dir),
            "PYTHONDONTWRITEBYTECODE": "1",
        }
        completed = subprocess.run(
            [sys.executable, "apps/android/journeys/run_test_suite.py"],
            cwd=self.root,
            env=env,
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        [self.report_dir] = (self.root / "artifacts/test-runs").iterdir()
        return completed

    def json_result(self, path):
        return json.loads((self.report_dir / path).read_text(encoding="utf-8"))

    def calls(self):
        if not self.calls_file.exists():
            return []
        return [json.loads(line) for line in self.calls_file.read_text(encoding="utf-8").splitlines()]

    def markdown(self):
        return (self.report_dir / "structured_test_report.md").read_text(encoding="utf-8")

    def real_journey(self, pattern):
        [original] = JOURNEYS.glob(f"{pattern}*.journey.xml")
        shutil.copyfile(original, self.journeys / original.name)
        return {"id": pattern, "name": pattern, "journeyFile": original.name}

    def case_result(self, case_id):
        return self.json_result(f"results/{case_id}.result.json")


class JourneyCliTest(JourneyCliFixture):
    def test_missing_visible_label_fails(self):
        # 复用 MOD-02 的可见性断言，布局中没有目标控件。
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite([case])
        result = self.json_result("results/MOD-02.result.json")
        self.assertEqual(result["results"][0]["status"], "FAILED")
        self.assertEqual(result["status"], "FAILED")
        self.assertNotEqual(completed.returncode, 0)

    def test_quoted_terms_all_need_to_be_visible(self):
        case = self.write_journey("MOD-05", ['Check if "拍照" and "文档选择" are visible'])
        completed = self.run_suite([case], layout=json.dumps([{"text": "拍照"}, {"text": "已隐藏文档选择"}]))
        result = self.json_result("results/MOD-05.result.json")
        self.assertEqual(result["results"][0]["status"], "FAILED")
        self.assertIn("文档选择", result["results"][0]["comment"])
        self.assertNotEqual(completed.returncode, 0)

    def test_missing_click_target_blocks_following_input(self):
        case = self.write_journey(
            "EXC-08",
            [
                'Click the "网关地址" input field',
                'Type "https://server-error-500.example.local:8443" into the "网关地址" field',
            ],
        )
        self.run_suite([case])
        result = self.json_result("results/EXC-08.result.json")
        self.assertEqual([step["status"] for step in result["results"]], ["FAILED", "UNVERIFIED"])
        self.assertEqual(result["results"][1]["commands"], [])
        self.assertFalse(any(call[:3] == ["adb", "shell", "input"] for call in self.calls()))

    def test_click_without_coordinates_fails(self):
        case = self.write_journey("MOD-05", ['Click the "添加附件" button next to the composer input'])
        completed = self.run_suite([case], layout=json.dumps([{"text": "添加附件"}]))
        result = self.json_result("results/MOD-05.result.json")
        self.assertEqual(result["results"][0]["status"], "FAILED")
        self.assertIn("坐标", result["results"][0]["comment"])
        self.assertNotEqual(completed.returncode, 0)

    def test_layout_nonzero_exit_ignores_otherwise_matching_output(self):
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite([case], layout=json.dumps([{"text": "发送"}]), layout_exit=17)
        [result] = self.json_result("results/MOD-02.result.json")["results"]
        self.assertEqual(result["status"], "FAILED")
        self.assertIn("退出码 17", result["comment"])
        self.assertNotEqual(completed.returncode, 0)

    def test_invalid_layout_output_fails(self):
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        self.run_suite([case], layout="broken fixture output")
        [result] = self.json_result("results/MOD-02.result.json")["results"]
        self.assertEqual(result["status"], "FAILED")
        self.assertIn("JSON", result["comment"])

    def test_nonzero_tap_is_failed(self):
        case = self.write_journey("MOD-05", ['Click the "添加附件" button next to the composer input'])
        completed = self.run_suite(
            [case],
            layout=json.dumps([{"content-desc": "添加附件", "bounds": "[20,30][40,60]"}]),
            adb_failures=[(["shell", "input", "tap"], 19)],
        )
        [result] = self.json_result("results/MOD-05.result.json")["results"]
        self.assertIn(["adb", "shell", "input", "tap", "30", "45"], self.calls())
        self.assertEqual(result["status"], "FAILED")
        self.assertIn("退出码 19", result["comment"])
        self.assertNotEqual(completed.returncode, 0)

    def test_nonzero_text_input_is_failed(self):
        case = self.write_journey(
            "MOD-04", ['Type "Hello Agent, this is an automated test message." into the input field']
        )
        completed = self.run_suite(
            [case],
            pages={"main": [{"text": "", "editable": True, "focused": True}]},
            adb_failures=[(["shell", "input", "text"], 21)],
        )
        [result] = self.json_result("results/MOD-04.result.json")["results"]
        self.assertIn(
            ["adb", "shell", "input", "text", "Hello%sAgent,%sthis%sis%san%sautomated%stest%smessage."], self.calls()
        )
        self.assertEqual(result["status"], "FAILED")
        self.assertIn("退出码 21", result["comment"])
        self.assertNotEqual(completed.returncode, 0)

    def test_app_launch_failure_blocks_actions(self):
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite([case], adb_failures=[(["shell", "am", "start"], 23)])
        result = self.json_result("results/MOD-02.result.json")
        self.assertEqual(result["status"], "FAILED")
        self.assertEqual(result["results"][0]["status"], "UNVERIFIED")
        self.assertIn("退出码 23", result["diagnostics"][0]["comment"])
        self.assertFalse(any(call[0] == "android" for call in self.calls()))
        self.assertNotEqual(completed.returncode, 0)

    def test_app_launch_timeout_with_zero_exit_blocks_actions(self):
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite([case], launch_output="Status: timeout")
        result = self.json_result("results/MOD-02.result.json")
        self.assertEqual(result["status"], "FAILED")
        self.assertEqual(result["results"][0]["status"], "UNVERIFIED")
        self.assertIn("Status: timeout", result["diagnostics"][0]["comment"])
        self.assertNotEqual(completed.returncode, 0)

    def test_failed_artifacts_do_not_appear_as_evidence(self):
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite(
            [case],
            layout=json.dumps([{"text": "发送"}]),
            adb_failures=[
                (["exec-out", "screencap"], 24),
                (["logcat"], 25),
            ],
        )
        result = self.json_result("results/MOD-02.result.json")
        self.assertEqual(result["results"][0]["status"], "PASSED")
        self.assertEqual(result["status"], "FAILED")
        self.assertEqual([item["status"] for item in result["diagnostics"]], ["FAILED", "FAILED"])
        self.assertFalse((self.report_dir / "screenshots/MOD-02.png").exists())
        self.assertFalse((self.report_dir / "logs/MOD-02.logcat").exists())
        self.assertNotIn("screenshots/MOD-02.png", self.markdown())
        self.assertNotIn("logs/MOD-02.logcat", self.markdown())
        self.assertNotEqual(completed.returncode, 0)

    def test_missing_online_device_is_unverified(self):
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite([case], serial="", devices="offline-fixture\toffline")
        result = self.json_result("results/MOD-02.result.json")
        metadata = self.json_result("metadata.json")
        self.assertEqual(result["status"], "UNVERIFIED")
        self.assertEqual(result["results"][0]["commands"], [])
        self.assertIn("未发现在线", result["diagnostics"][0]["comment"])
        self.assertIsNone(metadata["device"])
        self.assertEqual(metadata["unverified"], 1)
        self.assertEqual(self.calls(), [["adb", "devices"]])
        self.assertNotEqual(completed.returncode, 0)

    def test_single_online_device_runs_and_pins_all_commands_without_an_explicit_serial(self):
        # 唯一在线设备具备所需控件，离线设备不能成为候选。
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite(
            [case], serial="", devices="offline-serial\toffline\ntest-serial\tdevice",
            expected_serial="test-serial", layout=json.dumps([{"text": "发送"}]),
        )

        self.assertEqual(completed.returncode, 0, completed.stdout + completed.stderr)
        self.assertEqual(self.case_result("MOD-02")["status"], "PASSED")
        self.assertEqual(self.json_result("metadata.json")["device"], "test-serial")
        self.assertIn(["android", "layout", "--pretty", "--device=test-serial"], self.calls())

    def test_explicit_serial_selects_the_requested_online_device(self):
        # 多台设备在线时，调用方指定的设备用于所有后续动作。
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite(
            [case], serial="serial-b", devices="serial-a\tdevice\nserial-b\tdevice",
            expected_serial="serial-b", layout=json.dumps([{"text": "发送"}]),
        )

        self.assertEqual(completed.returncode, 0, completed.stdout + completed.stderr)
        self.assertEqual(self.json_result("metadata.json")["device"], "serial-b")

    def test_empty_journey_fails_without_running_device_actions(self):
        case = self.write_journey("MOD-02", [])
        completed = self.run_suite([case])
        result = self.json_result("results/MOD-02.result.json")
        self.assertEqual(result["status"], "FAILED")
        self.assertEqual(result["results"], [])
        self.assertIn("没有可执行动作", result["diagnostics"][0]["comment"])
        self.assertEqual(self.calls(), [["adb", "devices"]])
        self.assertNotEqual(completed.returncode, 0)

    def test_empty_suite_writes_failed_summary(self):
        completed = self.run_suite([])
        metadata = self.json_result("metadata.json")
        self.assertEqual((metadata["status"], metadata["total"], metadata["passRate"]), ("FAILED", 0, 0))
        self.assertIn("没有可执行用例", self.markdown())
        self.assertEqual(self.calls(), [])
        self.assertNotEqual(completed.returncode, 0)

    def test_supported_steps_can_pass(self):
        case = self.write_journey(
            "MOD-04",
            [
                'Click the message input field "输入消息或 / 命令..."',
                'Type "/help" into the input field',
                'Verify that the "发送" button is enabled',
            ],
        )
        layout = [
            {"content-desc": "输入消息或 / 命令...", "center": "[20, 30]", "text": "", "editable": True},
            {"text": "发送", "enabled": True},
        ]
        completed = self.run_suite([case], pages={"main": layout})
        result = self.json_result("results/MOD-04.result.json")
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertEqual(result["status"], "PASSED")
        self.assertEqual([step["status"] for step in result["results"]], ["PASSED"] * 3)
        self.assertIn(["adb", "exec-out", "uiautomator", "dump", "/dev/tty"], self.calls())
        self.assertIn(["adb", "shell", "input", "tap", "20", "30"], self.calls())
        self.assertIn(["adb", "shell", "input", "text", "/help"], self.calls())
        self.assertEqual(self.json_result("metadata.json")["device"], "test-serial")
        self.assertIn("[MOD-04.png](screenshots/MOD-04.png)", self.markdown())

    def test_mixed_summary_reflects_all_three_statuses(self):
        cases = [
            self.write_journey("MOD-02", ['Verify that the "发送" button is visible']),
            self.write_journey("MOD-04", ['Verify that the "发送" button is enabled']),
            self.write_journey(
                "MOD-05",
                [
                    "Tap outside the attachment selection sheet to dismiss",
                    'Verify that the "发送" button is visible',
                ],
            ),
        ]
        completed = self.run_suite(cases, layout=json.dumps([{"text": "发送", "enabled": False}]))
        metadata = self.json_result("metadata.json")
        self.assertEqual(
            (metadata["total"], metadata["passed"], metadata["failed"], metadata["unverified"]), (3, 1, 1, 1)
        )
        self.assertAlmostEqual(metadata["passRate"], 100 / 3)
        self.assertEqual(metadata["status"], "FAILED")
        self.assertIn("| 3 | 1 | 1 | 1 | 33.3% |", self.markdown())
        self.assertNotIn("100%", self.markdown())
        result = self.json_result("results/MOD-05.result.json")
        self.assertEqual([step["status"] for step in result["results"]], ["UNVERIFIED", "UNVERIFIED"])
        self.assertEqual([step["commands"] for step in result["results"]], [[], []])
        self.assertNotEqual(completed.returncode, 0)
