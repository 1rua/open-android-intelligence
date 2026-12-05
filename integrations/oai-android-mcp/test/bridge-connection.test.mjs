import { test } from 'node:test';
import assert from 'node:assert/strict';
import { PhoneMcpBridge } from '../src/bridge.mjs';
import { installPhoneToolConnectionGuard } from '../src/phone-tool-connection.mjs';

const fixed = { hostId: 'phone-a', backend: 'harness', workspaceId: 'phone-capabilities' };
const authority = { snapshot: async () => 'epoch' };

function runtimeFor({ workspaces = [{ backend: 'harness', workspaceId: 'phone-capabilities' }], unavailable = [], connected = 'phone-a', recovery = 0, connectedFlag = true } = {}) {
  const calls = [];
  let state = { connected: connectedFlag, connectedTargetDeviceId: connected, recoveryGeneration: recovery };
  return {
    calls,
    status: () => state,
    setState(next) { state = { ...state, ...next }; },
    async discoverToolWorkspaces(hostId) { calls.push(['discover', hostId]); return { workspaces, unavailable }; },
    async runSessionTool(operation, args) { calls.push([operation, args]); return { status: 'accepted', sessionId: 'task-1' }; },
    async devices() { return [{ deviceId: 'phone-a', name: 'A', online: true }, { deviceId: 'phone-b', name: 'B', online: true }]; },
  };
}

test('外部写入只允许当前已连接 phone，不触发另一个 Host 探测', async () => {
  const runtime = runtimeFor();
  const bridge = new PhoneMcpBridge(runtime, authority);
  await assert.rejects(bridge.call('start', { ...fixed, hostId: 'phone-b', request: { request_id: 'request-phone-b-0001', op: 'ui.tap', args: {} } }), /PHONE_TARGET_CONNECTION_MISMATCH|PHONE_TARGET_NOT_CONNECTED/u);
  assert.deepEqual(runtime.calls, []);
});

test('连接断开后写入门禁必须立即拒绝，不得回退沿用旧的已连接目标', async () => {
  const runtime = runtimeFor({ connected: 'phone-a', connectedFlag: true });
  const bridge = new PhoneMcpBridge(runtime, authority);
  assert.deepEqual(await bridge.call('status', {}), { available: true, protocol: 1, phoneOnly: true });
  // 模拟真机连接断开（recoveryGeneration 尚未自增）
  runtime.setState({ connected: false, connectedTargetDeviceId: undefined });
  await assert.rejects(bridge.call('start', { ...fixed, request: { request_id: 'request-after-drop01', op: 'ui.dump_tree', args: {} } }), /PHONE_TARGET_NOT_CONNECTED/u);
  await assert.rejects(bridge.call('cancel', { ...fixed, taskSessionId: 'task-1', request_id: 'cancel-after-drop001', targetRequestId: 'request-after-drop01' }), /PHONE_TARGET_NOT_CONNECTED/u);
  await assert.rejects(bridge.call('delivery', { ...fixed, request_id: 'delivery-after-drop1', deliveryId: `delivery_${'1'.repeat(32)}`, eventId: `push_${'2'.repeat(64)}`, payloadDigest: `sha256:${'3'.repeat(64)}`, acknowledge: false }), /PHONE_TARGET_NOT_CONNECTED/u);
  assert.deepEqual(runtime.calls, []);
});

test('切换桌面目标后旧目标读写均受限且新目标仍可正常使用', async () => {
  const runtime = runtimeFor({ connected: 'phone-a', connectedFlag: true });
  const bridge = new PhoneMcpBridge(runtime, authority);
  assert.deepEqual(await bridge.call('status', {}), { available: true, protocol: 1, phoneOnly: true });
  runtime.setState({ connected: true, connectedTargetDeviceId: 'phone-b' });
  await assert.rejects(bridge.call('start', { ...fixed, hostId: 'phone-a', request: { request_id: 'request-old-target01', op: 'ui.dump_tree', args: {} } }), /PHONE_TARGET_NOT_CONNECTED/u);
  await assert.rejects(bridge.call('request_result', { ...fixed, hostId: 'phone-a', taskSessionId: 'task-1', targetRequestId: 'request-old-target01' }), /PHONE_TARGET_CONNECTION_MISMATCH/u);
  assert.deepEqual(runtime.calls, []);
  const listed = await bridge.call('list_devices', {});
  assert.equal(listed.devices.find(item => item.hostId === 'phone-b').workspaceId, 'phone-capabilities');
  assert.deepEqual(listed.devices.map(item => item.hostId), ['phone-b']);
});

