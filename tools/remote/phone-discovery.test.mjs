import assert from 'node:assert/strict';
import { createHash, createHmac, randomBytes, randomUUID } from 'node:crypto';
import { mkdirSync, mkdtempSync, readdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { runPhone } from '../../integrations/skills/oai-phone-control/scripts/phone.mjs';
import { status } from './phone-device-smoke-fixtures.mjs';
import { runSmoke } from './phone-device-smoke.mjs';
import { bind, challenge, claim, chunks, fixture as skillFixture, start } from './phone-skill-fixtures.mjs';

function fixture() {
  const temp = mkdtempSync(join(tmpdir(), 'oai-discovery-test-'));
  return { temp, directory: join(temp, 'binding'), port: 0 };
}

async function listen(runtime, args = {}, op = 'devices', timeoutMs = 500) {
  const ready = Promise.withResolvers();
  const result = runPhone({ op, args, timeoutMs }, { ...runtime, onReady: ready.resolve });
  const port = await Promise.race([ready.promise, result]);
  assert.equal(typeof port, 'number', JSON.stringify(port));
  async function post(body, path = 'claim') {
    const response = await fetch(`http://127.0.0.1:${port}/oai/${path}`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    });
    return { status: response.status, body: response.status === 204 ? null : await response.json() };
  }
  return { post, result };
}

async function identify(post, deviceId, deviceName) {
  const nonce = randomUUID();
  const probe = await post({ deviceId, nonce, bindingMissing: true, discovery: true });
  assert.equal(probe.status, 200);
  assert.deepEqual(probe.body, { discovery: true, challenge: probe.body.challenge });
  const reply = await post({ deviceId, deviceName, nonce, discovery: true, challenge: probe.body.challenge });
  assert.deepEqual(reply, { status: 204, body: null });
}

test('没有主机目录时仅列本次响应的手机，同名按设备去重，不派发也不建立绑定', async () => {
  const runtime = fixture();
  const { post, result } = await listen(runtime);
  const first = randomUUID(), second = randomUUID();
  await identify(post, first, '123');
  await identify(post, second, '123');
  await identify(post, first, '123');
  const list = await result;
  assert.equal(list.state, 'completed');
  assert.equal(list.scope, 'phone_probes');
  assert.deepEqual(list.devices, [first, second].map(deviceId => ({
    deviceId, name: '123', platform: 'android', responded: true, binding: 'unbound',
  })));
  assert.deepEqual(readdirSync(runtime.temp), []);
});

test('合并本机已授权目录，保留非安卓客户端、未响应的手机和只有探测记录的设备', async () => {
  const phone = randomUUID(), silent = randomUUID(), other = randomUUID(), extra = randomUUID();
  const connectedClients = [
    { deviceId: phone, name: '原名称', platform: 'android', mode: 'LAN' },
    { deviceId: silent, name: '备用机', platform: 'android', mode: 'Relay' },
    { deviceId: other, name: '7', platform: 'windows', mode: 'P2P', extra: '不应带出' },
  ];
  const { post, result } = await listen(fixture(), { connectedClients });
  await identify(post, phone, '本次自报名称');
  await identify(post, extra, '7');
  const list = await result;
  assert.equal(list.scope, 'host_and_phone_probes');
  assert.deepEqual(list.devices, [
    { ...connectedClients[0], reportedName: '本次自报名称', connected: true, responded: true, binding: 'unbound' },
    { ...connectedClients[1], connected: true, responded: false, binding: 'unbound' },
    { deviceId: other, name: '7', platform: 'windows', mode: 'P2P', connected: true, responded: false, binding: 'unbound' },
    { deviceId: extra, name: '7', platform: 'android', responded: true, binding: 'unbound' },
  ]);
});

function oldBinding(runtime, deviceId, pending = false) {
  mkdirSync(runtime.directory, { mode: 0o700, recursive: true });
  const key = randomBytes(32);
  const data = JSON.stringify({ deviceId, bindingKey: key.toString('base64') });
  writeFileSync(join(runtime.directory, pending ? 'pending.json' : 'binding.json'), data, { mode: 0o600 });
  return key;
}

