"""用受控的设备响应验证助手验收如何报告进程和清理故障。"""

import hashlib
import json
import os
import select
import shutil
import signal
import subprocess
from asyncio import CancelledError
from pathlib import Path
from subprocess import CompletedProcess, TimeoutExpired
from traceback import format_exception
from types import SimpleNamespace

import pytest

from tools.e2e import real_agent
from tools.e2e import run as cli
from tools.e2e.core import DEFAULT_APK_REL_PATH, E2EDeviceError, EvidenceRecorder
from tools.e2e.real_recording import RealRecordingDevice


def process_device(after, exits=None):
    samples = iter((CompletedProcess([], 0, "17509\n", ""), after))
    device = RealRecordingDevice.__new__(RealRecordingDevice)

    def adb(args, **_kwargs):
        if args[:2] == ["shell", "pidof"]:
            result = next(samples)
        elif args[:4] == ["shell", "dumpsys", "activity", "exit-info"] and exits is not None:
            result = exits
        else:
            pytest.fail(f"未预期的设备命令 {args}")
        if isinstance(result, Exception):
            raise result
        return result

    device._run = adb
    return device


def test_process_probe_offline_preserves_original_failure():
    device = process_device(CompletedProcess([], 1, "", "设备日志私密正文"))
    original = AssertionError("等待原会话恢复超时")

    with pytest.raises(AssertionError) as failure:
        with device.require_same_process():
            raise original

    assert failure.value is original
    assert failure.value.__notes__ == ["设备通信失败，无法核对应用进程"]


@pytest.mark.parametrize("original", [
    E2EDeviceError("恢复应用失败"), TimeoutError("恢复应用超时"), TimeoutExpired(["恢复应用"], 10),
])
def test_process_exit_explains_failed_relaunch(original):
    device = process_device(
        CompletedProcess([], 0, "18000\n", ""),
        CompletedProcess([], 0, "pid=17508 reason=5\npid=17509 reason=4 description=系统日志私密正文", ""),
    )

    with pytest.raises(AssertionError, match="验收时应用崩溃，系统原因码 4，未再次发送") as failure:
        with device.require_same_process():
            raise original

    assert failure.value.__cause__ is original
    assert "系统日志私密正文" not in str(failure.value)


@pytest.mark.parametrize("exits", [
    CompletedProcess([], 1, "模拟的私密日志正文", ""), E2EDeviceError("模拟的私密日志正文"),
])
def test_exit_lookup_failure_preserves_original_failure(exits):
    device = process_device(CompletedProcess([], 1, "", ""), exits)
    original = AssertionError("等待原会话恢复超时")

    with pytest.raises(AssertionError) as failure:
        with device.require_same_process():
            raise original

    assert failure.value is original
    assert failure.value.__notes__ == ["设备通信失败，无法核对应用退出原因"]


def test_unclear_pid_does_not_confirm_a_process_exit():
    device = process_device(CompletedProcess([], 0, "17509 18000\n", ""))
    original = AssertionError("等待原会话恢复超时")

    with pytest.raises(AssertionError) as failure:
        with device.require_same_process():
            raise original

    assert failure.value is original
    assert failure.value.__notes__ == ["设备通信失败，无法核对应用进程"]


def test_cancelled_process_check_does_not_probe_again():
    device = process_device(None)
    original = CancelledError("取消验收")

    with pytest.raises(CancelledError) as failure:
        with device.require_same_process():
            raise original

    assert failure.value is original


@pytest.fixture
def exercise_with_failing_reverse_cleanup(monkeypatch, tmp_path):
    apk = tmp_path / DEFAULT_APK_REL_PATH
    apk.parent.mkdir(parents=True)
    apk.write_bytes(b"apk")
    config = tmp_path / "endpoint.json"
    config.write_text(json.dumps({
        "origin": "http://127.0.0.1:18765", "account": "测试账号", "password": "测试口令",
        "host": "隔离电脑", "events": str(tmp_path / "events.jsonl"),
    }), encoding="utf-8")
    monkeypatch.setenv("OAI_E2E_REAL_CONFIG", str(config))
    driver = real_agent.RealDevice(serial="emulator-5554", repo_root=tmp_path)

    def reply(installed, args):
        if args == ["reverse", "--remove", "tcp:18765"]:
            raise E2EDeviceError("模拟的清理私密日志正文")
        if args == ["devices"]:
            return CompletedProcess(args, 0, f"List of devices attached\n{driver.serial}\tdevice\n", "")
        if args == ["reverse", "tcp:18765", "tcp:18765"]:
            return CompletedProcess(args, 0, "", "")
        if args[:3] == ["shell", "pm", "path"]:
            return CompletedProcess(args, 0, "package:/test/base.apk\n", "")
        if args == ["shell", "sha256sum", "/test/base.apk"]:
            if isinstance(installed, BaseException):
                raise installed
            digest = hashlib.sha256(apk.read_bytes()).hexdigest() if installed else "0" * 64
            return CompletedProcess(args, 0, f"{digest}  /test/base.apk\n", "")
        if args[:2] == ["shell", "pidof"]:
            return CompletedProcess(args, 0, "17509\n", "")
        pytest.fail(f"未预期的设备命令 {args}")

    def run(installed):
        driver._run = lambda args, **_: reply(installed, args)
        args = SimpleNamespace(agent="pi", model=None, rounds=1)
        return real_agent.exercise_agent(driver, args, EvidenceRecorder(), tmp_path, "agent_message_identity", None)

    return run