test('连接代次变化或调用中断开后旧结果保留未知含义且不自动重投，重连后允许查询原请求', async () => {
  const runtime = runtimeFor();
  const bridge = new PhoneMcpBridge(runtime, authority);
  const input = { ...fixed, request: { request_id: 'request-race-0000001', op: 'ui.dump_tree', args: {} } };
  let createCalls = 0;
  let sendCalls = 0;
  runtime.runSessionTool = async (operation, args) => {
    runtime.calls.push([operation, args]);
    if (operation === 'remote_create_session') {
      createCalls++;
      return { status: 'accepted', sessionId: 'task-1' };
    }
    if (operation === 'remote_send_message') {
      sendCalls++;
      runtime.setState({ connected: true, connectedTargetDeviceId: 'phone-a', recoveryGeneration: 1 });
      return { status: 'accepted' };
    }
    if (operation === 'remote_read_session') {
      return {
        status: 'idle',
        records: [{
          truncated: false,
          json: JSON.stringify({
            event: {
              type: 'assistant/message',
              data: { message: { content: [{ type: 'text', text: JSON.stringify({ request_id: 'request-race-0000001', taskSessionId: 'task-1', state: 'outcome_unknown', execution: { status: 'unknown' }, resultAvailable: false }) }] } },
            },
          }),
        }],
      };
    }
    return { status: 'accepted' };
  };
  await assert.rejects(
    bridge.call('start', input),
    (error) => error.message === 'BRIDGE_CONNECTION_CHANGED' && error.taskSessionId === 'task-1' && error.state === 'outcome_unknown',
  );
  // 重连后同 request_id 仅观察回执，绝不重发副作用
  const observed = await bridge.call('start', input);
  assert.equal(observed.state, 'outcome_unknown');
  assert.equal(observed.taskSessionId, 'task-1');
  assert.equal(createCalls, 1);
  assert.equal(sendCalls, 1);
});

test('发现只返回确认为手机的目标，隐藏离线、探测失败及未探测的主机', async () => {
  const runtime = runtimeFor({ workspaces: [{ backend: 'harness', workspaceId: 'phone-capabilities' }], unavailable: [], connected: 'phone-a' });
  const bridge = new PhoneMcpBridge(runtime, authority);
  const listed = await bridge.call('list_devices', {});
  assert.equal(listed.devices.find(item => item.hostId === 'phone-a').workspaceId, 'phone-capabilities');
  assert.deepEqual(listed.devices.map(item => item.hostId), ['phone-a']);
  assert.deepEqual(runtime.calls, [['discover', 'phone-a']]);

  // 未绑定活动连接时逐台发现，区分已确认无手机工作区与暂时无法确认。
  const multiRuntime = {
    status: () => ({ connected: false, connectedTargetDeviceId: undefined, recoveryGeneration: 0 }),
    async devices() {
      return [
        { deviceId: 'phone-ok', name: 'OK', online: true },
        { deviceId: 'phone-unavail', name: 'Unavail', online: true },
        { deviceId: 'desktop', name: 'Desktop', online: true },
        { deviceId: 'phone-offline', name: 'Offline', online: false },
      ];
    },
    async discoverToolWorkspaces(hostId) {
      if (hostId === 'phone-ok') return { workspaces: [{ backend: 'harness', workspaceId: 'phone-capabilities' }], unavailable: [] };
      if (hostId === 'phone-unavail') return { workspaces: [], unavailable: [{ backend: 'harness', code: 'BACKEND_UNAVAILABLE' }] };
      if (hostId === 'desktop') return { workspaces: [{ backend: 'harness', workspaceId: 'desktop-workspace' }], unavailable: [] };
      throw new Error('SHOULD_NOT_PROBE_OFFLINE');
    },
  };
  const multiBridge = new PhoneMcpBridge(multiRuntime, authority);
  const multiListed = await multiBridge.call('list_devices', {});
  assert.equal(multiListed.devices.find(item => item.hostId === 'phone-ok').workspaceId, 'phone-capabilities');
  assert.deepEqual(multiListed.devices.map(item => item.hostId), ['phone-ok']);
  await assert.rejects(multiBridge.call('capabilities', { ...fixed, hostId: 'desktop' }), /PHONE_WORKSPACE_MISSING/u);
});

test('外部写入门禁不把未连接的只读候选当成可写入目标', async () => {
  const noStatusRuntime = runtimeFor({ workspaces: [{ backend: 'harness', workspaceId: 'phone-capabilities' }], connected: undefined });
  delete noStatusRuntime.status;
  const bridge = new PhoneMcpBridge(noStatusRuntime, authority);
  await assert.rejects(bridge.call('cancel', { ...fixed, taskSessionId: 'task-1', request_id: 'cancel-not-connected1', targetRequestId: 'target-not-connected1' }), /PHONE_TARGET_NOT_CONNECTED/u);
  assert.deepEqual(noStatusRuntime.calls, []);
});

