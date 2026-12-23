import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { randomBytes, randomUUID } from 'node:crypto';
import { mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { createServer, ServerResponse } from 'node:http';
import { join } from 'node:path';
import { test } from 'node:test';
import { runPhone } from '../../integrations/skills/oai-phone-control/scripts/phone.mjs';
import { bind, challenge, chunks, claim, finish, fixture, sign, start } from './phone-skill-fixtures.mjs';
import './phone-skill-image-io-tests.mjs';
import './phone-status-batch-tests.mjs';

const script = 'integrations/skills/oai-phone-control/scripts/phone.mjs';

function invoke(args, input) {
  const result = spawnSync(process.execPath, [script, ...args], { input, encoding: 'utf8', timeout: 4000 });
  assert.equal(result.stderr, '');
  return { code: result.status, ...JSON.parse(result.stdout) };
}

test('命令行仅合并旧端口，保留已有选项并拒绝无效或超限列表', () => {
  const args = ['ports', '-'];
  assert.deepEqual(invoke(args, '[]'), { code: 0, ports: [41783] });
  assert.equal(invoke(args, 'null').error, 'INVALID_PORTS');
  assert.deepEqual(invoke(args, '[5173,3000]'), { code: 0, ports: [5173, 3000, 41783] });
  assert.deepEqual(invoke(args, '[41783,3000]'), { code: 0, ports: [41783, 3000] });
  assert.equal(invoke(args, '[80]').error, 'INVALID_PORTS');
  assert.equal(invoke(args, JSON.stringify(Array.from({ length: 16 }, (_, i) => 3000 + i))).error, 'PORT_LIST_FULL');
});

test('未绑定时禁止敏感操作，拒绝未知动作、无目标取消以及命令行参数中的正文', async () => {
  const runtime = fixture();
  await assert.rejects(runPhone({ op: 'sms.send', args: {} }, runtime), /PHONE_STATUS_REQUIRED/);
  assert.equal(invoke(['run.shell']).error, 'INVALID_OPERATION');
  assert.equal(invoke(['request.cancel', '-'], '{}').error, 'INVALID_TARGET');
  assert.equal(invoke(['phone.status', '--rebind']).error, 'REBIND_NEEDS_TARGET');
  assert.deepEqual(invoke(['sms.send', '{"text":"测试"}']), {
    code: 1, state: 'not_dispatched', error: 'USE_STDIN',
  });
  assert.equal(invoke(['sms.send', '-'], '{"text":"测试').error, 'INVALID_INPUT_OR_RESPONSE');
});

test('首次状态绑定后复核身份和双向签名，拒绝旧挑战、跨手机领取和错误回执', async () => {
  const runtime = fixture();
  const old = await bind(runtime);
  if (process.platform !== 'win32') {
    assert.equal(statSync(runtime.directory).mode & 0o777, 0o700);
    const files = readdirSync(runtime.directory);
    assert.equal(files.length, 1);
    assert.equal(statSync(join(runtime.directory, files[0])).mode & 0o777, 0o600);
  }
  const session = await start(runtime, 'ui.dump_tree');
  const other = { deviceId: randomUUID(), nonce: randomUUID() };
  assert.equal((await session.post('claim', other)).status, 204);
  assert.equal((await session.post('claim', other, { Origin: 'https://example.invalid' })).status, 403);
  const client = await challenge(session, runtime.deviceId, old.key);
  assert.equal((await session.post('claim', old.input)).status, 403);
  assert.equal((await session.post('claim', { ...client.input, proof: '0'.repeat(64) })).status, 403);
  const job = await claim(session, client);
  assert.equal(job.op, 'ui.dump_tree');
  assert.equal((await session.post('claim', client.input)).status, 204);
  const receipt = { requestId: job.requestId, state: 'completed', result: { snapshotId: 'a' } };
  const [valid] = chunks(receipt, client.key);
  assert.equal((await session.post('result', { ...valid, requestId: randomUUID() })).status, 403);
  assert.equal((await session.post('result', { ...valid, chunk: 'e30=' })).status, 403);
  assert.deepEqual(await finish(session, receipt, client.key), { ...receipt, deviceId: runtime.deviceId });
});

test('大于一兆的截图跨片回传，拒绝乱序、容许确认丢失重传，输出私有 PNG 路径', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const session = await start(runtime, 'ui.capture_som', { annotate: false });
  const job = await claim(session, await challenge(session, runtime.deviceId, key));
  assert.deepEqual(job.args, { annotate: false });
  const png = Buffer.concat([Buffer.from('89504e470d0a1a0a', 'hex'), Buffer.alloc(1024 * 1024)]);
  const receipt = {
    requestId: job.requestId, state: 'completed', result: { snapshotId: 'b' }, imageBase64: png.toString('base64'),
  };
  const parts = chunks(receipt, key);
  assert.equal((await session.post('result', parts[1])).status, 409);
  assert.equal((await session.post('result', parts[0])).status, 200);
  const result = await finish(session, receipt, key);
  assert.equal(result.result.snapshotId, 'b');
  assert.equal(result.imageBase64, undefined);
  assert.deepEqual(readFileSync(result.imagePath), png);
  if (process.platform !== 'win32') assert.equal(statSync(result.imagePath).mode & 0o777, 0o600);
});

