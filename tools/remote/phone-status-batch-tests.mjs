import assert from 'node:assert/strict';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { chmodSync, mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { runSmoke } from './phone-device-smoke.mjs';
import { bind, challenge, claim, finish, fixture, sign, start } from './phone-skill-fixtures.mjs';

test('多机状态中手机报告缺少绑定后仍可在同一轮用原绑定领取状态任务', async () => {
  const runtime = fixture();
  const { deviceId } = runtime;
  const { key } = await bind(runtime);
  const session = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status', {}, 800);
  assert.deepEqual(await session.post('claim', { deviceId, nonce: randomUUID(), discovery: true, bindingMissing: true }),
    { status: 204, body: '' });

  // 恢复原绑定后的手机仍按现行协议先声明支持发现。
  const nonce = randomUUID();
  const hello = await session.post('claim', { deviceId, nonce, discovery: true });
  assert.equal(hello.status, 200);
  const { challenge: id } = hello.body;
  assert.deepEqual(hello.body, { challenge: id });
  const proof = sign(key, `claim:${deviceId}:${nonce}:${id}`);
  const job = await claim(session, { key, input: { deviceId, nonce, challenge: id, proof } });
  const receipt = { requestId: job.requestId, state: 'completed', result: { locked: false } };
  const report = await finish(session, receipt, key);
  assert.deepEqual(report.devices, [{ ...receipt, deviceId, binding: 'verified', responded: true }]);
});

test('多机状态继续接受已发出的有效挑战，并将仅报告缺少绑定的手机视为未回应', async () => {
  const runtime = fixture();
  const silent = randomUUID();
  const { key } = await bind(runtime);
  await bind({ ...runtime, deviceId: silent });
  const session = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status', {}, 800);
  const client = await challenge(session, runtime.deviceId, key);
  for (const deviceId of [runtime.deviceId, silent]) {
    const hello = await session.post('claim', { deviceId, nonce: randomUUID(), bindingMissing: true });
    assert.deepEqual(hello, { status: 204, body: '' });
  }
  const job = await claim(session, client);
  const receipt = { requestId: job.requestId, state: 'completed', result: { locked: false } };
  const report = await finish(session, receipt, key);
  const rows = new Map(report.devices.map(row => [row.deviceId, row]));
  assert.deepEqual(rows.get(runtime.deviceId), { ...receipt, deviceId: runtime.deviceId, binding: 'verified', responded: true });
  const { requestId, binding, responded, state, error } = rows.get(silent);
  assert.match(requestId, /^[a-f0-9-]{36}$/);
  assert.deepEqual({ binding, responded, state, error },
    { binding: 'saved', responded: false, state: 'not_dispatched', error: 'PHONE_TIMEOUT' });
});

test('监听期间绑定权限变得不安全时未派发的设备保留具体错误', { skip: process.platform === 'win32' }, async () => {
  const runtime = fixture();
  const { deviceId } = runtime;
  await bind(runtime);
  const connectedClients = [{ deviceId, name: '工作手机' }];
  const batch = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status', { connectedClients }, 300);
  const file = join(runtime.directory, 'device-' + createHash('sha256').update(deviceId).digest('hex') + '.json');
  chmodSync(file, 0o644);
  try {
    const [row] = (await batch.result).devices;
    assert.equal(row.error, 'INSECURE_BINDING');
    assert.equal(row.binding, 'invalid');
    assert.equal(row.responded, false);
    assert.equal(row.state, 'not_dispatched');
    assert.ok(row.requestId);
  } finally {
    chmodSync(file, 0o600);
  }
});

test('多机状态合并主机目录后仍报告绑定文件的具体权限问题', { skip: process.platform === 'win32' }, async () => {
  const runtime = fixture();
  const { deviceId } = runtime;
  mkdirSync(runtime.directory, { mode: 0o700 });
  const key = randomBytes(32);
  writeFileSync(join(runtime.directory, 'binding.json'),
    JSON.stringify({ deviceId, bindingKey: key.toString('base64') }), { mode: 0o600 });
  const name = 'device-' + createHash('sha256').update(deviceId).digest('hex') + '.json';
  const file = join(runtime.directory, name);
  writeFileSync(file, JSON.stringify({ deviceId, active: key.toString('base64') }), { mode: 0o600 });
  chmodSync(file, 0o644);
  const connectedClients = [{ deviceId, name: '工作手机' }];
  const session = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status', { connectedClients }, 200);
  const result = await session.result;
  assert.equal(result.bindingError, 'INSECURE_BINDING');
  assert.deepEqual(result.devices, [{ deviceId, name: '工作手机', connected: true,
    binding: 'invalid', responded: false, state: 'not_dispatched', error: 'INSECURE_BINDING' }]);
});

test('多机状态与预检都报告探测到的设备绑定不可读', { skip: process.platform === 'win32' || process.getuid?.() === 0 }, async () => {
  const runtime = fixture();
  const { deviceId } = runtime;
  mkdirSync(runtime.directory, { mode: 0o700 });
  const key = randomBytes(32);
  const name = 'device-' + createHash('sha256').update(deviceId).digest('hex') + '.json';
  const file = join(runtime.directory, name);
  writeFileSync(file, JSON.stringify({ deviceId, active: key.toString('base64') }), { mode: 0o600 });
  chmodSync(file, 0o000);
  try {
    const session = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status', {}, 800);
    const nonce = randomUUID();
    const hello = await session.post('claim', { deviceId, nonce, discovery: true });
    assert.equal(hello.status, 200);
    const { challenge: id } = hello.body;
    const deviceName = '工作手机';
    const proof = sign(key, `discovery:${deviceId}:${nonce}:${id}:${deviceName}`);
    const probe = { deviceId, nonce, discovery: true, challenge: id, deviceName, proof };
    assert.equal((await session.post('claim', probe)).status, 204);
    const result = await session.result;
    assert.equal(result.bindingError, 'BINDING_UNAVAILABLE');
    assert.deepEqual(result.devices, [{ deviceId, name: '工作手机', platform: 'android',
      binding: 'invalid', responded: true, state: 'not_dispatched', error: 'BINDING_UNAVAILABLE' }]);
    const report = await runSmoke({ scenario: 'status', all: true }, async () => result);
    assert.equal(report.verdict, 'FAILED');
    assert.equal(report.devices[0].reason, 'BINDING_UNAVAILABLE');
  } finally {
    chmodSync(file, 0o600);
  }
});