test('request.cancel 精确携带原任务与原请求，不取消同任务其他请求', async () => {
  const runtime = runtimeFor();
  const bridge = new PhoneMcpBridge(runtime, authority);
  await bridge.call('cancel', { ...fixed, taskSessionId: 'task-1', request_id: 'cancel-exact-0001', targetRequestId: 'target-exact-0001' });
  const sent = runtime.calls.find(([operation]) => operation === 'remote_send_message');
  assert.equal(sent[1].sessionId, 'task-1');
  assert.deepEqual(JSON.parse(sent[1].message), { request_id: 'cancel-exact-0001', op: 'request.cancel', args: { targetRequestId: 'target-exact-0001' } });
});

test('建会话受理后同一手机换线时保存任务ID并拒绝发送业务请求', async (t) => {
  const runtime = runtimeFor();
  let selected = { target: { deviceId: fixed.hostId } };
  runtime.activeRemote = () => selected;
  const original = runtime.runSessionTool;
  runtime.runSessionTool = async (operation, args, signal) => {
    if (operation === 'remote_send_message') {
      try { await runtime.withToolRemote(args.hostId, signal, () => original(operation, args)); }
      catch { throw new Error('REMOTE_PREFLIGHT_FAILED: No mutation was dispatched.'); }
    }
    const result = await original(operation, args);
    if (operation === 'remote_create_session') selected = { target: { deviceId: fixed.hostId } };
    return result;
  };
  runtime.withToolRemote = (_hostId, signal, query) => query(selected, signal);
  t.after(installPhoneToolConnectionGuard(runtime));
  const bridge = new PhoneMcpBridge(runtime, authority);
  const request_id = 'same-target-new-conn-1';
  const input = { ...fixed, request: { request_id, op: 'ui.dump_tree', args: {} } };
  const result = await bridge.call('start', input);
  assert.equal(result.taskSessionId, 'task-1');
  assert.equal(result.state, 'denied');
  assert.equal(result.execution.status, 'not_started');
  assert.equal(result.error.code, 'PHONE_TARGET_CONNECTION_CHANGED');
  assert.deepEqual(await bridge.call('start', input), result);
  assert.deepEqual(await bridge.call('request_result', { ...fixed, taskSessionId: 'task-1', targetRequestId: request_id }), result);
  assert.deepEqual(runtime.calls.filter(([name]) => name !== 'discover').map(([name]) => name), ['remote_create_session']);
});

test('未派发回执按原请求保存，即使任务正运行也可重复读取', async () => {
  const runtime = runtimeFor();
  const taskSessionId = 'task-1';
  const request_id = 'fenced-send-00000001';
  const error = { code: 'PHONE_TARGET_CONNECTION_CHANGED', message: '目标手机连接已变化' };
  runtime.runSessionTool = async (operation, args) => {
    runtime.calls.push([operation, args]);
    if (operation === 'remote_send_message') return { status: 'rejected', dispatched: false, error };
    return { status: 'running', records: [] };
  };
  const bridge = new PhoneMcpBridge(runtime, authority);
  const input = { ...fixed, taskSessionId, request: { request_id, op: 'ui.dump_tree', args: {} } };
  const route = { ...fixed, taskSessionId, targetRequestId: request_id };
  const receipt = { ...fixed, taskSessionId, request_id, state: 'denied', execution: { status: 'not_started' }, resultAvailable: false, error };
  assert.deepEqual(await bridge.call('start', input), receipt);
  runtime.setState({ connected: false, connectedTargetDeviceId: undefined });
  runtime.discoverToolWorkspaces = async () => { throw new Error('本地未派发裁决不应拨号'); };
  assert.deepEqual(await bridge.call('start', input), receipt);
  assert.deepEqual(await bridge.call('request_result', route), receipt);
  const queryId = 'fenced-query-0000001';
  const queried = await bridge.call('request_status', { ...route, request_id: queryId });
  assert.equal(queried.request_id, queryId);
  assert.equal(queried.taskSessionId, 'control-bus');
  assert.equal(queried.state, 'completed');
  assert.deepEqual(queried.result, receipt);
  await assert.rejects(bridge.call('start', { ...input, request: { ...input.request, args: { limit: 1 } } }), /REQUEST_ID_CONFLICT/u);
  assert.deepEqual(runtime.calls.filter(([name]) => name !== 'discover').map(([name]) => name), ['remote_send_message']);
});