test('短信等待确认后通过原标识查询或精确取消，不将未知结果当成功', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const args = { recipient: '10000', text: '测试' };
  const send = await start(runtime, 'sms.send', args);
  const job = await claim(send, await challenge(send, runtime.deviceId, key));
  assert.deepEqual(job.args, args);
  const pending = await finish(send, { requestId: job.requestId, state: 'awaiting_confirmation' }, key);
  assert.equal(pending.state, 'awaiting_confirmation');
  for (const op of ['request.status', 'request.cancel']) {
    const targetRequestId = job.requestId;
    const next = await start(runtime, op, { targetRequestId });
    const query = await claim(next, await challenge(next, runtime.deviceId, key));
    assert.equal(query.op, op);
    assert.notEqual(query.requestId, targetRequestId);
    const receipt = { requestId: query.requestId, targetRequestId, state: 'outcome_unknown' };
    assert.deepEqual(await finish(next, receipt, key), { ...receipt, deviceId: runtime.deviceId });
  }
});

test('未领取超时、派发后超时和端口占用均退出，已派发返回原标识', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const idle = await start(runtime, 'phone.status', {}, 100);
  assert.equal((await idle.result).state, 'not_dispatched');
  const session = await start(runtime, 'phone.status', {}, 350);
  const job = await claim(session, await challenge(session, runtime.deviceId, key));
  const other = await runPhone({ op: 'phone.status', args: {}, timeoutMs: 500 }, { ...runtime, port: session.port });
  assert.equal(other.error, 'PORT_BUSY');
  const late = await session.result;
  assert.equal(late.state, 'outcome_unknown');
  assert.equal(late.requestId, job.requestId);
  const next = createServer();
  await new Promise(resolve => next.listen(session.port, '127.0.0.1', resolve));
  next.close();
});

test('多机状态通过同一监听分别验证手机和回执，不能交叉提交结果', async () => {
  const runtime = fixture();
  const first = runtime.deviceId;
  const second = randomUUID();
  const keys = [(await bind(runtime)).key, (await bind({ ...runtime, deviceId: second })).key];
  const session = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status', {}, 800);
  const devices = [first, second];
  const jobs = await Promise.all(devices.map(async (deviceId, index) =>
    claim(session, await challenge(session, deviceId, keys[index]))));
  assert.notEqual(jobs[0].requestId, jobs[1].requestId);
  for (const job of jobs) {
    assert.equal(job.op, 'phone.status');
    assert.deepEqual(job.args, {});
  }
  const receipts = jobs.map((job, index) => ({
    requestId: job.requestId, state: 'completed', result: { locked: index === 0 },
  }));
  assert.equal((await session.post('result', chunks(receipts[0], keys[1])[0])).status, 403);
  for (const index of [1, 0]) {
    assert.equal((await session.post('result', chunks(receipts[index], keys[index])[0])).status, 200);
  }
  const result = await session.result;
  assert.equal(result.state, 'completed');
  assert.equal(result.scope, 'bindings_and_phone_probes');
  assert.deepEqual(new Map(result.devices.map(row => [row.deviceId, [row.requestId, row.binding, row.result?.locked]])),
    new Map(devices.map((id, index) => [id, [jobs[index].requestId, 'verified', index === 0]])));
});