async function signedProbe(post, deviceId, key, deviceName = '工作手机') {
  const nonce = randomUUID();
  const reply = await post({ deviceId, nonce, discovery: true });
  assert.equal(reply.status, 200);
  const { challenge } = reply.body;
  const proof = createHmac('sha256', key)
    .update(`discovery:${deviceId}:${nonce}:${challenge}:${deviceName}`).digest('hex');
  return { deviceId, deviceName, nonce, discovery: true, challenge, proof };
}

test('只有持有原绑定的手机能确认身份，拒绝改名、错机、重复挑战和伪造结果', async () => {
  const runtime = fixture(), deviceId = randomUUID();
  const key = oldBinding(runtime, deviceId);
  const { post, result } = await listen(runtime);
  const invalid = await signedProbe(post, deviceId, key);
  assert.equal((await post({ ...invalid, deviceName: '被改过' })).status, 403);
  const valid = await signedProbe(post, deviceId, key);
  assert.equal((await post({ ...valid, deviceId: randomUUID() })).status, 403);
  assert.equal((await post(valid)).status, 204);
  assert.equal((await post(valid)).status, 403);
  assert.equal((await post(valid, 'result')).status, 403);
  const list = await result;
  assert.deepEqual(list.devices, [
    { deviceId, name: '工作手机', platform: 'android', responded: true, binding: 'verified' },
  ]);
  assert.deepEqual(readdirSync(runtime.directory), ['binding.json']);
});

test('待确认密钥已核验的设备名在重复发现中保留', async () => {
  const runtime = fixture(), deviceId = randomUUID();
  const key = oldBinding(runtime, deviceId, true);
  const { post, result } = await listen(runtime);
  await identify(post, deviceId, '先到的未签名名称');
  assert.equal((await post(await signedProbe(post, deviceId, key))).status, 204);
  await identify(post, deviceId, '后到的未签名名称');
  assert.deepEqual(await post({ deviceId, nonce: randomUUID(), bindingMissing: true }), { status: 204, body: null });
  const list = await result;
  assert.deepEqual(list.devices, [
    { deviceId, name: '工作手机', platform: 'android', responded: true, binding: 'pending' },
  ]);
  assert.equal(JSON.stringify(list).includes(key.toString('base64')), false);
  assert.deepEqual(readdirSync(runtime.directory), ['pending.json']);
});

test('同一绑定的旧版验证晚到时保留已核验的手机名称', async () => {
  const runtime = fixture(), deviceId = randomUUID();
  const key = oldBinding(runtime, deviceId);
  const { post, result } = await listen(runtime);
  assert.equal((await post(await signedProbe(post, deviceId, key))).status, 204);
  const nonce = randomUUID();
  const { body: { challenge } } = await post({ deviceId, nonce });
  const proof = createHmac('sha256', key).update(`claim:${deviceId}:${nonce}:${challenge}`).digest('hex');
  assert.equal((await post({ deviceId, nonce, challenge, proof })).status, 204);
  const { devices } = await result;
  assert.deepEqual(devices.map(row => [row.name, row.binding]), [['工作手机', 'verified']]);
});

test('省略目标的多机请求只返回本地候选，不派发任务也不把旧记录当成在线设备', async () => {
  const runtime = fixture(), first = randomUUID(), second = randomUUID();
  oldBinding(runtime, first);
  oldBinding(runtime, second, true);
  const result = await runPhone({ op: 'sms.send', args: {}, timeoutMs: 100 }, runtime);
  assert.deepEqual(result, {
    state: 'not_dispatched', error: 'DEVICE_SELECTION_REQUIRED', scope: 'bindings',
    devices: [{ deviceId: first, binding: 'saved' }, { deviceId: second, binding: 'pending' }],
  });
});

test('首次无目标查询时先收齐多台候选，不让最先到达的手机自动绑定', async () => {
  const runtime = fixture(), first = randomUUID(), second = randomUUID();
  const { post, result } = await listen(runtime, {}, 'phone.status');
  await identify(post, first, 'A');
  await identify(post, second, 'B');
  const outcome = await result;
  assert.equal(outcome.error, 'DEVICE_SELECTION_REQUIRED');
  assert.equal(outcome.scope, 'phone_probes');
  assert.deepEqual(outcome.devices.map(row => row.deviceId), [first, second]);
  assert.deepEqual(readdirSync(runtime.temp), []);
});

