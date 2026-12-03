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

# 记录实际收到的参数，按测试指定的结果响应 adb 与 android layout。
FAKE_TOOL = """
import json
import os
import sys
from pathlib import Path

name = Path(sys.argv[0]).name
args = sys.argv[1:]
config = json.loads(Path(os.environ["JOURNEY_FIXTURE"]).read_text())
with Path(config["calls"]).open("a") as calls:
    calls.write(json.dumps([name, *args]) + "\\n")

if name == "android":
    print(config["layout"])
    sys.exit(config.get("layout_exit", 0))
if args == ["devices"]:
    print("List of devices attached")
    print(config["devices"])
if args[:3] == ["shell", "am", "start"]:
    print(config.get("launch_output", "Status: ok"))
if args[:2] == ["exec-out", "screencap"]:
    sys.stdout.buffer.write(b"\\x89PNG\\r\\n\\x1a\\nfixture")
if args[:1] == ["logcat"]:
    print("fixture logcat")
for prefix, exit_code in config.get("adb_failures", []):
    if args[:len(prefix)] == prefix:
        print("fixture command failure", file=sys.stderr)
        sys.exit(exit_code)
"""


class JourneyCliTest(unittest.TestCase):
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

    def run_suite(self, cases, **config):
        manifest = json.loads((JOURNEYS / "test_plan_manifest.json").read_text(encoding="utf-8"))
        manifest["modules"], manifest["abnormalScenarios"] = cases, []
        (self.journeys / "test_plan_manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
        fixture = self.root / "tool-config.json"
        fixture.write_text(
            json.dumps(
                {
                    "layout": "[]",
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
            "ANDROID_SERIAL": "",
            "JOURNEY_FIXTURE": str(fixture),
            "PATH": os.pathsep.join((str(self.bin_dir), os.environ.get("PATH", ""))),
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

    def test_missing_visible_label_fails(self):
        # 复用 MOD-02 的可见性断言，布局中没有目标控件。
        case = self.write_journey("MOD-02", ['Verify that the "发送" button is visible'])
        completed = self.run_suite([case])
        result = self.json_result("results/MOD-02.result.json")
        self.assertEqual(result["results"][0]["status"], "FAILED")
        self.assertEqual(result["status"], "FAILED")
        self.assertNotEqual(completed.returncode, 0)

    def calls(self):
        if not self.calls_file.exists():
            return []
        return [json.loads(line) for line in self.calls_file.read_text(encoding="utf-8").splitlines()]

    def markdown(self):
        return (self.report_dir / "structured_test_report.md").read_text(encoding="utf-8")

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
        completed = self.run_suite([case], adb_failures=[(["shell", "input", "text"], 21)])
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
        completed = self.run_suite([case], devices="offline-fixture\toffline")
        result = self.json_result("results/MOD-02.result.json")
        metadata = self.json_result("metadata.json")
        self.assertEqual(result["status"], "UNVERIFIED")
        self.assertEqual(result["results"][0]["commands"], [])
        self.assertIn("未发现在线", result["diagnostics"][0]["comment"])
        self.assertIsNone(metadata["device"])
        self.assertEqual(metadata["unverified"], 1)
        self.assertEqual(self.calls(), [["adb", "devices"]])
        self.assertNotEqual(completed.returncode, 0)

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

    def test_previous_special_case_reports_every_actual_xml_step(self):
        filename = "MOD-07-platform-settings.journey.xml"
        shutil.copyfile(JOURNEYS / filename, self.journeys / filename)
        case = {"id": "MOD-07", "name": "平台设置与安全控制", "journeyFile": filename}
        completed = self.run_suite([case])
        result = self.json_result("results/MOD-07.result.json")
        actions = ET.parse(JOURNEYS / filename).getroot().findall("actions/action")
        self.assertEqual([step["action"] for step in result["results"]], [action.text.strip() for action in actions])
        self.assertEqual({step["status"] for step in result["results"]}, {"UNVERIFIED"})
        self.assertEqual(result["status"], "UNVERIFIED")
        self.assertFalse(any(call[0] == "android" or call[:3] == ["adb", "shell", "input"] for call in self.calls()))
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
        layout = {
            "nodes": [
                {"contentDescription": "输入消息或 / 命令...", "center": "[20, 30]"},
                {"text": "发送", "isEnabled": True},
            ]
        }
        completed = self.run_suite([case], layout=json.dumps(layout))
        result = self.json_result("results/MOD-04.result.json")
        self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertEqual(result["status"], "PASSED")
        self.assertEqual([step["status"] for step in result["results"]], ["PASSED"] * 3)
        self.assertIn(["android", "layout", "--pretty", "--device=test-serial"], self.calls())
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
