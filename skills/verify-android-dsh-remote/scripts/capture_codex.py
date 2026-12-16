#!/usr/bin/env python3
"""只读采集当前 Android 进程及可选本地 Host 的脱敏 Codex 诊断。"""

import argparse
import hashlib
import json
import os
import re
import secrets
import selectors
import signal
import stat
import subprocess
import sys
import time
from contextlib import contextmanager, nullcontext
from datetime import datetime
from pathlib import Path
from tempfile import mkdtemp

PACKAGE = "com.openandroidintelligence.mobile"
ARTIFACTS = Path("artifacts/e2e/dsh-lan")
MAX_LINE_BYTES = 16_384
MAX_EVENTS = 8_192
CHUNK_BYTES = 32_768
MAX_FIELD = 2**53 - 1
ANDROID_PREFIX = re.compile(r"\s*(\d{1,11}\.\d{1,9})\s+(\d{1,10})\s+\d+\s+[VDIWEF]\s+OaiConnection\s*:\s*(.+)")
HOST_PREFIX = re.compile(
    r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,6})?Z) "
    r"\[(?:INFO|WARN|ERROR|DEBUG)\] \[ds-harness-remote\] ([^{}]+?) (\{.*\})"
)
ANDROID_EVENTS = frozenset("""
    ANDROID_NETWORK_CALLBACK ANDROID_LIFECYCLE CONTROL_READY CONTROL_HEARTBEAT CONTROL_END TUNNEL_READY TUNNEL_END
    WS_CLOSED WS_FAILURE WS_SEND_REJECTED WS_RECEIVE_QUEUE RTC_CLOSED RTC_ICE_STATE RTC_ROUTE_OBSERVED
    RTC_SELECTED_PAIR_CHANGED RTC_CHANNEL_END RPC_QUEUE RPC_END STREAM_TRANSFER_READ STREAM_BACKPRESSURE
    WORKBENCH_CLOSE_REQUESTED WORKBENCH_CLOSE_OBSERVED WORKBENCH_RECONNECT_TRIGGERED WORKBENCH_RECONNECT_FINISHED
    WORKBENCH_ROUTE_CHANGED PRESENCE_CHECK PRESENCE_REFRESH HISTORY_PREFETCH_JOB
""".split())
CLOSE_CODES = frozenset("""
    ACCOUNT_AUTH_REQUIRED AUTH_INVALID AUTH_REQUIRED TOKEN_EXPIRED TOKEN_REUSED DEVICE_REVOKED DEVICE_NOT_FOUND
    DEVICE_OWNERSHIP_REQUIRED MEMBERSHIP_REQUIRED PEER_IDENTITY_MISMATCH PERMISSION_DENIED RATE_LIMITED INVALID_MESSAGE
    UNSUPPORTED_VERSION HARNESS_VERSION_INCOMPATIBLE SECURE_CHANNEL_FAILED RTC_NEGOTIATION_FAILED INTERNAL_ERROR
    CONNECTION_REPLACED CONNECTION_FAILED CONTROL_CONNECTION_FAILED TRANSPORT_CLOSED HEARTBEAT_TIMEOUT HELLO_TIMEOUT
    SERVER_SHUTDOWN REMOTE_REFRESH_FAILED REMOTE_REFRESH_CONFLICT REMOTE_REFRESH_PERSISTENCE_FAILED
    REMOTE_CREDENTIAL_PERSISTENCE_FAILED REMOTE_CREDENTIAL_MISSING REMOTE_IDENTITY_LOCKED REMOTE_IDENTITY_CORRUPTED
    REMOTE_HOST_REGISTRATION_CONFLICT EVENT_DELIVERY_FAILED EVENT_SEQUENCE_INVALID RPC_REQUEST_REPLAYED CLIENT_CLOSED
    RTC_ADOPTION_FAILED RTC_FAILED RTC_ABORTED RTC_INVALID_STATE RTC_CONNECT_TIMEOUT
    RTC_CLOSED RTC_CHUNK_INVALID RTC_MESSAGE_HANDLER_FAILED RTC_SEND_REJECTED RTC_OWNER_CANCELLED RTC_SEND_FAILED
    RTC_SEND_CANCELLED RTC_SEND_TIMEOUT OTHER
""".split())
ROUTES = frozenset("LAN P2P TURN RELAY UNKNOWN".split())
ANDROID_REASONS = CLOSE_CODES | ROUTES | frozenset("""
    AVAILABLE LOST CAPABILITIES_CHANGED LINK_PROPERTIES_CHANGED APP_FOREGROUND APP_BACKGROUND
    FOREGROUND_SERVICE_RESTARTED FOREGROUND_SERVICE_STOPPED HELLO_ACK PROBE_GRACE TIMER PING PONG NOISE
    DNS CONNECT TIMEOUT TLS PROTOCOL EOF SOCKET IO SOCKET_TERMINAL SOCKET_REFUSED FRAME_TOO_LARGE UNEXPECTED_BINARY
    QUEUE_CLOSED QUEUE_FULL CONSUMER_DELAY ICE_FAILED ICE_CLOSED PEER_CLOSE NEW CHECKING CONNECTED COMPLETED
    FAILED DISCONNECTED CLOSED NATIVE_CALLBACK INCOMING SUBSCRIBER CHUNKED_FRAME CARRIER_SEND REPOSITORY_SEND
    REPOSITORY_CONSUME REPOSITORY_ON_EVENT TRANSFER_CLOSE NETWORK_LOST MANUAL_RECONNECT AUTOMATIC_RECONNECT CLIENT_ROLE_REVOKED
    ACCOUNT_REPLACED LOGOUT WORKSPACE_SELECTION HOST_SWITCH HOST_DISCOVERY RUNTIME_STOPPED MANUAL_RETRY MANUAL_REFRESH
    NETWORK_AVAILABLE NETWORK_ROUTE_CHANGED HOST_ONLINE CLIENT_CONTROL_READY DATA_CHANNEL_CLOSED STARTUP_RECOVERY
    BACKGROUND_RETRY ACTIVE_TRANSPORT DIRECTORY HEARTBEAT_OR_HELLO EXPLICIT STARTED
    SYSTEM_STOP NETWORK_CHANGED CONDITIONS_LOST REPLACED SERVICE_DESTROYED WORKER_EXITED
""".split())
RESULTS = frozenset("""
    OBSERVED READY TIMEOUT PROBE RECEIVED CLOSED AUTHENTICATED FAILED REJECTED FULL BYTE_LIMIT BACKLOG ENDED STARTED WAITING
    COMPLETED CANCELLED REQUESTED RESTORED AUTH_REVOKED TRANSPORT_CLOSED UNAVAILABLE ONLINE OFFLINE
    observed closed failed rejected
""".split())
NUMBERS = """
    repositorySend repositoryConsume carrierSend transferClose repositoryCallback
    generation controlEpoch networkSequence sequence elapsedMs monotonicMs attempt intervalMs lateMs sinceArrivalMs
    sinceProcessedMs tunnels closeCode httpStatus capacity graceMs waitMs subscriber depth queuedBytes peakBytes peakDepth
    maxWaitMs pending sent subscribers operation durationMs devices online sentBytes receivedBytes
""".split()
ANDROID_CATEGORIES = {
    "channel": frozenset(("control", "relay")), "role": frozenset(("CLIENT", "VIRTUAL_HOST", "PUSH", "PREFETCH")),
    "route": ROUTES, "source": frozenset("""
        CONTROL REMOTE_ERROR SELECTION RTC RELAY RPC DECRYPT SEND LOCAL NEGOTIATION
    """.split()),
}
HOST_TYPES = {
    "webrtc data channel ready": "HOST_LAN_READY",
    "authenticated peer channel ready": "HOST_AUTHENTICATED",
    "peer connection accepted": "HOST_PEER_ACCEPTED",
    "peer connection disconnected": "HOST_PEER_DISCONNECTED",
    "server closed a remote connection": "HOST_SERVER_CLOSED",
    "webrtc data channel failed; disconnecting peer": "HOST_RTC_FAILED",
    "replacing active peer connection": "HOST_REPLACING_ACTIVE_PEER",
    "Replaying buffered Codex frames": "HOST_CODEX_REPLAY",
}
HOST_CLOSE_EVENTS = frozenset(("HOST_PEER_DISCONNECTED", "HOST_SERVER_CLOSED", "HOST_RTC_FAILED"))
ALIASES = {"bootId": "boot", "peerDeviceId": "peer", "threadId": "thread"}