test('多机状态合并主机目录，区分已绑定未回应、待确认和未经授权，绑定文件原样保留', async () => {
  const runtime = fixture();
  const ready = runtime.deviceId, silent = randomUUID(), pending = randomUUID(), unbound = randomUUID();
  const { key } = await bind(runtime);
  await bind({ ...runtime, deviceId: silent });
  const pendingKey = randomBytes(32);
  writeFileSync(join(runtime.directory, 'pending.json'),
    JSON.stringify({ deviceId: pending, bindingKey: pendingKey.toString('base64') }), { mode: 0o600 });
  const readFiles = () => readdirSync(runtime.directory).map(name => [name, readFileSync(join(runtime.directory, name))]);
  const before = readFiles();
  const connectedClients = [ready, silent, pending, unbound].map((deviceId, index) => ({
    deviceId, name: `手机${index + 1}`, platform: 'android', mode: 'LAN',
  }));
  const session = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status', { connectedClients }, 800);
  const job = await claim(session, await challenge(session, ready, key));
  const receipt = { requestId: job.requestId, state: 'completed', result: { locked: true } };
  assert.equal((await session.post('result', chunks(receipt, key)[0])).status, 200);
  const nonce = randomUUID();
  const hello = await session.post('claim', { deviceId: pending, nonce, discovery: true });
  assert.deepEqual(hello.body, { discovery: true, challenge: hello.body.challenge });
  const { challenge: id } = hello.body, deviceName = '待确认手机';
  const proof = sign(pendingKey, `discovery:${pending}:${nonce}:${id}:${deviceName}`);
  const identified = await session.post('claim', { deviceId: pending, nonce, discovery: true, challenge: id, deviceName, proof });
  assert.equal(identified.status, 204);
  const result = await session.result;
  assert.equal(result.scope, 'host_bindings_and_phone_probes');
  assert.deepEqual(result.devices.map(row => [row.deviceId, row.connected, row.responded, row.binding, row.error]), [
    [ready, true, true, 'verified', undefined], [silent, true, false, 'saved', 'PHONE_TIMEOUT'],
    [pending, true, true, 'pending', 'PHONE_STATUS_REQUIRED'], [unbound, true, false, 'unbound', 'PHONE_STATUS_REQUIRED'],
  ]);
  assert.equal(result.devices.find(row => row.deviceId === pending).requestId, undefined);
  assert.deepEqual(readFiles(), before);
});

test('一份绑定损坏或主机目录不可用时，多机状态仍返回健康手机的签名回执', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const damaged = join(runtime.directory, 'device-' + 'a'.repeat(64) + '.json');
  writeFileSync(damaged, '{', { mode: 0o600 });
  const session = await start({ ...runtime, all: true, deviceId: undefined,
    hostControl: async () => { throw Error('私有配置'); } }, 'phone.status', {}, 800);
  const job = await claim(session, await challenge(session, runtime.deviceId, key));
  const result = await finish(session, { requestId: job.requestId, state: 'completed', result: { locked: false } }, key);
  assert.equal(result.scope, 'bindings_and_phone_probes');
  assert.equal(result.hostError, 'HOST_STATUS_UNAVAILABLE');
  assert.equal(result.bindingError, 'INVALID_BINDING');
  assert.deepEqual(result.devices, [{ deviceId: runtime.deviceId, requestId: job.requestId, state: 'completed',
    responded: true, binding: 'verified', result: { locked: false } }]);
  assert.equal(readFileSync(damaged, 'utf8'), '{');
});

test('持久回执只剩完成状态时标明原结果不可用，目标不匹配则不采信', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  for (const matches of [true, false]) {
    const args = { targetRequestId: randomUUID() };
    const session = await start(runtime, 'request.status', args);
    const job = await claim(session, await challenge(session, runtime.deviceId, key));
    const targetRequestId = matches ? args.targetRequestId : randomUUID();
    const receipt = { requestId: job.requestId, state: 'completed', targetRequestId };
    if (matches) {
      const current = await finish(session, receipt, key);
      assert.equal(current.resultAvailable, false);
      assert.equal(current.targetRequestId, args.targetRequestId);
    } else {
      const [chunk] = chunks(receipt, key);
      assert.deepEqual(await session.post('result', chunk), { status: 400, body: {} });
      assert.equal((await session.result).error, 'TARGET_MISMATCH');
    }
  }
});

async function interruptedStatus(runtime) {
  const session = await start(runtime, 'phone.status', {}, 350);
  const candidate = await challenge(session, runtime.deviceId);
  const job = await claim(session, candidate);
  assert.equal(job.op, 'phone.status');
  const late = await session.result;
  assert.equal(late.state, 'outcome_unknown');
  return candidate;
}