test('旧手机发现不需要升级或写入密钥，有绑定时仍须通过旧挑战且不返回任务', async () => {
  const runtime = fixture(), deviceId = randomUUID(), other = randomUUID();
  const key = oldBinding(runtime, deviceId);
  const { post, result } = await listen(runtime);
  const nonce = randomUUID();
  const { body, status } = await post({ deviceId, nonce });
  assert.equal(status, 200);
  assert.deepEqual(body, { challenge: body.challenge });
  const proof = createHmac('sha256', key).update(`claim:${deviceId}:${nonce}:${body.challenge}`).digest('hex');
  assert.equal((await post({ deviceId, nonce, challenge: body.challenge, proof })).status, 204);
  assert.equal((await post({ deviceId: other, nonce: randomUUID(), bindingMissing: true })).status, 204);
  const rows = (await result).devices;
  assert.deepEqual(rows.map(row => [row.deviceId, row.binding, row.responded]), [
    [deviceId, 'verified', true], [other, 'unbound', true],
  ]);
  assert.deepEqual(readdirSync(runtime.directory), ['binding.json']);
});

function oldProbe(post, deviceId) {
  return post({ deviceId, nonce: randomUUID(), bindingMissing: true });
}

test('未核验候选达限后仍接受重复发现、目录内响应和已签名手机', async () => {
  const runtime = fixture(), signedId = randomUUID();
  const key = oldBinding(runtime, signedId);
  const connectedClients = Array.from({ length: 129 }, (_, i) => ({ deviceId: randomUUID(), name: String(i) }));
  const deviceIds = Array.from({ length: 128 }, () => randomUUID());
  const hostControl = async () => ({ host: { connectedClients } });
  const { post, result } = await listen({ ...runtime, hostControl }, {}, 'devices', 2000);
  for (const deviceId of deviceIds) {
    assert.deepEqual(await oldProbe(post, deviceId), { status: 204, body: null });
  }
  const extraId = randomUUID();
  assert.deepEqual(await oldProbe(post, extraId), { status: 429, body: {} });
  const nonce = randomUUID();
  const probe = await post({ deviceId: extraId, nonce, discovery: true });
  assert.equal(probe.status, 200);
  assert.deepEqual(await post({ deviceId: extraId, deviceName: '额外候选', nonce, discovery: true,
    challenge: probe.body.challenge }), { status: 429, body: {} });
  await identify(post, deviceIds[0], '已发现设备');
  assert.equal((await oldProbe(post, deviceIds[0])).status, 204);
  assert.equal((await oldProbe(post, connectedClients[0].deviceId)).status, 204);
  assert.equal((await post(await signedProbe(post, signedId, key))).status, 204);
  const list = await result;
  assert.equal(list.scope, 'host_and_phone_probes');
  assert.equal(list.truncated, true);
  assert.deepEqual(list.devices.map(row => row.deviceId), [
    ...connectedClients.map(row => row.deviceId), ...deviceIds, signedId,
  ]);
  assert.equal(list.devices[0].responded, true);
  assert.equal(list.devices.at(-1).binding, 'verified');
});

test('在途挑战已满而拒收其他手机时不能把唯一已响应的手机当作唯一目标', async () => {
  const runtime = fixture(), first = randomUUID();
  const { post, result } = await listen(runtime, {}, 'phone.status', 3000);
  await identify(post, first, '已响应的手机');
  const hello = () => post({ deviceId: randomUUID(), nonce: randomUUID(), discovery: true });
  for (let i = 0; i < 128; i++) assert.equal((await hello()).status, 200);
  assert.equal((await hello()).status, 429);
  const list = await result;
  assert.equal(list.error, 'DEVICE_SELECTION_REQUIRED');
  assert.equal(list.truncated, true);
  assert.deepEqual(list.devices.map(row => row.deviceId), [first]);
  assert.deepEqual(readdirSync(runtime.temp), []);
});

test('首次无目标状态查询在候选截断时明确提示并等待选机', async () => {
  const runtime = fixture();
  const deviceIds = Array.from({ length: 128 }, () => randomUUID());
  const { post, result } = await listen(runtime, {}, 'phone.status', 3000);
  for (const deviceId of deviceIds) {
    assert.equal((await oldProbe(post, deviceId)).status, 204);
  }
  assert.equal((await oldProbe(post, randomUUID())).status, 429);
  const list = await result;
  assert.equal(list.state, 'not_dispatched');
  assert.equal(list.error, 'DEVICE_SELECTION_REQUIRED');
  assert.equal(list.scope, 'phone_probes');
  assert.equal(list.truncated, true);
  assert.deepEqual(list.devices.map(row => row.deviceId), deviceIds);
  assert.deepEqual(readdirSync(runtime.temp), []);
});