class CaptureError(Exception):
    """只携带固定的失败状态。"""


def fixed(value, choices):
    return isinstance(value, str) and value in choices


def safe_number(value):
    return type(value) is int and 0 <= value <= MAX_FIELD


def epoch_ns(value):
    seconds, fraction = value.split(".")
    return int(seconds) * 1_000_000_000 + int(fraction.ljust(9, "0"))


class EventFilter:
    """字段白名单先于保存。同一个关联值在一次采集中映射到同一匿名值。"""

    def __init__(self, pid, since_ns):
        self.pid = pid
        self.since_ns = since_ns
        self.key = secrets.token_bytes(32)
        self.invalid_json_lines = 0
        self.invalid_host_timestamps = 0

    def json_object(self, raw):
        try:
            value = json.loads(raw)
        except (ValueError, RecursionError):
            self.invalid_json_lines += 1
            return None
        return value if isinstance(value, dict) else None

    def alias(self, kind, value):
        raw = (kind + "\0" + value).encode("utf-8", "surrogatepass")
        return hashlib.blake2s(raw, key=self.key, digest_size=12).hexdigest()

    def aliases(self, fields):
        return {
            kind: self.alias(kind, fields[name])
            for name, kind in ALIASES.items()
            if isinstance(fields.get(name), str) and 0 < len(fields[name]) <= 200
        }

    def android(self, line):
        match = ANDROID_PREFIX.fullmatch(line)
        if match is None or match[2] != self.pid:
            return None
        at = epoch_ns(match[1])
        if at < self.since_ns:
            return None
        fields = self.json_object(match[3])
        if fields is None or not self.android_header_allowed(fields):
            return None
        event = self.android_fields(fields)
        event.update({"source": "android", "atMs": at // 1_000_000})
        return event

    @staticmethod
    def android_header_allowed(fields):
        return (
            fixed(fields.get("type"), ANDROID_EVENTS)
            and fixed(fields.get("reason"), ANDROID_REASONS)
            and fixed(fields.get("result"), RESULTS)
        )

    def android_fields(self, fields):
        event = {name: fields[name] for name in ("type", "reason", "result")}
        event.update({name: fields[name] for name in NUMBERS if safe_number(fields.get(name))})
        event.update({name: fields[name] for name in ("rtcResume", "relayAttach") if type(fields.get(name)) is bool})
        for name, choices in ANDROID_CATEGORIES.items():
            if fixed(fields.get(name), choices):
                # 隧道终止来源与采集来源是两个不同字段。
                event["endSource" if name == "source" else name] = fields[name]
        event.update(self.aliases(fields))
        digest = fields.get("linkDigest")
        if isinstance(digest, str) and re.fullmatch("[0-9a-f]{24}", digest):
            event["connection"] = self.alias("connection", digest)
        return event

    def host(self, line, since_ms):
        match = HOST_PREFIX.fullmatch(line)
        if match is None or match[2] not in HOST_TYPES:
            return None
        try:
            at_ms = int(datetime.fromisoformat(match[1]).timestamp() * 1_000)
        except (ValueError, OverflowError):
            self.invalid_host_timestamps += 1
            return None
        if at_ms < since_ms:
            return None
        fields = self.json_object(match[3])
        if fields is None:
            return None
        event = self.host_fields(HOST_TYPES[match[2]], fields)
        if event is not None:
            event.update({"source": "host", "atMs": at_ms})
        return event

    def host_fields(self, kind, fields):
        route = fields.get("transport", fields.get("mode"))
        route = route.upper() if isinstance(route, str) else None
        reason = fields.get("reasonCode", fields.get("code", fields.get("reason")))
        if kind == "HOST_LAN_READY" and route != "LAN":
            return None
        if kind in HOST_CLOSE_EVENTS:
            reason = "RTC_CLOSED" if reason == "WebRTC data channel closed." else reason
            if not fixed(reason, CLOSE_CODES):
                reason = "OTHER"
        event = {"type": kind, **self.aliases(fields)}
        self.host_link(event, fields)
        if fixed(route, ROUTES):
            event["route"] = route
        if kind in HOST_CLOSE_EVENTS:
            event["reason"] = reason
            if fixed(fields.get("closedBy"), {"host", "server"}):
                event["closedBy"] = fields["closedBy"]
            if type(fields.get("retryable")) is bool:
                event["retryable"] = fields["retryable"]
        return self.host_counts(event, fields)

    def host_link(self, event, fields):
        link = fields.get("connectionId")
        if isinstance(link, str) and 0 < len(link) <= 200:
            short = link if len(link) <= 12 else link[:8] + "…" + link[-4:]
            digest = hashlib.sha256(short.encode("utf-8", "replace")).hexdigest()[:24]
            event["connection"] = self.alias("connection", digest)
        for name in ("rtcIceConnectionState", "rtcConnectionState"):
            if fixed(fields.get(name), {"new", "checking", "connecting", "connected", "completed",
                                        "disconnected", "failed", "closed"}):
                event[name] = fields[name]

    @staticmethod
    def host_counts(event, fields):
        kind = event["type"]
        count_name = {"HOST_CODEX_REPLAY": "count", "HOST_REPLACING_ACTIVE_PEER": "replacedCount"}.get(kind)
        if count_name is not None and safe_number(fields.get(count_name)):
            event[count_name] = fields[count_name]
        if kind == "HOST_CODEX_REPLAY":
            if "count" not in event:
                return None
            if type(fields.get("truncated")) is bool:
                event["truncated"] = fields["truncated"]
        return event


class Lines:
    """分块处理连续日志，超过上限或缺少起点的行整条跳过。"""

    def __init__(self, skipping=False):
        self.tail = b""
        self.skipping = skipping

    def feed(self, chunk):
        parts = chunk.split(b"\n")
        for part in parts[:-1]:
            if not self.skipping and len(self.tail) + len(part) <= MAX_LINE_BYTES:
                yield (self.tail + part).decode("utf-8", errors="replace").rstrip("\r")
            self.tail = b""
            self.skipping = False
        if len(self.tail) + len(parts[-1]) > MAX_LINE_BYTES:
            self.tail = b""
            self.skipping = True
        if not self.skipping:
            self.tail += parts[-1]


class HostTail:
    """固定开始时的文件和偏移量，遇到轮转或截断时结束本次采集。"""

    def __init__(self, path, fd):
        self.path = path
        self.fd = fd
        identity = os.fstat(fd)
        if not stat.S_ISREG(identity.st_mode):
            raise CaptureError("HOST_LOG_NOT_REGULAR")
        self.identity = identity.st_dev, identity.st_ino
        self.offset = identity.st_size
        self.since_ms = time.time_ns() // 1_000_000
        # 只检查窗口前一个字节是否为换行，避免将旧行的后半段作为新日志。
        partial = self.offset > 0 and os.pread(fd, 1, self.offset - 1) != b"\n"
        self.lines = Lines(skipping=partial)

    def read(self):
        try:
            current = self.path.stat()
        except FileNotFoundError as error:
            raise CaptureError("HOST_LOG_CHANGED") from error
        if (current.st_dev, current.st_ino) != self.identity or current.st_size < self.offset:
            raise CaptureError("HOST_LOG_CHANGED")
        chunk = os.pread(self.fd, CHUNK_BYTES, self.offset)
        self.offset += len(chunk)
        return self.lines.feed(chunk)


@contextmanager
def host_input(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NONBLOCK)
    except OSError as error:
        raise CaptureError("HOST_LOG_UNAVAILABLE") from error
    try:
        yield HostTail(path, fd)
    finally:
        os.close(fd)


def adb(args, failure):
    try:
        result = subprocess.run(
            ["adb", *args], capture_output=True, text=True, errors="replace", timeout=4, check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        raise CaptureError(failure) from error
    if result.returncode != 0:
        raise CaptureError(failure)
    return result.stdout


def choose_device(requested):
    listing = adb(["devices"], "ADB_UNAVAILABLE")
    serials = [line.split("\t")[0] for line in listing.splitlines() if line.endswith("\tdevice")]
    if requested:
        if requested not in serials:
            raise CaptureError("DEVICE_UNAVAILABLE")
        return requested
    if not serials:
        raise CaptureError("NO_DEVICE")
    if len(serials) != 1:
        raise CaptureError("MULTIPLE_DEVICES")
    return serials[0]


def read_pid(device):
    pid = adb([*device, "shell", "pidof", PACKAGE], "APP_PID_UNAVAILABLE").strip()
    if re.fullmatch(r"[1-9]\d{0,9}", pid) is None:
        raise CaptureError("APP_PID_UNAVAILABLE")
    return pid


def read_app_version(device):
    info = adb([*device, "shell", "dumpsys", "package", PACKAGE], "APP_VERSION_UNAVAILABLE")
    version = re.search(
        r"^\s*versionName=(\d{1,8}(?:\.\d{1,8}){1,3}(?:-[A-Za-z0-9.-]{1,24})?(?:\+[A-Za-z0-9.-]{1,24})?)\s*$",
        info, re.M,
    )
    code = re.search(r"^\s*versionCode=(\d{1,12})\b", info, re.M)
    if version is None or code is None:
        raise CaptureError("APP_VERSION_UNAVAILABLE")
    return {"appVersion": version[1], "versionCode": int(code[1])}


def verify_foreground(device):
    info = adb([*device, "shell", "dumpsys", "activity", "activities"], "APP_NOT_FOREGROUND")
    resumed = re.findall(r"^\s*(?:topResumedActivity|mResumedActivity)\s*[:=]\s*ActivityRecord\{\S+ u\d+ ([^/ ]+)/", info, re.M)
    if not resumed or resumed[0] != PACKAGE:
        raise CaptureError("APP_NOT_FOREGROUND")


def read_start(device):
    marker = adb([*device, "shell", "date", "+%s.%N"], "DEVICE_TIME_UNAVAILABLE").strip()
    if re.fullmatch(r"\d{1,11}\.\d{1,9}", marker) is None:
        raise CaptureError("DEVICE_TIME_UNAVAILABLE")
    return marker


@contextmanager
def start_logcat(device, pid, marker):
    command = ["adb", *device, "logcat", "-b", "main", "--pid=" + pid, "-T", marker,
               "-v", "threadtime", "-v", "epoch", "-v", "usec", "OaiConnection:D", "*:S"]
    try:
        process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    except OSError as error:
        raise CaptureError("LOGCAT_UNAVAILABLE") from error
    try:
        yield process
    finally:
        with process:
            process.terminate()
            try:
                process.wait(timeout=1)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def record_events(target, events):
    for event in events:
        if event is not None:
            if len(target) >= MAX_EVENTS:
                raise CaptureError("EVENT_LIMIT")
            target.append(event)


def collect_logcat(process, host, redactor, duration):
    fd = process.stdout.fileno()
    lines = Lines()
    android_events = []
    host_events = []
    until = time.monotonic() + duration
    with selectors.DefaultSelector() as reader:
        reader.register(fd, selectors.EVENT_READ)
        while (remaining := until - time.monotonic()) > 0:
            if reader.select(timeout=min(0.1, remaining)):
                chunk = os.read(fd, CHUNK_BYTES)
                if not chunk:
                    raise CaptureError("LOGCAT_STOPPED")
                record_events(android_events, (redactor.android(line) for line in lines.feed(chunk)))
            if host is not None:
                record_events(host_events, (redactor.host(line, host.since_ms) for line in host.read()))
    if process.poll() is not None:
        raise CaptureError("LOGCAT_STOPPED")
    return android_events, host_events


def save_capture(metadata, android_events, host_events):
    ARTIFACTS.mkdir(parents=True, exist_ok=True)
    directory = Path(mkdtemp(prefix="codex-", dir=ARTIFACTS))
    path = directory / "events.jsonl"
    with path.open("x", encoding="utf-8") as output:
        print(json.dumps(metadata), file=output)
        for event in sorted(android_events + host_events, key=lambda event: event["atMs"]):
            print(json.dumps(event), file=output)
    return path


def require_evidence(device, pid, host, android_events, host_events):
    if read_pid(device) != pid:
        raise CaptureError("APP_PID_CHANGED")
    if not android_events:
        raise CaptureError("NO_ANDROID_EVIDENCE")
    if host is not None and not host_events:
        raise CaptureError("NO_HOST_EVIDENCE")


def capture(args):
    device = ["-s", choose_device(args.device)]
    version = read_app_version(device)
    verify_foreground(device)
    pid = read_pid(device)
    with host_input(args.host_log) if args.host_log is not None else nullcontext() as host:
        marker = read_start(device)
        redactor = EventFilter(pid, epoch_ns(marker))
        with start_logcat(device, pid, marker) as process:
            android_events, host_events = collect_logcat(process, host, redactor, args.seconds)
        require_evidence(device, pid, host, android_events, host_events)
    metadata = {
        "type": "CAPTURE", "process": redactor.alias("process", pid), "durationSeconds": args.seconds,
        "androidEvents": len(android_events), "hostEvents": len(host_events), **version,
        "invalidJsonLines": redactor.invalid_json_lines, "invalidHostTimestamps": redactor.invalid_host_timestamps,
    }
    return save_capture(metadata, android_events, host_events)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device", help="ADB 设备序列号，缺省时只允许唯一已授权设备")
    parser.add_argument("--host-log", type=Path, help="可选，本地 Host 正在追加的 web.log")
    parser.add_argument("--seconds", type=int, default=60, help="采集时间，范围 1 到 60 秒")
    args = parser.parse_args()
    if not 1 <= args.seconds <= 60:
        parser.error("采集时间必须在 1 到 60 秒之间")
    try:
        path = capture(args)
    except CaptureError as error:
        print(json.dumps({"status": "FAIL", "reason": str(error)}))
        return 1
    except OSError:
        print(json.dumps({"status": "FAIL", "reason": "LOCAL_IO_FAILED"}))
        return 1
    except KeyboardInterrupt:
        print(json.dumps({"status": "FAIL", "reason": "INTERRUPTED"}))
        return 130
    print(json.dumps({"status": "PASS", "path": str(path)}))
    return 0


def on_termination(_signal, _frame):
    raise KeyboardInterrupt


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, on_termination)
    sys.exit(main())