def test_reverse_cleanup_failure_preserves_package_failure(exercise_with_failing_reverse_cleanup):
    with pytest.raises(AssertionError, match="APK 不一致") as failure:
        exercise_with_failing_reverse_cleanup(installed=False)

    assert failure.value.__notes__ == ["无法移除验收使用的 ADB 反向转发"]


def test_reverse_cleanup_failure_preserves_cancellation(exercise_with_failing_reverse_cleanup):
    original = CancelledError("取消验收")

    with pytest.raises(CancelledError) as failure:
        exercise_with_failing_reverse_cleanup(installed=original)

    assert failure.value is original
    assert failure.value.__notes__ == ["无法移除验收使用的 ADB 反向转发"]


@pytest.fixture
def completed_chat(monkeypatch):
    chat = SimpleNamespace(
        connect=lambda _: None, prepare=lambda: None, send_once=lambda: ("测试消息", "测试回复"), reopen=lambda _: None,
    )
    monkeypatch.setattr(real_agent, "RealChat", lambda _: chat)


def test_reverse_cleanup_failure_fails_a_successful_run(completed_chat, exercise_with_failing_reverse_cleanup):
    with pytest.raises(E2EDeviceError, match="^无法移除验收使用的 ADB 反向转发$") as failure:
        exercise_with_failing_reverse_cleanup(installed=True)

    assert "模拟的清理私密日志正文" not in "".join(format_exception(failure.value))


@pytest.mark.parametrize("original", [AssertionError("验收未完成"), CancelledError("验收取消")])
def test_recording_cleanup_keeps_original_without_adb_details(tmp_path, monkeypatch, original):
    device = RealRecordingDevice("emulator-example")
    monkeypatch.setattr(shutil, "which", lambda name: name)

    def reply(args, **_):
        if args[:3] == ["emu", "screenrecord", "start"]:
            return CompletedProcess(args, 0, "OK", "")
        assert args == ["emu", "screenrecord", "stop"]
        raise E2EDeviceError("私密设备输出")

    device._run = reply
    with pytest.raises(type(original)) as failure:
        with device.recording(tmp_path / "record.webm"):
            raise original

    assert failure.value is original
    assert failure.value.__notes__ == ["录屏未正常结束"]
    assert "私密设备输出" not in "".join(format_exception(failure.value))


def test_cleanup_failure_ignores_already_handled_errors(completed_chat, exercise_with_failing_reverse_cleanup):
    try:
        raise TimeoutError("上一次验收已处理")
    except TimeoutError:
        with pytest.raises(E2EDeviceError, match="^无法移除验收使用的 ADB 反向转发$"):
            exercise_with_failing_reverse_cleanup(installed=True)


