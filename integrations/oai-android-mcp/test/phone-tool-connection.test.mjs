import test from 'node:test';
import assert from 'node:assert/strict';
import { installPhoneToolConnectionGuard, runPhoneSessionTool, selectedPhoneToolConnection } from '../src/phone-tool-connection.mjs';

const fixed = { hostId: 'phone-a', backend: 'harness', workspaceId: 'phone-capabilities' };
const guardSignal = new AbortController().signal;

function setup() {
  const receipts = new Map();
  const writes = [];
  let remote;
  let beforePreflight = async () => {};
  let afterPreflight = async () => {};
  let temporaryConnections = 0;
  const makeRemote = deviceId => ({ target: { deviceId }, client: { async rpc(method, params) {
    assert.equal(method, 'harness.remote.call');
    writes.push([deviceId, params.endpoint]);
    return { ok: true, value: { sessionId: 'task-a' } };
  } } });
  const runtime = {
    activeRemote() { return remote; },
    async withToolRemote(hostId, signal, query) {
      const selected = this.activeRemote();
      if (selected?.target.deviceId === hostId) {
        const result = await query(selected, signal);
        if (this.activeRemote() !== selected) throw new Error('CANCELLED');
        return result;
      }
      temporaryConnections++;
      return query(makeRemote(hostId), signal);
    },
    // 与固定上游一致，先返回已有回执，预检无派发时拒绝，受理后保留原回执。
    async runSessionTool(operation, input, signal) {
      if (receipts.has(input.operationId)) return receipts.get(input.operationId);
      if (operation === 'remote_get_operation') return { operationId: input.operationId, status: 'not_found' };
      const endpoint = operation === 'remote_create_session' ? 'session/create' : 'session/prompt';
      let receipt;
      try {
        await beforePreflight();
        await this.withToolRemote(input.hostId, signal, async ({ client }, active) => {
          await afterPreflight();
          const result = await client.rpc('harness.remote.call', { endpoint }, active);
          receipt = { status: result.ok ? 'accepted' : 'rejected', sessionId: 'task-a' };
        });
      } catch (error) {
        if (!receipt) throw new Error('REMOTE_PREFLIGHT_FAILED: No mutation was dispatched.');
      }
      receipts.set(input.operationId, receipt);
      return receipt;
    },
  };
  return { runtime, writes, temporary: () => temporaryConnections,
    select: id => { remote = id ? makeRemote(id) : undefined; },
    beforePreflight: fn => { beforePreflight = fn; }, afterPreflight: fn => { afterPreflight = fn; } };
}

test('原生工具缺选定连接时在拨号和发送前拒绝，发现和受保护回读不受影响', async () => {
  const fixture = setup();
  const release = installPhoneToolConnectionGuard(fixture.runtime);
  try {
    const create = await fixture.runtime.runSessionTool('remote_create_session', { ...fixed, operationId: 'create-cold-00001' }, guardSignal);
    assert.equal(create.status, 'rejected');
    assert.equal(create.dispatched, false);
    assert.equal(create.error.code, 'PHONE_TARGET_NOT_CONNECTED');
    assert.match(create.error.message, /本次操作未发送/);
    const data = await fixture.runtime.runSessionTool('remote_send_message', { ...fixed, sessionId: 'control-bus',
      operationId: 'execute-cold-0001', message: '{"op":"ui.dump_tree"}' }, guardSignal);
    assert.equal(data.error.code, 'PHONE_TARGET_NOT_CONNECTED');
    assert.equal(fixture.temporary(), 0);
    assert.deepEqual(fixture.writes, []);

    const allowed = [
      ['control-bus', '{"request_id":"capability-query-1","op":"phone.capabilities","args":{}}'],
      ['control-bus', 'request.status --request-id request-status-0001 {"targetRequestId":"execute-cold-0001","targetTaskSessionId":"task-a"}'],
    ];
    for (const [sessionId, message] of allowed) {
      const receipt = await fixture.runtime.runSessionTool('remote_send_message', { ...fixed, sessionId, message, operationId: message }, guardSignal);
      assert.equal(receipt.status, 'accepted');
    }
    await fixture.runtime.runSessionTool('remote_create_session', { ...fixed, workspaceId: 'desktop', operationId: 'desktop-create-0001' }, guardSignal);
    assert.equal(fixture.temporary(), 3);
  } finally { release(); }
});