async function signedStatus(runtime, key) {
  const session = await start(runtime, 'phone.status');
  const client = await challenge(session, runtime.deviceId, key);
  const job = await claim(session, client);
  const receipt = { requestId: job.requestId, state: 'completed', result: { locked: false } };
  assert.equal((await finish(session, receipt, client.key)).state, 'completed');
  return client;
}

test('两台手机使用各自的绑定，无需换绑即可往返切换', async () => {
  const first = fixture();
  const second = { ...first, deviceId: randomUUID() };
  const original = await bind(first);
  const other = await bind(second);
  assert.notDeepEqual(original.key, other.key);
  await signedStatus(first, original.key);
  await signedStatus(second, other.key);
});

test('同一电脑已绑定多台手机时，省略目标不会派发任务', async () => {
  const first = fixture();
  const second = { ...first, deviceId: randomUUID() };
  await bind(first);
  await bind(second);
  let listening = false;
  const result = await runPhone({ op: 'sms.send', args: {}, timeoutMs: 200 },
    { ...first, deviceId: undefined, onReady: () => { listening = true; } });
  assert.equal(listening, false);
  assert.equal(result.state, 'not_dispatched');
  assert.equal(result.error, 'DEVICE_SELECTION_REQUIRED');
  assert.deepEqual(new Set(result.devices.map(row => row.deviceId)), new Set([first.deviceId, second.deviceId]));
});

test('默认目标发出挑战后新增绑定，旧快照不能继续派发', async () => {
  const first = fixture();
  const original = await bind(first);
  const waiting = await start({ ...first, deviceId: undefined }, 'ui.dump_tree');
  const candidate = await challenge(waiting, first.deviceId, original.key);
  // 测试用独立临时端口模拟另一个进程在选机快照之后完成绑定。
  await bind({ ...first, deviceId: randomUUID() });
  await assert.rejects(waiting.post('claim', candidate.input), /fetch failed/);
  const result = await waiting.result;
  assert.equal(result.state, 'not_dispatched');
  assert.equal(result.error, 'DEVICE_SELECTION_REQUIRED');
});

test('兼容旧有效绑定和待确认绑定，恢复一个目标后其他目标仍可使用原密钥', async () => {
  const first = fixture();
  const second = { ...first, deviceId: randomUUID() };
  const original = randomBytes(32);
  const pending = randomBytes(32);
  mkdirSync(first.directory, { mode: 0o700 });
  for (const [name, deviceId, key] of [['binding.json', first.deviceId, original], ['pending.json', second.deviceId, pending]]) {
    writeFileSync(join(first.directory, name), JSON.stringify({ deviceId, bindingKey: key.toString('base64') }), { mode: 0o600 });
  }
  await signedStatus(first, original);
  await assert.rejects(runPhone({ op: 'sms.send', args: {} }, second), /PHONE_STATUS_REQUIRED/);
  await signedStatus(second, pending);
  await signedStatus(first, original);
  await signedStatus(second, pending);
});

test('另一台已绑定手机不能领取目标手机任务或伪造该任务回执', async () => {
  const first = fixture();
  const second = { ...first, deviceId: randomUUID() };
  const original = await bind(first);
  const other = await bind(second);
  const session = await start(first, 'ui.dump_tree');
  assert.equal((await session.post('claim', { deviceId: second.deviceId, nonce: randomUUID() })).status, 204);
  const client = await challenge(session, first.deviceId, original.key);
  const job = await claim(session, client);
  const receipt = { requestId: job.requestId, state: 'completed', result: { snapshotId: 'first' } };
  assert.equal((await session.post('result', chunks(receipt, other.key)[0])).status, 403);
  assert.deepEqual(await finish(session, receipt, original.key), { ...receipt, deviceId: first.deviceId });
  const next = await start(second, 'ui.dump_tree');
  const nextJob = await claim(next, await challenge(next, second.deviceId, other.key));
  assert.equal((await next.post('result', chunks(receipt, other.key)[0])).status, 403);
  const nextReceipt = { ...receipt, requestId: nextJob.requestId, result: { snapshotId: 'second' } };
  assert.deepEqual(await finish(next, nextReceipt, other.key), { ...nextReceipt, deviceId: second.deviceId });
});

test('首次领取后手机尚未保存密钥，重查状态可恢复，旧候选密钥不重发', async () => {
  const runtime = fixture();
  const candidate = await interruptedStatus(runtime);
  await assert.rejects(runPhone({ op: 'sms.send', args: {} }, runtime), /PHONE_STATUS_REQUIRED/);
  const confirmed = await signedStatus(runtime);
  assert.equal(confirmed.key.equals(candidate.key), false);
  await signedStatus(runtime, confirmed.key);
});

