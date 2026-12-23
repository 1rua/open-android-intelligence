import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs, { chmodSync, mkdirSync, mkdtempSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { runPhone } from '../../integrations/skills/oai-phone-control/scripts/phone.mjs';
import { marker, remote, status, writeOps } from './phone-device-smoke-fixtures.mjs';
import { runSmoke } from './phone-device-smoke.mjs';

test('状态、数据和屏幕场景只派发对应检查，省略场景仍完整只读', async () => {
  const data = ['notifications.query', 'sms.query', 'call_log.query'];
  const screen = ['ui.dump_tree', 'ui.capture_som', 'phone.status', 'ui.dump_tree'];
  for (const [scenario, expected] of [
    ['status', []], ['data', data], ['screen', screen], ['all', [...data, ...screen]], [undefined, [...data, ...screen]],
  ]) {
    const { invoke, calls } = remote();
    const report = await runSmoke({ scenario }, invoke);
    assert.equal(report.verdict, 'VERIFIED');
    assert.deepEqual(calls.map(item => item.op), ['phone.status', ...expected]);
    if (scenario === 'status') assert.deepEqual(Object.keys(report.checks), ['phone.status']);
  }
});

test('全部手机预检只请求状态，保留设备和请求编号并分别报告未回应和未授权', async () => {
  const ready = 'connected_phone_a1', silent = 'connected_phone_b2', guest = 'unbound_visitor_c3';
  const readyId = '98471788-f7bc-4123-ada3-6a5ba679ef9f', silentId = 'a6be80f2-155e-4e0f-bd07-c768994cce7b';
  const hostSnapshot = { connectedClients: [{ deviceId: guest, name: marker }] };
  const report = await runSmoke({ scenario: 'status', all: true, hostSnapshot }, async command => {
    assert.deepEqual(command, { op: 'phone.status', all: true, args: hostSnapshot, timeoutMs: 4000 });
    return {
      state: 'completed', scope: 'host_bindings_and_phone_probes', devices: [
        { deviceId: ready, requestId: readyId, state: 'completed', responded: true, binding: 'verified', result: status() },
        { deviceId: silent, requestId: silentId, state: 'not_dispatched', responded: false, binding: 'saved', error: 'PHONE_TIMEOUT' },
        { deviceId: guest, state: 'not_dispatched', responded: false, binding: 'unbound', error: 'PHONE_STATUS_REQUIRED', name: marker },
      ],
    };
  });
  assert.equal(report.verdict, 'BLOCKED');
  assert.equal(report.scope, 'host_bindings_and_phone_probes');
  assert.deepEqual(report.devices.map(row => [row.deviceId, row.requestId, row.verdict, row.reason, row.locked]), [
    [ready, readyId, 'VERIFIED', undefined, false],
    [silent, silentId, 'BLOCKED', 'PHONE_TIMEOUT', undefined],
    [guest, undefined, 'BLOCKED', 'PHONE_STATUS_REQUIRED', undefined],
  ]);
  assert.equal(JSON.stringify(report).includes(marker), false);
});

test('控制仅对屏幕或完整场景开放，场景错误时连状态也不查询', async () => {
  for (const scenario of ['status', 'data', marker]) {
    const { invoke, calls } = remote();
    await assert.rejects(runSmoke({ scenario, control: true }, invoke), /INVALID_SCENARIO|CONTROL_REQUIRES_SCREEN/);
    assert.deepEqual(calls, []);
  }
  const { invoke, calls } = remote();
  const report = await runSmoke({ scenario: 'screen', control: true }, invoke);
  assert.equal(report.checks.control.verdict, 'VERIFIED');
  assert.deepEqual(calls.filter(c => writeOps.includes(c.op)).map(c => c.op),
    ['ui.launch_app', 'ui.scroll', 'ui.scroll', 'ui.global_action']);
  assert.equal(calls.some(c => c.op.endsWith('.query')), false);
});

test('全机预检不能扩大为数据、屏幕或重新绑定，也不能混合指定目标', async () => {
  for (const options of [{ scenario: 'data' }, { scenario: 'screen' }, { scenario: 'all' },
    { control: true }, { deviceId: marker }, { evidence: marker }]) {
    const { invoke, calls } = remote();
    await assert.rejects(runSmoke({ scenario: 'status', all: true, ...options }, invoke), /INVALID_STATUS_ALL/);
    assert.deepEqual(calls, []);
  }
  const unused = isolatedBinding();
  for (const command of [{ op: 'sms.send' }, { op: 'notifications.query' }, { op: 'configure' }, { op: 'ports' },
    { op: 'phone.status', rebind: true }, { op: 'phone.status', deviceId: marker }]) {
    await assert.rejects(runPhone({ args: {}, all: true, ...command }, unused), /INVALID_OPERATION/);
  }
  assert.equal(JSON.parse(cli('--scenario', 'status', '--all', '--control').stdout).reason, 'INVALID_STATUS_ALL');
});

function scratch() {
  return mkdtempSync(join(tmpdir(), 'oai-phone-evidence-test-'));
}

function isolatedCli(script, args, isolatedHome = scratch()) {
  const env = { ...process.env, HOME: isolatedHome, USERPROFILE: isolatedHome };
  const result = spawnSync(process.execPath, [script, ...args], {
    env, encoding: 'utf8', timeout: 4000,
  });
  assert.equal(result.stderr, '');
  assert.ifError(result.error);
  assert.equal(result.stdout.includes(marker), false);
  return result;
}

function cli(...args) {
  return isolatedCli('tools/remote/phone-device-smoke.mjs', args);
}

function withTimeout(seconds) {
  const timeout = `--timeout=${seconds}`;
  const phone = isolatedCli('integrations/skills/oai-phone-control/scripts/phone.mjs', ['sms.send', timeout]);
  const smoke = cli('--scenario', 'status', timeout);
  return { phone: { code: phone.status, ...JSON.parse(phone.stdout) }, smoke: { code: smoke.status, ...JSON.parse(smoke.stdout) } };
}

test('手机指令和预检命令按同一毫秒范围校验超时', () => {
  for (const seconds of ['0', '-1', '0.0001', '2147483.648', '无效']) {
    const { phone, smoke } = withTimeout(seconds);
    assert.deepEqual(phone, { code: 1, state: 'not_dispatched', error: 'INVALID_TIMEOUT' });
    assert.deepEqual(smoke, { code: 1, verdict: 'FAILED', reason: 'INVALID_TIMEOUT' });
  }
  // 通过参数校验后，在没有绑定的临时目录里结束，避免启动监听。
  for (const seconds of ['0.001', '2147483.647']) {
    const { phone, smoke } = withTimeout(seconds);
    assert.equal(phone.error, 'PHONE_STATUS_REQUIRED');
    assert.equal(smoke.checks['phone.status'].reason, 'PHONE_STATUS_REQUIRED');
  }
});

for (const [parent, context] of [[false, '无法列出绑定目录'], [true, '无法查看绑定目录']]) {
  test(`${context}时两个批量命令都返回绑定不可读`, { skip: process.platform === 'win32' || process.getuid?.() === 0 }, () => {
    const isolatedHome = scratch();
    const directory = join(isolatedHome, '.oai-phone-control');
    mkdirSync(directory, { mode: 0o700 });
    const inaccessible = parent ? isolatedHome : directory;
    chmodSync(inaccessible, parent ? 0o600 : 0o300);
    try {
      const phone = isolatedCli('integrations/skills/oai-phone-control/scripts/phone.mjs', ['phone.status', '--all'], isolatedHome);
      const smoke = isolatedCli('tools/remote/phone-device-smoke.mjs', ['--scenario', 'status', '--all'], isolatedHome);
      assert.deepEqual([phone.status, JSON.parse(phone.stdout), smoke.status, JSON.parse(smoke.stdout)], [
        1, { state: 'not_dispatched', error: 'BINDING_UNAVAILABLE' },
        1, { verdict: 'FAILED', reason: 'BINDING_UNAVAILABLE' },
      ]);
    } finally {
      chmodSync(inaccessible, 0o700);
    }
  });
}

test('命令行提供中文帮助，状态预检不能被追加参数扩大范围', () => {
  const help = cli('--help');
  assert.equal(help.status, 0);
  assert.match(help.stdout, /只查状态/);
  assert.match(help.stdout, /--scenario status\|data\|screen\|all/);
  assert.match(help.stdout, /--control/);
  assert.match(help.stdout, /--evidence/);
  const duplicate = cli('--scenario', 'status', '--scenario=all');
  assert.equal(duplicate.status, 1);
  assert.equal(JSON.parse(duplicate.stdout).reason, 'INVALID_SCENARIO');
  const invalid = cli('--scenario', marker);
  assert.equal(JSON.parse(invalid.stdout).reason, 'INVALID_SCENARIO');
  const control = cli('--scenario', 'status', '--control');
  assert.equal(JSON.parse(control.stdout).reason, 'CONTROL_REQUIRES_SCREEN');
  const blocked = cli('--scenario', 'status');
  assert.equal(blocked.status, 2);
  assert.equal(JSON.parse(blocked.stdout).checks['phone.status'].reason, 'PHONE_STATUS_REQUIRED');
});

test('真机命令在参数错误时也不回显设备和报告路径', () => {
  const result = cli('--scenario', 'invalid', '--device', marker, '--evidence', evidencePath());
  assert.equal(result.status, 1);
  assert.deepEqual(JSON.parse(result.stdout), { verdict: 'FAILED', reason: 'INVALID_SCENARIO' });
  // npm 的默认横幅会打印参数。文档中的快捷命令使用静默模式，只显示脱敏结果。
  const home = scratch();
  const check = spawnSync('npm', ['--silent', 'run', 'phone:doctor', '--', '--scenario', 'screen'], {
    env: { ...process.env, HOME: home, USERPROFILE: home }, encoding: 'utf8', timeout: 10000,
  });
  assert.ifError(check.error);
  assert.equal(check.status, 1);
  assert.deepEqual(JSON.parse(check.stdout), { verdict: 'FAILED', reason: 'INVALID_SCENARIO' });
});

// 合成绑定只在临时目录和随机回环端口使用，手机不会连接这个进程。
function isolatedBinding() {
  const directory = scratch();
  const bindingKey = Buffer.alloc(32, 1).toString('base64');
  writeFileSync(join(directory, 'binding.json'), JSON.stringify({ deviceId: marker, bindingKey }), { mode: 0o600 });
  return { directory, port: 0, boundOnly: true };
}

test('Skill 监听前交出本次请求编号，记录失败不会开始监听', async () => {
  const order = [];
  const command = { op: 'phone.status', args: {}, deviceId: marker, timeoutMs: 150 };
  const runtime = {
    ...isolatedBinding(),
    onReady() { order.push('ready'); },
    onRequest(id) { order.push(id); },
  };
  const reply = await runPhone(command, runtime);
  assert.equal(reply.state, 'not_dispatched');
  assert.deepEqual(order, [reply.requestId, 'ready']);
  assert.match(reply.requestId, /^[a-f0-9-]{36}$/);
  await assert.rejects(runPhone(command, { ...runtime, onRequest() { throw Error(marker); } }), { message: marker });
  assert.equal(order.length, 2);
});

function evidencePath() {
  return join(scratch(), marker + '.jsonl');
}

test('中途失去绑定、被拒、取消或等待确认时整轮停止，不再查询其他数据', async () => {
  for (const state of ['unbound', 'denied', 'cancelled', 'awaiting_confirmation', 'not_dispatched']) {
    for (const evidence of [undefined, evidencePath()]) {
      const { invoke } = remote(({ op }, reply) => {
        if (op !== 'notifications.query') return;
        reply.state = state;
        if (state === 'not_dispatched') reply.error = 'DEVICE_SELECTION_REQUIRED';
      });
      const calls = [];
      const report = await runSmoke({ evidence, scenario: 'data' }, (command, runtime) => {
        calls.push(command.op);
        // 绑定检查发生在请求编号交给监听器之前。
        if (state === 'unbound' && command.op === 'notifications.query') throw Error('PHONE_STATUS_REQUIRED');
        return invoke(command, runtime);
      });
      assert.deepEqual(calls, ['phone.status', 'notifications.query']);
      assert.equal(report.verdict, 'BLOCKED');
      assert.equal(report.checks['sms.query'].reason, 'STOPPED');
    }
  }
});

function events(path) {
  const json = readFileSync(path, 'utf8');
  for (const secret of [marker, 'private-snapshot', 'screen.png', 'w17:', '设置', 'com.android.settings']) {
    assert.equal(json.includes(secret), false);
  }
  assert.ok(json.endsWith('\n'));
  return json.trimEnd().split('\n').map(line => {
    const { atMs, ...row } = JSON.parse(line);
    assert.ok(Number.isSafeInteger(atMs) && atMs > 0 && atMs <= Date.now());
    return row;
  });
}

test('手机要求重绑或重新授权时记录未派发，后续操作全部停止', async () => {
  for (const error of ['PHONE_REBIND_REQUIRED', 'PHONE_REAUTHORIZATION_REQUIRED']) {
    const evidence = evidencePath();
    const { calls, invoke } = remote(({ op }, reply) => {
      if (op === 'notifications.query') Object.assign(reply, { state: 'not_dispatched', error });
    });
    const report = await runSmoke({ evidence, scenario: 'data' }, invoke);
    assert.deepEqual(calls.map(item => item.op), ['phone.status', 'notifications.query']);
    assert.equal(report.verdict, 'FAILED');
    assert.equal(report.checks['notifications.query'].reason, error);
    const last = events(evidence).filter(row => row.event === 'receipt').at(-1);
    assert.equal(last.state, 'not_dispatched');
  }
});

test('状态请求先持久记录派发前编号，再记录回执与核验结论，文件只对当前用户开放', async () => {
  const evidence = evidencePath();
  let requestId;
  let atDispatch;
  const { invoke } = remote((_, reply) => {
    requestId = reply.requestId;
    atDispatch = events(evidence);
  });
  const report = await runSmoke({ evidence, scenario: 'status', deviceId: marker }, invoke);
  assert.equal(report.verdict, 'VERIFIED');
  if (process.platform !== 'win32') assert.equal(statSync(evidence).mode & 0o777, 0o600);
  assert.match(requestId, /^[a-f0-9-]{36}$/);
  const op = 'phone.status';
  assert.deepEqual(atDispatch, [{ event: 'prepared', op, requestId, state: 'outcome_unknown' }]);
  assert.deepEqual(events(evidence), [
    ...atDispatch,
    { event: 'receipt', op, requestId, state: 'completed' },
    { event: 'check', check: op, verdict: 'VERIFIED' },
    { event: 'summary', verdict: 'VERIFIED' },
  ]);
});

test('选机失败发生在登记请求前时保留阻断原因，无须伪造设备编号或回执', async () => {
  const evidence = evidencePath();
  const calls = [];
  const report = await runSmoke({ scenario: 'data', evidence }, command => {
    calls.push(command.op);
    return { state: 'not_dispatched', error: 'DEVICE_SELECTION_REQUIRED', devices: [{ deviceId: marker }] };
  });
  assert.deepEqual(calls, ['phone.status']);
  assert.deepEqual(report.checks['phone.status'], {
    verdict: 'BLOCKED', reason: 'DEVICE_SELECTION_REQUIRED', state: 'not_dispatched',
  });
  assert.equal(report.verdict, 'BLOCKED');
  assert.equal(JSON.stringify(report).includes(marker), false);
  assert.ok(events(evidence).every(row => row.event === 'check' || row.event === 'summary'));
});

test('缺失、格式无效或与目标不一致的设备编号均不得写入回执', async () => {
  for (const [deviceId, returned] of [
    [undefined, undefined], [undefined, null], [undefined, 123], [undefined, ''],
    [undefined, 'invalid!deviceId'], [marker, `${marker}_other`],
  ]) {
    for (const evidence of [undefined, evidencePath()]) {
      const { invoke, calls } = remote((_, reply) => { reply.deviceId = returned; });
      const report = await runSmoke({ scenario: 'data', deviceId, evidence }, invoke);
      assert.deepEqual(calls.map(call => call.op), ['phone.status']);
      assert.equal(report.verdict, 'FAILED');
      const status = report.checks['phone.status'];
      assert.equal(status.verdict, 'FAILED');
      assert.equal(status.reason, 'DEVICE_MISMATCH');
      assert.equal(JSON.stringify(report).includes(marker), false);
      if (!evidence) continue;
      const requests = events(evidence).filter(row => row.op === 'phone.status');
      assert.equal(requests.length, 1);
      assert.equal(requests[0].event, 'prepared');
      assert.equal(requests[0].state, 'outcome_unknown');
      assert.equal(status.state, 'outcome_unknown');
    }
  }
});

test('截图清理失败保留契约错误码和原请求编号，脱敏记录并停止后续操作', async () => {
  const reason = 'IMAGE_CLEANUP_FAILED';
  for (const thrown of [false, true]) {
    for (const evidence of [undefined, evidencePath()]) {
      const { invoke, calls } = remote(({ op }, reply) => {
        if (op !== 'ui.capture_som') return;
        if (thrown) throw Error(reason, { cause: Error(marker) });
        // Skill 派发后清理暂存文件失败时，原请求的结果仍然未知。
        Object.assign(reply, { state: 'outcome_unknown', error: reason, details: marker });
      });
      const report = await runSmoke({ scenario: 'screen', control: true, evidence }, invoke);
      assert.deepEqual(calls.map(call => call.op), ['phone.status', 'ui.dump_tree', 'ui.capture_som']);
      assert.equal(report.verdict, 'FAILED');
      const capture = report.checks['ui.capture_som'];
      assert.equal(capture.verdict, 'FAILED');
      assert.equal(capture.reason, reason);
      assert.equal(capture.state, thrown && !evidence ? undefined : 'outcome_unknown');
      assert.equal(JSON.stringify(report).includes(marker), false);
      if (!evidence) continue;
      const rows = events(evidence);
      const requests = rows.filter(row => row.op === 'ui.capture_som');
      assert.equal(requests.length, thrown ? 1 : 2);
      assert.equal(requests[0].event, 'prepared');
      assert.ok(requests.every(row => row.requestId === requests[0].requestId && row.state === 'outcome_unknown'));
      assert.deepEqual(rows.find(row => row.check === 'ui.capture_som'), {
        event: 'check', check: 'ui.capture_som', verdict: 'FAILED', reason,
      });
    }
  }
});

test('完整场景的每次派发都有单独编号，控制步骤在后续读树核实后才确认', async () => {
  const evidence = evidencePath();
  const { invoke, calls } = remote();
  const report = await runSmoke({ evidence, control: true }, invoke);
  assert.equal(report.verdict, 'VERIFIED');
  const rows = events(evidence);
  const requests = rows.filter(r => r.event === 'prepared');
  assert.equal(new Set(requests.map(r => r.requestId)).size, calls.length);
  assert.deepEqual(requests.map(r => r.op), calls.map(c => c.op));
  const actions = requests.filter(r => writeOps.includes(r.op));
  const observed = rows.filter(r => r.event === 'observed');
  assert.deepEqual(observed.map(r => r.step), ['opened', 'forward', 'backward', 'back']);
  assert.deepEqual(observed.map(r => r.requestId), actions.map(r => r.requestId));
  for (const row of observed) {
    const previous = rows[rows.indexOf(row) - 1];
    assert.equal(previous.event, 'receipt');
    assert.equal(previous.op, 'ui.dump_tree');
  }
  const allowed = {
    prepared: ['event', 'op', 'requestId', 'state'], receipt: ['event', 'op', 'requestId', 'state'],
    check: ['event', 'check', 'verdict'], observed: ['event', 'step', 'requestId'], summary: ['event', 'verdict'],
  };
  for (const row of rows) assert.deepEqual(Object.keys(row).sort(), [...allowed[row.event]].sort());
});

test('完成回执不能证明滚动，观察失败时不继续滚动或补做动作', async () => {
  const evidence = evidencePath();
  const { invoke, calls } = remote(({ op }, { result }, history) => {
    if (op === 'ui.dump_tree' && history.at(-2).op === 'ui.scroll') result.nodes[2].bounds.top = 80;
  });
  const report = await runSmoke({ evidence, control: true, scenario: 'screen' }, invoke);
  assert.equal(report.verdict, 'FAILED');
  assert.equal(calls.filter(c => c.op === 'ui.scroll').length, 1);
  const rows = events(evidence);
  assert.equal(rows.find(row => row.event === 'receipt' && row.op === 'ui.scroll').state, 'completed');
  assert.deepEqual(rows.filter(row => row.event === 'observed').map(row => row.step), ['opened']);
  assert.deepEqual(rows.at(-2), { event: 'check', check: 'control', verdict: 'FAILED', reason: 'SCROLL_NOT_OBSERVED' });
  assert.deepEqual(rows.at(-1), { event: 'summary', verdict: 'FAILED' });
});

test('已有文件保持原样，命令行不回显路径或系统错误，打开失败时不发请求', async () => {
  const evidence = evidencePath();
  writeFileSync(evidence, marker, { mode: 0o600, flag: 'wx' });
  const { invoke, calls } = remote();
  await assert.rejects(runSmoke({ evidence }, invoke), { message: 'EVIDENCE_OPEN_FAILED' });
  assert.deepEqual(calls, []);
  const existing = cli('--scenario', 'status', '--evidence', evidence);
  assert.equal(existing.status, 1);
  assert.deepEqual(JSON.parse(existing.stdout), { verdict: 'FAILED', reason: 'EVIDENCE_OPEN_FAILED' });
  assert.equal(readFileSync(evidence, 'utf8'), marker);
  const fresh = evidencePath();
  assert.equal(cli('--scenario', 'status', '--evidence', fresh).status, 2);
  assert.deepEqual(events(fresh), [
    { event: 'check', check: 'phone.status', verdict: 'BLOCKED', reason: 'PHONE_STATUS_REQUIRED' },
    { event: 'summary', verdict: 'BLOCKED' },
  ]);
});

test('写入派发前编号失败或回执刷盘失败均立即停止，不重试也不派发下一请求', async t => {
  const syncFile = fs.fsyncSync;
  let remaining;
  t.mock.method(fs, 'fsyncSync', fd => {
    if (remaining-- === 0) throw Error(marker);
    syncFile(fd);
  });
  for (const beforeFailure of [0, 1]) {
    remaining = beforeFailure;
    const { invoke, calls } = remote();
    const evidence = evidencePath();
    await assert.rejects(runSmoke({ evidence, control: true }, invoke), { message: 'EVIDENCE_WRITE_FAILED' });
    assert.deepEqual(calls.map(c => c.op), beforeFailure ? ['phone.status'] : []);
    assert.equal(readFileSync(evidence, 'utf8').includes(marker), false);
  }
});

test('可能已发出的结果未知时保留原编号，不采信错误编号、陌生状态或异常文字', async () => {
  for (const failure of ['throw', 'wrongId', 'invalidState', 'unknown']) {
    const evidence = evidencePath();
    const { invoke, calls } = remote(({ op }, reply) => {
      if (op !== 'ui.launch_app') return;
      if (failure === 'throw') throw Error(marker);
      if (failure === 'wrongId') reply.requestId = marker;
      if (failure === 'invalidState') reply.state = marker;
      if (failure === 'unknown') Object.assign(reply, { state: 'outcome_unknown', error: marker });
    });
    const report = await runSmoke({ scenario: 'screen', control: true, evidence }, invoke);
    assert.equal(report.verdict, 'FAILED');
    assert.equal(report.checks.control.state, 'outcome_unknown');
    assert.equal(JSON.stringify(report).includes(marker), false);
    assert.deepEqual(calls.filter(c => writeOps.includes(c.op)).map(c => c.op), ['ui.launch_app']);
    const actions = events(evidence).filter(r => r.op === 'ui.launch_app');
    assert.equal(actions[0].event, 'prepared');
    assert.equal(actions.length, failure === 'unknown' ? 2 : 1);
    assert.ok(actions.every(r => r.requestId === actions[0].requestId && r.state === 'outcome_unknown'));
    assert.equal(events(evidence).some(r => r.event === 'observed'), false);
  }
});

test('子进程在模拟启动设置时直接退出，最后一条仍可查到原编号且结果未知', () => {
  const evidence = evidencePath();
  const script = `
    import { runSmoke } from './tools/remote/phone-device-smoke.mjs';
    import { remote } from './tools/remote/phone-device-smoke-fixtures.mjs';
    const { invoke } = remote(({ op }) => {
      if (op === 'ui.launch_app') process.exit(74);
    });
    await runSmoke({ scenario: 'screen', control: true, evidence: process.env.TEST_EVIDENCE }, invoke);
  `;
  const result = spawnSync(process.execPath, ['--input-type=module', '--eval', script], {
    env: { ...process.env, TEST_EVIDENCE: evidence }, encoding: 'utf8', timeout: 4000,
  });
  assert.ifError(result.error);
  assert.equal(result.status, 74);
  assert.equal(result.stdout + result.stderr, '');
  const rows = events(evidence);
  const last = rows.at(-1);
  assert.equal(last.event, 'prepared');
  assert.equal(last.op, 'ui.launch_app');
  assert.match(last.requestId, /^[a-f0-9-]{36}$/);
  assert.equal(last.state, 'outcome_unknown');
  assert.equal(rows.filter(row => writeOps.includes(row.op)).length, 1);
  assert.equal(rows.some(row => row.event === 'summary'), false);
});
