#!/usr/bin/env python3
"""通过采集命令验证 ADB 边界、窗口和脱敏后的证据。"""

import json
import os
import subprocess
import time
import unittest
from datetime import datetime, timezone
from pathlib import Path
from tempfile import mkdtemp

SOURCE = Path(__file__).with_name("capture_codex.py")
HOST_EVENT = 'authenticated peer channel ready {"connectionId":"secret-link","transport":"LAN"}'
FAKE_ADB = r"""#!/usr/bin/env python3
import json
import os
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

args = sys.argv[1:]
mode = os.environ["CAPTURE_FIXTURE_MODE"]
package = "com.openandroidintelligence.mobile"
fixture = Path(os.environ["CAPTURE_FIXTURE_DIR"])
with (fixture / "commands.jsonl").open("a") as trace:
    print(json.dumps(args), file=trace)

if args == ["devices"]:
    if mode != "missing":
        print("private-phone\tdevice")
    if mode == "multiple":
        print("other-phone\tdevice")
    print("unapproved-phone\tunauthorized")
    sys.exit(0)

assert args[:2] == ["-s", "private-phone"]
command = args[2:]
if command == ["shell", "pidof", package]:
    print(304 if mode == "restart" and (fixture / "child.pid").exists() else 303)
elif command == ["shell", "dumpsys", "package", package]:
    print("    versionName=2.7.1-dev.24+a1b2c3d4e5f6\n    versionCode=271 minSdk=28")
elif command == ["shell", "dumpsys", "activity", "activities"]:
    foreground = "com.other" if mode == "background" else package
    print(f"    topResumedActivity=ActivityRecord{{1572ad u0 {foreground}/.MainActivity t123}}")
elif command == ["shell", "date", "+%s.%N"]:
    print(f"{time.time():.9f}")
elif command[:1] == ["logcat"]:
    marker = float(command[command.index("-T") + 1])
    (fixture / "child.pid").write_text(str(os.getpid()))
    if mode == "disconnect":
        sys.exit(1)
    if mode in ("soak", "gap", "rotate", "truncated"):
        for index in ((1, 3) if mode == "gap" else (1, 3, 2)):
            row = dict(type="CONTROL_HEARTBEAT", reason="PONG", result="RECEIVED", role="CLIENT",
                       sequence=index, bootId="private-boot", message="private-prompt", secret="secret-ticket")
            print(f"{time.time():.6f} 303 45 D OaiConnection: {json.dumps(row)}", flush=True)
        if mode == "truncated":
            print(f"{time.time():.6f} 303 45 D OaiConnection: {{PRIVATE_BROKEN_JSON", flush=True)
    elif mode != "empty":
        stamp = max(marker + 0.0001, time.time())
        allowed = dict(type="TUNNEL_READY", reason="NOISE", result="AUTHENTICATED", route="LAN", generation=7, role="CLIENT",
                       linkDigest="b6d47614d3c1b085be8619e8", bootId="secret-boot", token="private-token",
                       body="private-prompt-192.0.2.44", nested={"password": "private-password"})
        for timestamp, pid, tag, payload in (
            (marker - 5, 303, "OaiConnection", {**allowed, "generation": 144}),
            (stamp, 912, "OaiConnection", {**allowed, "generation": 145}),
            (stamp, 303, "OtherTag", {**allowed, "generation": 146}),
            (stamp, 303, "OaiConnection", {**allowed, "type": "ARBITRARY_SECRET"}),
            (stamp, 303, "OaiConnection", {**allowed, "reason": "PRIVATE_REASON"}),
            (stamp, 303, "OaiConnection", allowed),
            (stamp, 303, "OaiConnection", dict(type="WORKBENCH_RECONNECT_FINISHED", reason="NETWORK_ROUTE_CHANGED",
                                               result="RESTORED", generation=8, durationMs=80)),
            (stamp, 303, "OaiConnection", dict(type="STREAM_BACKPRESSURE", reason="REPOSITORY_ON_EVENT",
                                               result="WAITING", generation=8, durationMs=270)),
            (stamp, 303, "OaiConnection", dict(type="PRESENCE_CHECK", reason="DIRECTORY", result="ONLINE", durationMs=72)),
            (stamp, 303, "OaiConnection", dict(type="PRESENCE_REFRESH", reason="EXPLICIT", result="COMPLETED",
                                               devices=2, online=1, controlEpoch=10, durationMs=9)),
            (stamp, 303, "OaiConnection", dict(type="RTC_CHANNEL_END", reason="RTC_CLOSED", result="CLOSED",
                                               sentBytes=256, receivedBytes=511)),
            (stamp, 303, "OaiConnection", dict(type="HISTORY_PREFETCH_JOB", reason="NETWORK_CHANGED",
                                               result="ENDED", attempt=4, durationMs=500, role="PREFETCH")),
            (stamp, 303, "OaiConnection", dict(type="WS_ROLE_CLOSED", reason="DEVICE_REVOKED", result="closed", role="PRIVATE_ROLE")),
            (stamp, 303, "OaiConnection", dict(type="STREAM_CLEANUP", reason="STREAM_CLOSE", result="FAILED")),
            (stamp, 303, "OaiConnection", dict(type="WORKBENCH_RECONNECT_FINISHED", reason="ASSISTANT_VISIBLE",
                                               result="RESTORED", attempt=5, ticket="secret-ticket")),
        ):
            print(f"{timestamp:.6f}   {pid}  45 D {tag}: {json.dumps(payload)}", flush=True)
        print(f"{stamp:.6f} 303 45 D OaiConnection: {{PRIVATE_BROKEN_JSON", flush=True)
    host_path = fixture / "web.log"
    if mode == "rotate":
        host_path.rename(fixture / "archive.log")
        host_path.touch()
    if host_path.exists() and mode != "empty_host":
        events = [
            ('webrtc data channel ready', {"connectionId": "secret-l…link", "transport": "LAN"}),
            ('peer connection accepted', {"connectionId": "secret-l…link", "mode": "LAN"}),
            ('authenticated peer channel ready', {"connectionId": "secret-l…link", "transport": "LAN", "token": "secret-host"}),
            ('webrtc data channel failed; disconnecting peer', {"connectionId": "secret-l…link", "reasonCode": "RTC_CLOSED", "address": "192.0.2.44"}),
            ('peer connection disconnected', {"connectionId": "secret-l…link", "code": "CONNECTION_FAILED", "closedBy": "host"}),
            ('server closed a remote connection', {"connectionId": "secret-l…link", "code": "CONNECTION_REPLACED", "detail": "secret-error"}),
            ('Replaying buffered Codex frames', {"threadId": "secret-thread", "count": 3, "truncated": False, "message": "secret-frame"}),
            ('unknown Host event', {"prompt": "PRIVATE_PROMPT", "count": 99}),
        ]
        if mode == "soak":
            events = events[0:3]
        with host_path.open("a") as output:
            if mode != "soak":
                print("2026-99-12T10:20:30.000Z [INFO] [ds-harness-remote] " + events[0][0] + " {}", file=output)
            for event, fields in events:
                stamp = datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
                print(f"{stamp} [INFO] [ds-harness-remote] {event} {json.dumps(fields)}", file=output)
    time.sleep(25)
else:
    sys.exit(19)
"""