test('手机已保存密钥但回执丢失，电脑重启后可凭新挑战完成首次绑定', async () => {
  const runtime = fixture();
  const candidate = await interruptedStatus(runtime);
  await assert.rejects(runPhone({ op: 'ui.dump_tree', args: {} }, runtime), /PHONE_STATUS_REQUIRED/);
  await signedStatus(runtime, candidate.key);
  const session = await start(runtime, 'ui.dump_tree');
  const job = await claim(session, await challenge(session, runtime.deviceId, candidate.key));
  const receipt = { requestId: job.requestId, state: 'completed', result: { snapshotId: 'new' } };
  assert.equal((await finish(session, receipt, candidate.key)).state, 'completed');
});

test('手机丢失密钥时不派发、不透露原密钥，明确重绑且回执到达前保留旧绑定', async () => {
  const runtime = fixture();
  const original = await bind(runtime);
  const send = await start(runtime, 'sms.send', { text: '不会发送', recipient: '10000' });
  const missing = { deviceId: runtime.deviceId, nonce: randomUUID(), bindingMissing: true };
  assert.deepEqual(await send.post('claim', missing), { status: 204, body: '' });
  const denied = await send.result;
  assert.equal(denied.state, 'not_dispatched');
  assert.equal(denied.error, 'PHONE_REBIND_REQUIRED');
  const rebind = { ...runtime, rebind: true };
  const interrupted = await interruptedStatus(rebind);
  assert.equal(original.key.equals(interrupted.key), false);
  await signedStatus(runtime, original.key);
  const ordinary = await start(runtime, 'phone.status');
  const retry = await challenge(ordinary, runtime.deviceId, interrupted.key);
  assert.equal((await ordinary.post('claim', retry.input)).status, 204);
  assert.equal((await ordinary.result).error, 'PHONE_REBIND_REQUIRED');
  await signedStatus(rebind, interrupted.key);
  await signedStatus(runtime, interrupted.key);
});

test('指定手机重绑被拒绝或回执损坏时保留每台手机的有效绑定', async () => {
  const runtime = fixture();
  const old = await bind(runtime);
  const other = { ...runtime, deviceId: randomUUID() };
  const previous = await bind(other);
  const rebind = { ...other, rebind: true };
  const session = await start(rebind, 'phone.status');
  const client = await challenge(session, other.deviceId);
  const job = await claim(session, client);
  const denied = { requestId: job.requestId, state: 'denied', error: 'PHONE_CONTROL_DISABLED' };
  assert.equal((await finish(session, denied, client.key)).state, 'denied');
  await signedStatus(runtime, old.key);
  await signedStatus(other, previous.key);
  const sensitive = await start(other, 'sms.send', { recipient: '10000', text: '测试' });
  const pending = await challenge(sensitive, other.deviceId, client.key);
  assert.equal((await sensitive.post('claim', pending.input)).status, 204);
  assert.equal((await sensitive.result).error, 'PHONE_REBIND_REQUIRED');
  const broken = await start(rebind, 'phone.status');
  const retry = await challenge(broken, other.deviceId, client.key);
  const next = await claim(broken, retry);
  const [invalid] = chunks({ requestId: next.requestId, state: 'completed' }, retry.key);
  assert.deepEqual(await broken.post('result', invalid), { status: 400, body: {} });
  assert.equal((await broken.result).error, 'MISSING_RESULT');
  await signedStatus(runtime, old.key);
  await signedStatus(other, previous.key);
  await signedStatus(rebind, client.key);
  await signedStatus(runtime, old.key);
  await signedStatus(other, client.key);
});

test('手机仍有密钥且电脑无匹配记录时明确要求本机重新授权', async () => {
  const runtime = fixture();
  const session = await start(runtime, 'phone.status');
  const claim = await session.post('claim', { deviceId: runtime.deviceId, nonce: randomUUID() });
  assert.deepEqual(claim, { status: 204, body: '' });
  assert.equal((await session.result).error, 'PHONE_REAUTHORIZATION_REQUIRED');
});