test('只读真机验收只允许指定已确认的绑定，不能因为有其他手机就绑定新设备', async () => {
  const runtime = { ...fixture(), boundOnly: true };
  oldBinding(runtime, randomUUID());
  const deviceId = randomUUID();
  oldBinding(runtime, deviceId, true);
  const command = { op: 'phone.status', args: {}, timeoutMs: 50 };
  await assert.rejects(runPhone({ ...command, deviceId }, runtime), /PHONE_STATUS_REQUIRED/);
  await assert.rejects(runPhone({ ...command, deviceId: randomUUID() }, runtime), /PHONE_STATUS_REQUIRED/);
});

test('另一台手机的独立记录损坏时仍可操作明确指定的旧绑定，省略目标时拒绝猜测', async () => {
  const runtime = fixture(), deviceId = randomUUID();
  oldBinding(runtime, deviceId);
  writeFileSync(join(runtime.directory, 'device-' + 'a'.repeat(64) + '.json'), '{', { mode: 0o600 });
  const command = { op: 'phone.status', args: {}, timeoutMs: 150 };
  await assert.rejects(runPhone(command, runtime), /INVALID_BINDING/);
  const reply = await runPhone({ ...command, deviceId }, runtime);
  assert.equal(reply.error, 'PHONE_TIMEOUT');
  assert.equal(reply.deviceId, deviceId);
});

test('个别绑定损坏时仍可列出其他手机，异常设备不视作未绑定或认证成功', async () => {
  const runtime = fixture(), healthy = randomUUID(), broken = randomUUID();
  const key = oldBinding(runtime, healthy);
  const name = 'device-' + createHash('sha256').update(broken).digest('hex') + '.json';
  writeFileSync(join(runtime.directory, name), '{', { mode: 0o600 });
  const connectedClients = [{ deviceId: broken, name: '原设备' }];
  const { post, result } = await listen(runtime, { connectedClients });
  await identify(post, broken, '旧手机');
  assert.equal((await post(await signedProbe(post, healthy, key))).status, 204);
  const rows = (await result).devices;
  assert.deepEqual(rows.map(row => [row.deviceId, row.binding]), [[broken, 'invalid'], [healthy, 'verified']]);
  await assert.rejects(runPhone({ op: 'phone.status', args: {}, deviceId: broken, timeoutMs: 100 }, runtime),
    /INVALID_BINDING/);
});

test('旧待确认记录能确定属于另一设备时，损坏的密钥不会阻断原有手机', async () => {
  const runtime = fixture(), deviceId = randomUUID(), other = randomUUID();
  const key = oldBinding(runtime, deviceId);
  const data = JSON.stringify({ deviceId: other, bindingKey: '不完整' });
  writeFileSync(join(runtime.directory, 'pending.json'), data, { mode: 0o600 });
  const { post, result } = await listen(runtime, { connectedClients: [{ deviceId: other, name: 'B' }] });
  assert.equal((await post(await signedProbe(post, deviceId, key))).status, 204);
  const rows = (await result).devices;
  assert.deepEqual(rows.map(row => row.binding), ['invalid', 'verified']);
});

test('有已授权的本机控制接口时读取原版状态，只返回客户端字段，不带出账户或主机设置', async () => {
  const deviceId = randomUUID();
  const client = { deviceId, name: '电脑', platform: 'windows', mode: 'TURN' };
  const hostControl = async (method, payload) => {
    assert.equal(method, 'status');
    assert.deepEqual(payload, {});
    return { host: { account: '隐藏账号', connectedClients: [client] }, settings: '隐藏配置' };
  };
  const { result } = await listen({ ...fixture(), hostControl });
  assert.deepEqual(await result, {
    state: 'completed', scope: 'host_and_phone_probes',
    devices: [{ ...client, connected: true, responded: false, binding: 'unbound' }],
  });
});