test('已选手机使用同条连接，重复 operationId 仍返回上游已有回执', async () => {
  const fixture = setup();
  const release = installPhoneToolConnectionGuard(fixture.runtime);
  try {
    fixture.select('phone-a');
    const args = { ...fixed, operationId: 'create-warm-00001' };
    const first = await fixture.runtime.runSessionTool('remote_create_session', args, guardSignal);
    assert.equal(first.status, 'accepted');
    fixture.select();
    assert.equal(await fixture.runtime.runSessionTool('remote_create_session', args, guardSignal), first);
    assert.equal(fixture.temporary(), 0);
    assert.deepEqual(fixture.writes, [['phone-a', 'session/create']]);
  } finally { release(); }
});

test('预检前掉线或预检后同一目标换代都不会退回临时连接或发送', async () => {
  for (const moment of ['beforePreflight', 'afterPreflight']) {
    const fixture = setup();
    const release = installPhoneToolConnectionGuard(fixture.runtime);
    try {
      fixture.select('phone-a');
      const operationId = `create-${moment}`;
      const args = { ...fixed, operationId };
      fixture[moment](async () => fixture.select(moment === 'beforePreflight' ? undefined : 'phone-a'));
      const result = await fixture.runtime.runSessionTool('remote_create_session', args, guardSignal);
      assert.equal(result.error.code, 'PHONE_TARGET_CONNECTION_CHANGED');
      assert.equal(result.dispatched, false);
      assert.deepEqual(await fixture.runtime.runSessionTool('remote_get_operation', { operationId }, guardSignal), result);
      fixture.select('phone-a');
      fixture[moment](async () => {});
      assert.deepEqual(await fixture.runtime.runSessionTool('remote_create_session', args, guardSignal), result);
      await assert.rejects(fixture.runtime.runSessionTool('remote_create_session', { ...args, workspaceId: 'desktop' }, guardSignal), /OPERATION_ID_CONFLICT/u);
      assert.equal(fixture.temporary(), 0);
      assert.deepEqual(fixture.writes, []);
    } finally { release(); }
  }
});

test('重复安装共享守卫，最后释放后恢复原生工具', async () => {
  const fixture = setup();
  const original = fixture.runtime.runSessionTool;
  const release1 = installPhoneToolConnectionGuard(fixture.runtime);
  const guard = fixture.runtime.runSessionTool;
  const release2 = installPhoneToolConnectionGuard(fixture.runtime);
  assert.equal(fixture.runtime.runSessionTool, guard);
  release1();
  release1();
  assert.equal(fixture.runtime.runSessionTool, guard);
  release2();
  assert.equal(fixture.runtime.runSessionTool, original);
});

test('卸载时未派发的调用结束预检且不会退回临时拨号', async () => {
  const fixture = setup();
  const original = fixture.runtime.runSessionTool;
  const release = installPhoneToolConnectionGuard(fixture.runtime);
  fixture.select('phone-a');
  fixture.beforePreflight(async () => { fixture.select(); release(); });
  const result = await fixture.runtime.runSessionTool('remote_create_session', { ...fixed, operationId: 'disposed-preflight-01' }, guardSignal);
  assert.equal(result.error.code, 'PHONE_TARGET_CONNECTION_CHANGED');
  assert.equal(fixture.temporary(), 0);
  assert.deepEqual(fixture.writes, []);
  assert.equal(fixture.runtime.runSessionTool, original);
});