HOST = """
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
export class IdentityStore {}
export const resolveConfig = config => config
export class HostPluginRuntime {
  constructor(config, ids, log) {
    this.file = join(dirname(config.acp.backends[0].cwd), 'events.jsonl')
    this.log = log
    this.config = config
  }
  async start() {
    this.log.info('call', {method: 'session/prompt', body: 'private text'})
    this.log.info('ACP prompt finished', {stopReason: 'end_turn'})
    const native = this.config.codex?.enabled === true
    if (native) this.recordCodexCalls()
    const text = readFileSync(this.file, 'utf8')
    const rows = text.trim().split('\\n').slice(-2).map(line => JSON.parse(line))
    if (text.includes('private')) throw new Error('日志未脱敏')
    if (native && (text.includes('session/prompt') || rows[0]?.method !== 'dsh/skills' ||
        rows[0]?.result !== 'ok' || rows[1]?.method !== 'turn/start' || rows[1]?.result !== 'failed')) {
      throw new Error('原生调用未按顺序脱敏记录')
    }
    if (!native && (rows[0]?.method !== 'session/prompt' || rows[1]?.stop !== 'end_turn')) {
      throw new Error('原有 ACP 证据未保留')
    }
  }
  recordCodexCalls() {
    this.log.debug('host rpc ok', {method: 'codex.app.call', subMethod: 'dsh/skills', names: ['private skill']})
    this.log.warn('Codex call failed', {method: 'turn/start', code: 'private failure'})
    this.log.debug('host rpc ok', {method: 'codex.app.call', subMethod: 'private method'})
  }
  async authorizeHostWithAccount() {
    if (process.env.CHECK_FAILURE === 'startup') throw new Error('验收电脑启动失败')
  }
  hostStatus() { return {online: true} }
  acpStatus() { return {state: 'ready', availableBackends: []} }
  codexStatus() { return {available: this.config.codex?.enabled === true} }
  async codexCall({method, params}) {
    const cwd = this.config.acp.backends[0].cwd
    if (dirname(process.env.CODEX_HOME) !== dirname(cwd)) throw new Error('Codex 未隔离')
    if (method === 'project/create' && params.roots[0].path === cwd) return {project: {id: 'project'}}
    if (method === 'thread/start' && params.cwd === cwd) return {thread: {id: 'thread'}}
    if (method === 'turn/start' && params.threadId === 'thread') {
      this.saved = true
      return {turn: {id: 'turn'}}
    }
    if (method === 'thread/name/set' && params.threadId === 'thread') {
      this.thread = {id: params.threadId, name: params.name}
      return {}
    }
    if (method === 'thread/list' && params.cwd === cwd) return {data: this.saved ? [this.thread] : []}
    if (method === 'dsh/skills' && params.threadId === 'thread') {
      if (process.env.CHECK_FAILURE) throw new Error('private upstream detail')
      const skill = readFileSync(join(cwd, '.agents', 'skills', 'oai-e2e-command-check', 'SKILL.md'), 'utf8')
      if (skill.includes('name: oai-e2e-command-check')) return {names: ['oai-e2e-command-check']}
    }
    throw new Error('调用了意外的 Codex 方法')
  }
  async close() { if (process.env.CHECK_FAILURE) throw new Error('private host detail') }
}
"""


def create_isolated_host(tmp_path):
    """用进程标准输入输出替代远程服务与已安装插件。"""
    entry = tmp_path / "tools/e2e/real_remote_host.mjs"
    server = tmp_path / "tools/remote-server/fixed-server.mjs"
    entry.parent.mkdir(parents=True)
    server.parent.mkdir()
    for name in (entry.name, "real_codex_host.mjs", "acceptance_cleanup.mjs"):
        shutil.copyfile(Path(__file__).with_name(name), entry.parent / name)
    server.write_text("""
import { writeFile } from 'node:fs/promises'
console.log('{}')
for await (const chunk of process.stdin) { void chunk }
await writeFile('closed', 'ok')
if (process.env.CHECK_FAILURE) process.exitCode = 1
""", encoding="utf-8")
    plugin = tmp_path / "host.mjs"
    plugin.write_text(HOST, encoding="utf-8")
    manifest = tmp_path / "package.json"
    manifest.write_text('{"version":"1.0"}', encoding="utf-8")
    env = dict(os.environ, TMPDIR=str(tmp_path), OAI_E2E_HOST_PLUGIN=str(plugin), OAI_E2E_DSH_MANIFEST=str(manifest))
    return entry, env


@pytest.mark.parametrize("codex_commands", [False, True])
def test_host_log_is_readable_before_the_next_call_and_server_shuts_down(tmp_path, codex_commands):
    entry, env = create_isolated_host(tmp_path)
    command = ["node", entry, *(["--codex-commands"] if codex_commands else [])]
    checked = subprocess.run(command, input="q\n", capture_output=True, text=True, env=env, timeout=10)
    assert checked.returncode == 0, checked.stderr
    assert (tmp_path / "closed").read_text() == "ok"
    if codex_commands:
        config_path = next(line.split("=", 1)[1] for line in checked.stdout.splitlines()
                           if line.startswith("OAI_E2E_REAL_CONFIG="))
        config = json.loads(Path(config_path).read_text(encoding="utf-8"))
        assert (config["codex_thread"], config["codex_skill"]) == ("thread", "oai-e2e-command-check")