test('原版主机允许名称中间换行和制表，保留客户端并使名称单行展示', async () => {
  const connectedClients = [{ deviceId: randomUUID(), name: 'A\nB\tC' }, { deviceId: randomUUID(), name: '8' }];
  const { result } = await listen(fixture(), { connectedClients });
  const rows = (await result).devices;
  assert.deepEqual(rows.map(row => row.name), ['A B C', '8']);
  assert.deepEqual(rows.map(row => row.deviceId), connectedClients.map(row => row.deviceId));
});

test('手机名按原文验签后将 Unicode 行和段分隔符转为空格', async () => {
  const runtime = fixture(), deviceId = randomUUID(), unbound = randomUUID();
  const key = oldBinding(runtime, deviceId);
  const connectedClients = [{ deviceId, name: '目录\u2028名称\u2029A' }];
  const { post, result } = await listen(runtime, { connectedClients });
  const deviceName = '工作\u2028手机\u2029A';
  const signed = await signedProbe(post, deviceId, key, deviceName);
  assert.equal((await post({ ...signed, deviceName: '工作 手机 A' })).status, 403);
  assert.equal((await post(await signedProbe(post, deviceId, key, deviceName))).status, 204);
  await identify(post, unbound, '访客\u2028手机\u2029B');
  assert.deepEqual((await result).devices, [
    { deviceId, name: '工作 手机 A', registeredName: '目录 名称 A', platform: 'android',
      connected: true, responded: true, binding: 'verified' },
    { deviceId: unbound, name: '访客 手机 B', platform: 'android', responded: true, binding: 'unbound' },
  ]);
});

test('主机目录拒绝访问时仍然列出已响应手机，不能带出错误原文', async () => {
  const hostControl = async () => { throw Error('隐私信息'); };
  const { post, result } = await listen({ ...fixture(), hostControl });
  const id = randomUUID();
  await identify(post, id, '测试');
  const list = await result;
  assert.equal(list.scope, 'phone_probes');
  assert.equal(list.hostError, 'HOST_STATUS_UNAVAILABLE');
  assert.equal(list.devices[0].deviceId, id);
  assert.equal(JSON.stringify(list).includes('隐私信息'), false);
});

test('发现不能接受单机参数或伪造的主机字段，不能把设备名和状态当成控制指令', async () => {
  const deviceId = randomUUID();
  const command = { op: 'devices', args: {}, timeoutMs: 50 };
  await assert.rejects(runPhone({ ...command, deviceId }, fixture()), /INVALID_OPERATION/);
  for (const platform of [['android'], '非平台值']) {
    const args = { connectedClients: [{ deviceId, name: 'A', platform }] };
    await assert.rejects(runPhone({ ...command, args }, fixture()), /INVALID_CLIENT_LIST/);
  }
  const client = { deviceId, name: 'phone.status', responded: true, binding: 'verified' };
  const { result } = await listen(fixture(), { connectedClients: [client] });
  assert.deepEqual((await result).devices, [
    { deviceId, name: 'phone.status', connected: true, responded: false, binding: 'unbound' },
  ]);
});

test('单机首次状态查询在自定短时限内先发现再绑定，两个阶段共用总时限', async () => {
  const runtime = fixture(), deviceId = randomUUID();
  const ready = Promise.withResolvers(), selected = Promise.withResolvers();
  let first = true;
  const onReady = port => {
    if (first) ready.resolve(port);
    else selected.resolve(port);
    first = false;
  };
  const result = runPhone({ op: 'phone.status', args: {}, timeoutMs: 1800 }, { ...runtime, onReady });
  const port = await ready.promise;
  const post = async (port, body) => fetch(`http://127.0.0.1:${port}/oai/claim`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  });
  const hello = { deviceId, nonce: randomUUID(), bindingMissing: true };
  assert.equal((await post(port, hello)).status, 204);
  const targetPort = await Promise.race([selected.promise, result]);
  assert.equal(typeof targetPort, 'number');
  const wrong = await post(targetPort, { ...hello, deviceId: randomUUID() });
  assert.equal(wrong.status, 204);
  const challenge = await (await post(targetPort, hello)).json();
  assert.ok(challenge.bindingKey);
  const timeout = await result;
  assert.equal(timeout.state, 'not_dispatched');
  assert.equal(timeout.error, 'PHONE_TIMEOUT');
  assert.equal(timeout.deviceId, deviceId);
});