class CaptureCodexTest(unittest.TestCase):
    def capture_command(self, mode="ready", *, host=False, device=False, duration=1):
        scratch = SOURCE.resolve().parents[3] / ".worktrees" / "trash"
        scratch.mkdir(parents=True, exist_ok=True)
        root = Path(mkdtemp(prefix="codex-capture-test-", dir=scratch))
        fake = root / "adb"
        fake.write_text(FAKE_ADB)
        fake.chmod(0o700)
        env = dict(os.environ, PATH=f"{root}{os.pathsep}{os.environ['PATH']}", CAPTURE_FIXTURE_MODE=mode,
                   CAPTURE_FIXTURE_DIR=str(root))
        args = [str(SOURCE.resolve()), "--seconds", str(duration)]
        if device:
            args.extend(("--device", "private-phone"))
        if host:
            log = root / "web.log"
            stamp = datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
            log.write_text(f"{stamp} [INFO] [ds-harness-remote] {HOST_EVENT.replace('secret-link', 'secret-old')}" + "\n")
            args.extend(("--host-log", str(log)))
        return args, root, env

    def run_capture(self, mode="ready", *, host=False, device=False):
        args, root, env = self.capture_command(mode, host=host, device=device)
        result = subprocess.run(args, cwd=root, env=env, capture_output=True, text=True, timeout=12, check=False)
        return result, root

    def test_live_window_filters_and_correlates_only_allowed_events(self):
        start = time.monotonic()
        result, root = self.run_capture(host=True)
        self.assertLess(time.monotonic() - start, 7)
        self.assertEqual(result.returncode, 0, result.stdout)
        summary = json.loads(result.stdout)
        evidence = root / summary["path"]
        self.assertEqual(evidence.parent.parent, root / "artifacts/e2e/dsh-lan")
        self.assertEqual(list(evidence.parent.iterdir()), [evidence])
        contents = evidence.read_text()
        records = [json.loads(line) for line in contents.splitlines()]
        self.assertEqual(records[0]["appVersion"], "2.7.1-dev.24+a1b2c3d4e5f6")
        self.assertEqual(records[0]["versionCode"], 271)
        self.assertEqual(records[0]["invalidJsonLines"], 1)
        self.assertEqual(records[0]["invalidHostTimestamps"], 1)
        android = [event for event in records if event.get("source") == "android"]
        host = [event for event in records if event.get("source") == "host"]
        self.assertEqual([event.get("generation") for event in android], [7, 8, 8] + [None] * 7)
        self.assertEqual([e["reason"] for e in android[-3:]], ["DEVICE_REVOKED", "STREAM_CLOSE", "ASSISTANT_VISIBLE"])
        self.assertEqual([event["type"] for event in host], [
            "HOST_LAN_READY", "HOST_PEER_ACCEPTED", "HOST_AUTHENTICATED", "HOST_RTC_FAILED",
            "HOST_PEER_DISCONNECTED", "HOST_SERVER_CLOSED", "HOST_CODEX_REPLAY",
        ])
        self.assertEqual([event.get("reason") for event in host[3:6]],
                         ["RTC_CLOSED", "CONNECTION_FAILED", "CONNECTION_REPLACED"])
        self.assertEqual(host[4]["closedBy"], "host")
        self.assertEqual(host[6]["count"], 3)
        self.assertEqual([e["role"] for e in android if "role" in e], ["CLIENT", "PREFETCH"])
        self.assertEqual(android[3]["result"], "ONLINE")
        self.assertEqual(android[4]["online"], 1)
        self.assertEqual(android[5]["receivedBytes"], 511)
        self.assertEqual(android[6]["durationMs"], 500)
        self.assertEqual(android[0]["connection"], host[0]["connection"])
        for secret in ("secret-", "private-", "192.0.2.44", "PRIVATE_"):
            self.assertNotIn(secret, contents + result.stdout + result.stderr)
        self.assert_logcat_read_only(root)

    def assert_logcat_read_only(self, root):
        commands = [json.loads(line) for line in (root / "commands.jsonl").read_text().splitlines()]
        self.assertEqual([command[2:4] for command in commands],
                         [[], ["shell", "dumpsys"], ["shell", "dumpsys"], ["shell", "pidof"],
                          ["shell", "date"], ["logcat", "-b"], ["shell", "pidof"]])
        logcat = next(command[3:] for command in commands if command[2:3] == ["logcat"])
        self.assertIn("--pid=303", logcat)
        self.assertEqual(logcat[-2:], ["OaiConnection:D", "*:S"])
        self.assertNotIn("-d", logcat)
        self.assertNotIn("-c", logcat)
        self.assertTrue((root / "child.pid").read_text().isdigit())
        with self.assertRaises(ProcessLookupError):
            os.kill(int((root / "child.pid").read_text()), 0)

    def test_rejects_unavailable_phone_background_and_absent_evidence(self):
        cases = (("missing", False, "NO_DEVICE"), ("multiple", False, "MULTIPLE_DEVICES"),
                 ("background", False, "APP_NOT_FOREGROUND"), ("empty", False, "NO_ANDROID_EVIDENCE"),
                 ("empty_host", True, "NO_HOST_EVIDENCE"), ("restart", False, "APP_PID_CHANGED"),
                 ("disconnect", False, "LOGCAT_STOPPED"))
        for mode, host, reason in cases:
            with self.subTest(mode=mode):
                result, root = self.run_capture(mode, host=host)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(json.loads(result.stdout)["reason"], reason)
                self.assertEqual(list(root.glob("artifacts/e2e/dsh-lan/*/events.jsonl")), [])

    def test_continuous_soak_keeps_a_single_anonymous_timeline_and_a_completion_marker(self):
        args, root, env = self.capture_command("soak", host=True)
        result = subprocess.run([*args, "--soak"], cwd=root, env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        evidence = root / json.loads(result.stdout)["path"]
        contents = evidence.read_text()
        records = [json.loads(line) for line in contents.splitlines()]
        self.assertEqual(records[0]["type"], "SOAK_START")
        self.assertEqual(records[0]["durationSeconds"], 1)
        self.assertTrue(0 <= records[0]["clockUncertaintyMs"] <= 4_000)
        self.assertLess(abs(records[0]["deviceMinusHostMs"]), 4_000)
        self.assertEqual(records[-1]["type"], "SOAK_END")
        self.assertEqual(records[-1]["result"], "COMPLETE")
        self.assertEqual(records[-1]["androidEvents"], 3)
        self.assertEqual(records[-1]["hostEvents"], 3)
        self.assertEqual(sorted(row["sequence"] for row in records if row.get("source") == "android"), [1, 2, 3])
        self.assertEqual(len({row["boot"] for row in records if "boot" in row}), 1)
        self.assertNotIn("private-", contents)
        self.assertNotIn("secret-", contents)
        self.assert_logcat_read_only(root)

    def test_soak_never_treats_a_sequence_gap_as_a_quiet_healthy_connection(self):
        args, root, env = self.capture_command("gap")
        result = subprocess.run([*args, "--soak"], cwd=root, env=env, capture_output=True, text=True, timeout=10)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(json.loads(result.stdout)["reason"], "ANDROID_SEQUENCE_GAP")
        files = list(root.glob("artifacts/e2e/dsh-lan/*/events.jsonl"))
        self.assertEqual(len(files), 1)
        self.assertEqual(json.loads(files[0].read_text().splitlines()[-1])["result"], "INCOMPLETE")

    def test_rotation_or_disconnection_leaves_only_incomplete_soak_evidence(self):
        cases = (("rotate", "HOST_LOG_CHANGED"), ("empty", "NO_ANDROID_EVIDENCE"), ("disconnect", "LOGCAT_STOPPED"))
        for mode, reason in cases:
            with self.subTest(mode=mode):
                args, root, env = self.capture_command(mode, host=True)
                result = subprocess.run([*args, "--soak"], cwd=root, env=env, capture_output=True, text=True, timeout=10)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertEqual(json.loads(result.stdout)["reason"], reason)
                record = next(root.glob("artifacts/e2e/dsh-lan/*/events.jsonl")).read_text().splitlines()
                self.assertEqual(json.loads(record[-1])["result"], "INCOMPLETE")

    def test_soak_requires_valid_event_json_and_does_not_save_broken_input(self):
        args, root, env = self.capture_command("truncated")
        result = subprocess.run([*args, "--soak"], cwd=root, env=env, capture_output=True, text=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(json.loads(result.stdout)["reason"], "INVALID_EVENT")
        rows = next(root.glob("artifacts/e2e/dsh-lan/*/events.jsonl")).read_text()
        self.assertNotIn("PRIVATE_BROKEN_JSON", rows)
        self.assertEqual(json.loads(rows.splitlines()[-1])["result"], "INCOMPLETE")

    def test_allow_startup_before_a_full_hour_but_keep_the_short_capture_limit(self):
        args, root, env = self.capture_command("disconnect", duration=3660)
        short = subprocess.run(args, cwd=root, env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(short.returncode, 2)
        soak = subprocess.run([*args, "--soak"], cwd=root, env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(soak.returncode, 1)
        self.assertEqual(json.loads(soak.stdout)["reason"], "LOGCAT_STOPPED")
        rows = next(root.glob("artifacts/e2e/dsh-lan/*/events.jsonl")).read_text().splitlines()
        self.assertEqual(json.loads(rows[0])["durationSeconds"], 3660)

    def test_device_can_be_selected_explicitly_and_alias_changes_each_run(self):
        aliases = []
        for _ in range(2):
            result, root = self.run_capture("multiple", device=True)
            self.assertEqual(result.returncode, 0, result.stdout)
            rows = (root / json.loads(result.stdout)["path"]).read_text().splitlines()
            aliases.append(json.loads(rows[1])["connection"])
        self.assertNotEqual(*aliases)

    def test_terminating_the_collector_stops_its_logcat_child(self):
        args, root, env = self.capture_command(duration=60)
        with subprocess.Popen(args, cwd=root, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as proc:
            child = root / "child.pid"
            end = time.monotonic() + 3
            while not child.exists() and time.monotonic() < end:
                time.sleep(0.02)
            self.assertTrue(child.is_file())
            proc.terminate()
            stdout, stderr = proc.communicate(timeout=5)
            try:
                self.assertEqual(json.loads(stdout)["reason"], "INTERRUPTED")
                self.assertEqual(stderr, "")
                self.assertEqual(proc.returncode, 130)
                with self.assertRaises(ProcessLookupError):
                    os.kill(int(child.read_text()), 0)
            finally:
                # 红灯时仍停止测试夹具自身的虚拟 logcat。
                if proc.returncode != 130:
                    os.kill(int(child.read_text()), 15)


if __name__ == "__main__":
    unittest.main()