@pytest.mark.parametrize(("stage", "stop", "expected"), [
    ("start", signal.SIGINT, 130),
    ("project/create", signal.SIGTERM, 143),
    ("thread/start", signal.SIGINT, 130),
])
def test_cancellation_stops_boot_before_next_request_and_preserves_exit_code(tmp_path, stage, stop, expected):
    entry, env = create_isolated_host(tmp_path)
    # 由测试插件向当前测试进程本身发信号，待信号被收到后再结束本次调用。
    plugin = Path(env["OAI_E2E_HOST_PLUGIN"])
    plugin.write_text(HOST + """
import { once } from 'node:events'
const api = HostPluginRuntime.prototype
let cancelled = false
for (const name of ['start', 'authorizeHostWithAccount', 'codexCall', 'close']) {
  const original = api[name]
  api[name] = async function (...args) {
    const stage = name === 'codexCall' ? args[0].method : name
    if (cancelled) console.log('后续调用', stage)
    if (stage === process.env.CANCEL_AT) {
      const stop = process.env.CANCEL_SIGNAL
      const received = once(process, stop)
      cancelled = true
      process.kill(process.pid, stop)
      await received
    }
    return original.apply(this, args)
  }
}
""", encoding="utf-8")
    env.update(CANCEL_AT=stage, CANCEL_SIGNAL=stop.name, CHECK_FAILURE="1" if stage == "thread/start" else "")
    command = ["node", entry, "--codex-commands"]
    checked = subprocess.run(command, input="", capture_output=True, text=True, env=env, timeout=10)
    assert [line for line in checked.stdout.splitlines() if line.startswith("后续调用")] == ["后续调用 close"], checked.stderr
    assert "OAI_E2E_REAL_CONFIG=" not in checked.stdout
    assert (tmp_path / "closed").read_text() == "ok"
    assert checked.returncode == expected, checked.stderr
    if env["CHECK_FAILURE"]:
        assert "验收电脑未正常关闭" in checked.stderr and "验收服务未正常退出" in checked.stderr
    assert "private" not in checked.stderr


@pytest.mark.parametrize(("stop", "expected"), [(signal.SIGINT, 130), (signal.SIGTERM, 143)])
def test_operator_signal_after_ready_is_not_a_successful_quit(tmp_path, stop, expected):
    entry, env = create_isolated_host(tmp_path)
    # 等待公开的就绪通知，模拟操作者取消已启动的专用验收服务。
    command = ["node", entry, "--codex-commands"]
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, text=True, env=env) as process:
        try:
            assert select.select([process.stdout], [], [], 10)[0]
            assert process.stdout.readline().startswith("OAI_E2E_REAL_CONFIG=")
            process.send_signal(stop)
            assert process.wait(timeout=10) == expected
        finally:
            if process.poll() is None:
                process.kill()
    assert (tmp_path / "closed").read_text() == "ok"


def test_acp_host_keeps_startup_failure_when_host_and_server_cleanup_fail(tmp_path):
    entry, env = create_isolated_host(tmp_path)
    env["CHECK_FAILURE"] = "startup"
    checked = subprocess.run(["node", entry], input="q\n", capture_output=True, text=True, env=env, timeout=10)
    assert checked.returncode != 0
    assert "验收电脑启动失败" in checked.stderr
    assert "验收电脑未正常关闭" in checked.stderr and "验收服务未正常退出" in checked.stderr
    assert "private" not in checked.stderr
    assert (tmp_path / "closed").read_text() == "ok"


@pytest.mark.parametrize("primary_failure", [False, True])
def test_codex_host_reports_model_cleanup_with_or_without_primary_failure(tmp_path, primary_failure):
    entry, env = create_isolated_host(tmp_path)
    # 回环服务关闭后才报告故障，验证最后一道清理也不能覆盖原错误。
    fault = tmp_path / "model-fault.mjs"
    fault.write_text("""
import { Server } from 'node:http'
const close = Server.prototype.close
Server.prototype.close = function (callback) {
  return close.call(this, () => callback?.(new Error('private model detail')))
}
""", encoding="utf-8")
    env["CHECK_FAILURE"] = "1" if primary_failure else ""
    command = ["node", "--import", fault, entry, "--codex-commands"]
    checked = subprocess.run(command, input="q\n", capture_output=True, text=True, env=env, timeout=10)
    assert checked.returncode != 0
    if primary_failure:
        assert "隔离的原生 Codex 调用 dsh/skills 失败" in checked.stderr
        assert "验收电脑未正常关闭" in checked.stderr
        assert "验收服务未正常退出" in checked.stderr
    else:
        assert "OAI_E2E_REAL_CONFIG=" in checked.stdout
    assert "验收模型未正常关闭" in checked.stderr
    assert "private" not in checked.stderr


def test_codex_commands_rejects_other_agents_before_device_access(capsys):
    with pytest.raises(SystemExit):
        list(cli.run_scenarios([
            "--scenario", "codex_commands", "--auth-mode", "real-host", "--agent", "pi",
            "--device", "emulator-1234",
        ]))
    assert "--agent codex" in capsys.readouterr().err


def test_codex_commands_rejects_recording_of_the_skill_directory(capsys, monkeypatch):
    from tools.e2e import real_agent

    monkeypatch.setattr(real_agent, "CodexCommandDevice", lambda **_: pytest.fail("已开始连接设备"))
    with pytest.raises(SystemExit):
        list(cli.run_scenarios([
            "--scenario", "codex_commands", "--auth-mode", "real-host", "--agent", "codex",
            "--device", "emulator-1234", "--record",
        ]))
    assert "录屏" in capsys.readouterr().err