test('默认发现窗口四秒且可以明确选择二十五秒长扫描', async t => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'] });
  for (const [timeoutMs, expectedMs] of [[undefined, 4000], [25000, 25000]]) {
    const ready = Promise.withResolvers();
    const result = runPhone({ op: 'devices', args: {}, timeoutMs }, { ...fixture(), onReady: ready.resolve });
    await ready.promise;
    let completed = false;
    result.then(() => { completed = true; });
    t.mock.timers.tick(expectedMs - 1);
    await Promise.resolve();
    assert.equal(completed, false);
    t.mock.timers.tick(1);
    assert.deepEqual(await result, { state: 'completed', scope: 'phone_probes', devices: [] });
  }
});

test('多机状态中断时保留已确认回执和已派发但结果未知的手机编号', async () => {
  const runtime = skillFixture(), first = runtime.deviceId, second = randomUUID();
  const firstKey = (await bind(runtime)).key;
  const secondKey = (await bind({ ...runtime, deviceId: second })).key;
  const session = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status');
  const firstJob = await claim(session, await challenge(session, first, firstKey));
  const secondJob = await claim(session, await challenge(session, second, secondKey));
  const receipt = { requestId: firstJob.requestId, state: 'completed', result: { locked: true } };
  assert.equal((await session.post('result', chunks(receipt, firstKey)[0])).status, 200);
  process.emit('SIGTERM');
  const report = await session.result;
  assert.equal(report.state, 'failed');
  assert.equal(report.error, 'INTERRUPTED');
  const rows = new Map(report.devices.map(row => [row.deviceId, row]));
  assert.equal(rows.get(first).state, 'completed');
  assert.equal(rows.get(first).requestId, firstJob.requestId);
  assert.equal(rows.get(second).state, 'outcome_unknown');
  assert.equal(rows.get(second).requestId, secondJob.requestId);
});

test('多机状态只记录本轮匹配挑战的未核验拒绝，后来有效的证明仍然可以领取任务', async () => {
  const runtime = skillFixture();
  const devices = [runtime.deviceId, ...Array.from({ length: 4 }, () => randomUUID())];
  const keys = [];
  for (const deviceId of devices) keys.push((await bind({ ...runtime, deviceId })).key);
  const session = await start({ ...runtime, all: true, deviceId: undefined }, 'phone.status', {}, 1200);
  const rejected = await challenge(session, devices[0], keys[0]);
  const unmatched = await challenge(session, devices[2], keys[2]);
  const recovering = await challenge(session, devices[3], keys[3]);
  const proof = '0'.repeat(64);
  for (const input of [
    { ...rejected.input, proof }, { ...recovering.input, proof },
    { ...unmatched.input, nonce: randomUUID(), proof },
    { ...unmatched.input, challenge: randomUUID(), proof },
    { ...rejected.input, deviceId: devices[2], proof },
  ]) {
    assert.deepEqual(await session.post('claim', input), { status: 403, body: {} });
  }
  for (const client of [recovering, await challenge(session, devices[4], keys[4])]) {
    const job = await claim(session, client);
    const receipt = { requestId: job.requestId, state: 'completed', result: status() };
    assert.equal((await session.post('result', chunks(receipt, client.key)[0])).status, 200);
  }
  const list = await session.result;
  assert.equal(list.state, 'completed');
  const rows = new Map(list.devices.map(row => [row.deviceId, row]));
  assert.deepEqual(devices.map(id => {
    const row = rows.get(id);
    return [row.state, row.binding, row.responded, row.error];
  }), [
    ['not_dispatched', 'saved', true, 'PHONE_PROOF_REJECTED'],
    ['not_dispatched', 'saved', false, 'PHONE_TIMEOUT'],
    ['not_dispatched', 'saved', false, 'PHONE_TIMEOUT'],
    ['completed', 'verified', true, undefined],
    ['completed', 'verified', true, undefined],
  ]);
  const report = await runSmoke({ scenario: 'status', all: true }, async () => list);
  assert.equal(report.verdict, 'BLOCKED');
  const checks = new Map(report.devices.map(row => [row.deviceId, row]));
  assert.equal(checks.get(devices[0]).reason, 'PHONE_PROOF_REJECTED');
  assert.equal(checks.get(devices[0]).verdict, 'BLOCKED');
  for (const id of devices.slice(3)) assert.equal(checks.get(id).verdict, 'VERIFIED');
});