test('并发领取互不覆盖挑战，先验证通过的手机只能领取一次', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const session = await start(runtime, 'ui.dump_tree');
  const first = await challenge(session, runtime.deviceId, key);
  const second = await challenge(session, runtime.deviceId, key);
  const stray = { deviceId: runtime.deviceId, nonce: randomUUID(), bindingMissing: true };
  assert.equal((await session.post('claim', stray)).status, 204);
  assert.notEqual(first.input.challenge, second.input.challenge);
  const job = await claim(session, first);
  assert.equal((await session.post('claim', second.input)).status, 204);
  const receipt = { requestId: job.requestId, state: 'completed', result: { snapshotId: 'abc' } };
  assert.equal((await finish(session, receipt, key)).state, 'completed');
});

test('等待确认与确认后的执行中都按原编号查询，不重发短信', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const targetRequestId = randomUUID();
  for (const state of ['awaiting_confirmation', 'running', 'outcome_unknown']) {
    const session = await start(runtime, 'request.status', { targetRequestId });
    const job = await claim(session, await challenge(session, runtime.deviceId, key));
    assert.equal(job.args.targetRequestId, targetRequestId);
    const receipt = { requestId: job.requestId, state, targetRequestId };
    assert.deepEqual(await finish(session, receipt, key), { ...receipt, deviceId: runtime.deviceId });
  }
});

test('签名正确但图片无效时先回 400，保留原操作编号且不写文件', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const session = await start(runtime, 'ui.capture_som');
  const { requestId } = await claim(session, await challenge(session, runtime.deviceId, key));
  const [chunk] = chunks({ requestId, state: 'completed', result: {}, imageBase64: 'e30=' }, key);
  assert.deepEqual(await session.post('result', chunk), { status: 400, body: {} });
  const result = await session.result;
  assert.equal(result.error, 'INVALID_IMAGE');
  assert.equal(result.state, 'outcome_unknown');
  assert.equal(result.requestId, requestId);
  assert.deepEqual(readdirSync(runtime.temp), ['binding']);
});

test('单片超限回 413，合法分片仍可正常提交', async () => {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const session = await start(runtime, 'ui.dump_tree');
  const { requestId } = await claim(session, await challenge(session, runtime.deviceId, key));
  const chunk = Buffer.alloc(96 * 1024 + 1).toString('base64');
  const proof = sign(key, `result:${requestId}:0:1:${chunk}`);
  const output = await session.post('result', { chunk, requestId, proof, index: 0, total: 1 });
  assert.deepEqual(output, { status: 413, body: {} });
  const receipt = { requestId, state: 'completed', result: { snapshotId: 'a' } };
  assert.equal((await finish(session, receipt, key)).state, 'completed');
});

// 在真实 HTTP 连接发出最后一条确认前暂停发送，模拟信号和超时抢先到达。
async function interruptAck(t, session, receipt, key, signal) {
  const [chunk] = chunks(receipt, key);
  let interrupted = false;
  t.mock.method(ServerResponse.prototype, 'end', function () {
    interrupted = true;
    // 只通知本轮监听器，避免误停同进程中的 Node 测试运行器。
    if (signal) process.listeners(signal).at(-1)();
    return this;
  }, { times: 1 });
  await assert.rejects(session.post('result', chunk), /fetch failed/);
  assert.equal(interrupted, true);
  const result = await session.result;
  assert.equal(result.requestId, receipt.requestId);
  assert.equal(result.error, signal ? 'INTERRUPTED' : 'PHONE_TIMEOUT');
  assert.equal(result.state, 'outcome_unknown');
  assert.equal(result.imagePath, undefined);
}

test('换绑确认送出前收到中断，原绑定仍生效，待确认密钥可继续恢复', async t => {
  const runtime = fixture();
  const old = await bind(runtime);
  const next = { ...runtime, rebind: true };
  const session = await start(next, 'phone.status');
  const client = await challenge(session, next.deviceId);
  const { requestId } = await claim(session, client);
  await interruptAck(t, session, { requestId, state: 'completed', result: {} }, client.key, 'SIGINT');
  await signedStatus(runtime, old.key);
  await signedStatus(next, client.key);
});

for (const signal of ['SIGTERM', undefined]) {
  test(`截图确认送出前${signal ?? '超时'}不会留下未交付的图片`, async t => {
    const runtime = fixture();
    const { key } = await bind(runtime);
    const session = await start(runtime, 'ui.capture_som', {}, signal ? 2500 : 350);
    const { requestId } = await claim(session, await challenge(session, runtime.deviceId, key));
    const receipt = { requestId, state: 'completed', result: {}, imageBase64: 'iVBORw0KGgo=' };
    await interruptAck(t, session, receipt, key, signal);
    assert.deepEqual(readdirSync(runtime.temp), ['binding']);
  });
}