test('载体预检期间断开且上游确认未派发时返回明确的连接换代错误', async () => {
  const fixture = setup();
  const release = installPhoneToolConnectionGuard(fixture.runtime);
  try {
    fixture.select('phone-a');
    fixture.afterPreflight(async () => { fixture.select(); throw new Error('预检读失败'); });
    const result = await fixture.runtime.runSessionTool('remote_create_session', { ...fixed, operationId: 'preflight-read-error' }, guardSignal);
    assert.equal(result.error.code, 'PHONE_TARGET_CONNECTION_CHANGED');
    assert.equal(result.dispatched, false);
    assert.deepEqual(fixture.writes, []);
  } finally { release(); }
});


test('桥入口核对后的同设备换线不得被原生守卫重新采样为可写连接', async (t) => {
  const fixture = setup();
  t.after(installPhoneToolConnectionGuard(fixture.runtime));
  fixture.select('phone-a');
  const original = selectedPhoneToolConnection(fixture.runtime);
  fixture.select('phone-a');
  assert.notEqual(selectedPhoneToolConnection(fixture.runtime), original);

  const receipt = await runPhoneSessionTool(fixture.runtime, 'remote_send_message', {
    ...fixed, sessionId: 'task-a', message: '读取手机', operationId: 'old-selection-000001',
  }, guardSignal, { expectedConnection: original });
  assert.equal(receipt.error.code, 'PHONE_TARGET_CONNECTION_CHANGED');
  assert.equal(receipt.dispatched, false);
  assert.equal(fixture.temporary(), 0);
  assert.deepEqual(fixture.writes, []);
});

test('缺少固定上游写入适配入口时拒绝写入，但保留公开的诊断工具', async (t) => {
  const calls = [];
  const runtime = {
    async runSessionTool(operation, input) {
      calls.push(operation);
      return operation === 'remote_get_operation' ? { operationId: input.operationId, status: 'not_found' } : { status: 'accepted' };
    },
  };
  t.after(installPhoneToolConnectionGuard(runtime));
  const operationId = 'guard-unavailable-0001';
  const receipt = await runtime.runSessionTool('remote_create_session', { ...fixed, operationId }, guardSignal);
  assert.equal(receipt.error.code, 'DSH_PHONE_CONNECTION_GUARD_UNAVAILABLE');
  assert.equal(receipt.dispatched, false);
  assert.deepEqual(await runtime.runSessionTool('remote_get_operation', { operationId }, guardSignal), receipt);
  const capability = await runtime.runSessionTool('remote_send_message', {
    ...fixed, sessionId: 'control-bus', message: '{"request_id":"capability-query-1","op":"phone.capabilities","args":{}}', operationId: 'capability-call-00001',
  }, guardSignal);
  assert.equal(capability.status, 'accepted');
  assert.deepEqual(calls, ['remote_get_operation', 'remote_get_operation', 'remote_send_message']);
});

test('未派发裁决容量用完后仍可访问已有原生回执和已选连接', async (t) => {
  const fixture = setup();
  t.after(installPhoneToolConnectionGuard(fixture.runtime));
  fixture.select('phone-a');
  const warmArgs = { ...fixed, operationId: 'warm-before-limit-01' };
  const accepted = await fixture.runtime.runSessionTool('remote_create_session', warmArgs, guardSignal);
  fixture.select();
  for (let i = 0; i < 512; i++) {
    const args = { ...fixed, operationId: `cold-receipt-${String(i).padStart(4, '0')}` };
    assert.equal((await fixture.runtime.runSessionTool('remote_create_session', args, guardSignal)).dispatched, false);
  }
  const overflow = { ...fixed, operationId: 'cold-receipt-overflow' };
  await assert.rejects(fixture.runtime.runSessionTool('remote_create_session', overflow, guardSignal), /OPERATION_RECEIPT_LIMIT/u);
  fixture.select('phone-a');
  assert.deepEqual(await fixture.runtime.runSessionTool('remote_create_session', warmArgs, guardSignal), accepted);
  assert.equal((await fixture.runtime.runSessionTool('remote_create_session', { ...fixed, operationId: 'warm-after-limit-001' }, guardSignal)).status, 'accepted');
  assert.equal(fixture.writes.length, 2);
});