test('MCP 换线后不把原生已受理的同 ID 请求改成未派发', async (t) => {
  let selected;
  let writes = 0;
  const request = { request_id: 'native-accepted-0001', op: 'ui.dump_tree', args: {} };
  const taskSessionId = 'task-1';
  const stored = { taskSessionId, request_id: request.request_id, state: 'completed', execution: { status: 'succeeded' } };
  const native = runtimeFor();
  native.activeRemote = () => selected;
  native.withToolRemote = async (_hostId, signal, query) => query(selected, signal);
  const makeSelection = () => ({ target: { deviceId: fixed.hostId }, client: { async rpc() {
    writes++;
    return { ok: true, value: { sessionId: taskSessionId } };
  } } });
  selected = makeSelection();
  let upstreamReceipt;
  native.runSessionTool = async (name, args, signal) => {
    if (name === 'remote_get_operation') return upstreamReceipt;
    if (name === 'remote_send_message') {
      if (upstreamReceipt) return upstreamReceipt;
      return native.withToolRemote(args.hostId, signal, async ({ client }, active) => {
        const reply = await client.rpc('harness.remote.call', { endpoint: 'session/prompt' }, active);
        return upstreamReceipt = { ...fixed, status: reply.ok ? 'accepted' : 'rejected', operationId: args.operationId, sessionId: args.sessionId };
      });
    }
    if (name === 'remote_read_session') return { status: 'idle', records: [{ json: JSON.stringify({ event: {
      type: 'assistant/message', data: { message: { content: [{ type: 'text', text: JSON.stringify(stored) }] } },
    } }) }] };
    throw new Error(name);
  };
  t.after(installPhoneToolConnectionGuard(native));
  const input = { ...fixed, taskSessionId, request };
  const nativeInput = { ...fixed, sessionId: taskSessionId, operationId: request.request_id, message: JSON.stringify(request) };
  assert.equal((await native.runSessionTool('remote_send_message', nativeInput, new AbortController().signal)).status, 'accepted');
  let checks = 0;
  const bridge = new PhoneMcpBridge(native, { snapshot: async () => {
    if (++checks === 4) selected = makeSelection();
    return 'epoch';
  } });
  await assert.rejects(bridge.call('start', input), /BRIDGE_CONNECTION_CHANGED/u);
  assert.equal((await bridge.call('start', input)).state, 'completed');
  assert.equal((await bridge.call('request_result', { ...fixed, taskSessionId, targetRequestId: request.request_id })).state, 'completed');
  assert.equal(writes, 1);
});

test('已受理的任务关联会在取消本地等待前保存', async () => {
  const runtime = runtimeFor();
  const abort = new AbortController();
  const request_id = 'wait-aborted-after-create';
  runtime.runSessionTool = async (name, args) => {
    runtime.calls.push([name, args]);
    if (name === 'remote_create_session') {
      abort.abort(new Error('LOCAL_WAIT_ABORTED'));
      return { status: 'accepted', sessionId: 'task-1' };
    }
    assert.equal(name, 'remote_read_session');
    return { status: 'running', records: [] };
  };
  const bridge = new PhoneMcpBridge(runtime, { snapshot: async (_runtime, signal) => {
    signal.throwIfAborted();
    return 'epoch';
  } });
  const input = { ...fixed, request: { request_id, op: 'ui.dump_tree', args: {} } };
  await assert.rejects(bridge.call('start', input, abort.signal),
    error => error.message === 'LOCAL_WAIT_ABORTED' && error.taskSessionId === 'task-1');
  assert.equal((await bridge.call('start', input)).taskSessionId, 'task-1');
  assert.deepEqual(runtime.calls.filter(([name]) => name !== 'discover').map(([name]) => name), ['remote_create_session', 'remote_read_session']);
});

test('取消请求在换线前未派发时保留回执，重调只读取该裁决', async () => {
  const runtime = runtimeFor();
  let checks = 0;
  const bridge = new PhoneMcpBridge(runtime, { snapshot: async () => {
    if (++checks === 4) runtime.setState({ recoveryGeneration: 1 });
    return 'epoch';
  } });
  runtime.runSessionTool = async (name, args) => {
    runtime.calls.push([name, args]);
    assert.equal(name, 'remote_get_operation');
    return { operationId: args.operationId, status: 'not_found' };
  };
  const taskSessionId = 'task-1';
  const request_id = 'cancel-fenced-0000001';
  const input = { ...fixed, taskSessionId, request_id, targetRequestId: 'cancel-target-0000001' };
  const receipt = await bridge.call('cancel', input);
  assert.equal(receipt.state, 'denied');
  assert.equal(receipt.execution.status, 'not_started');
  assert.deepEqual(await bridge.call('cancel', input), receipt);
  assert.deepEqual(await bridge.call('request_result', { ...fixed, taskSessionId, targetRequestId: request_id }), receipt);
  assert.deepEqual(runtime.calls.filter(([name]) => name !== 'discover').map(([name]) => name), ['remote_get_operation']);
});
