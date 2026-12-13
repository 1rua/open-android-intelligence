import { createServer } from 'node:http';
import { spawnSync } from 'node:child_process';
import { once } from 'node:events';
import test from 'node:test';
import assert from 'node:assert/strict';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';
import { PhoneMcpBridge, registerPhoneMcpRoute } from '../src/bridge.mjs';

// 仅替代测试手机的外部运行时，桥接和标准输入输出协议使用真实入口。
function createTestBridge(connection, calls) {
  return new PhoneMcpBridge({
    status() { return { connected: !!connection.hostId, connectedTargetDeviceId: connection.hostId, recoveryGeneration: 0 }; },
    async devices() { return [{ deviceId: 'phone-1', name: '隔离手机' }]; },
    async discoverToolWorkspaces() { return { workspaces: [{ backend: 'harness', workspaceId: 'phone-capabilities' }] }; },
    async runSessionTool(operation, args) {
      calls.push({ operation, args });
      if (operation === 'remote_create_session') return { status: 'accepted', sessionId: 'task-explicit' };
      if (operation === 'remote_send_message') return { status: 'accepted' };
      if (operation === 'remote_read_session') return { status: 'needs_user_input', records: [{
        truncated: false,
        json: JSON.stringify({ event: { type: 'approval/asked', data: {
          id: 'local-request-tree-000001', request_id: 'request-tree-000001', localOnly: true,
        } } }),
      }] };
      return { sessions: [] };
    },
  }, { snapshot: () => 'isolated-authority-1' });
}

async function checkPhoneTools(client) {
  const listed = await client.listTools();
  assert.ok(listed.tools.length >= 15); assert.ok(listed.tools.every(tool => tool.name.startsWith('android_')));
  assert.ok(!listed.tools.some(tool => tool.name.includes('delegate') || tool.name.includes('rpc')));
  assert.ok(listed.tools.every(tool => !tool.name.endsWith('_delivery')));
  for (const name of ['android_query_sms', 'android_read_notifications', 'android_send_sms', 'android_get_ui_tree']) {
    assert.ok(listed.tools.some(tool => tool.name === name));
  }
  const status = await client.callTool({ name: 'android_bridge_status', arguments: {} });
  assert.equal(status.structuredContent.phoneOnly, true);
}

test('真实 Stdio SDK tools/list 与 tools/call 严格保持 android 命名和明确任务', async () => {
  const calls = [];
  const connection = {};
  const bridge = createTestBridge(connection, calls);
  let handler;
  const webServer = { host: '::1', port: 0, protocol: 'http:', getOrigin() { return `http://[::1]:${http.address().port}`; }, register(route) { handler = route.handler; return () => {}; } };
  // 测试专用 listener；生产只注册 DSH 已有的 WebServer。
  const http = createServer((req, res) => handler(req, res));
  http.listen(0, '::1'); await once(http, 'listening');
  webServer.port = http.address().port;
  const registration = registerPhoneMcpRoute({ bridge, connection: { requestRejection: () => undefined }, webServer });
  const client = new Client({ name: 'phone-mcp-test', version: '1.0.0' });
  const transport = new StdioClientTransport({ command: process.execPath, args: [new URL('../src/stdio.mjs', import.meta.url).pathname],
    env: { ...process.env, OAI_ANDROID_BRIDGE_URL: webServer.getOrigin(), OAI_ANDROID_BRIDGE_BEARER: registration.bearer }, stderr: 'pipe' });
  try {
    await client.connect(transport);
    await checkPhoneTools(client);
    const fixed = { hostId: 'phone-1', backend: 'harness', workspaceId: 'phone-capabilities' };
    const startTree = { name: 'android_get_ui_tree', arguments: { ...fixed, request_id: 'request-tree-000001', args: {} } };
    const disconnected = await client.callTool(startTree);
    assert.equal(disconnected.isError, true);
    assert.match(disconnected.content[0].text, /PHONE_TARGET_NOT_CONNECTED.*Remote 面板.*未发送/u);
    assert.deepEqual(calls, []);
    connection.hostId = 'phone-other';
    const wrongPhone = await client.callTool(startTree);
    assert.equal(wrongPhone.isError, true);
    assert.match(wrongPhone.content[0].text, /PHONE_TARGET_NOT_CONNECTED.*Remote 面板.*未发送/u);
    assert.deepEqual(calls, []);
    connection.hostId = 'phone-1';
    const tree = await client.callTool(startTree);
    assert.equal(tree.structuredContent.taskSessionId, 'task-explicit');
    assert.equal(tree.structuredContent.state, 'awaiting_confirmation');
    const queued = await client.callTool({ name: 'android_get_ui_tree', arguments: {
      ...fixed, taskSessionId: 'task-explicit', request_id: 'request-queued-00001', args: {},
    } });
    assert.equal(queued.structuredContent.state, 'accepted');
    await checkSmsArguments(client, { ...fixed, taskSessionId: 'task-explicit' }, calls);
    const missing = await client.callTool({ name: 'android_tap', arguments: { ...fixed, request_id: 'request-tap-0000001', args: { snapshotId: 's1', nodeId: 'n1' } } });
    assert.equal(missing.isError, true);
    await client.callTool({ name: 'android_cancel_request', arguments: { ...fixed, taskSessionId: 'task-explicit', request_id: 'cancel-request-00001', targetRequestId: 'request-tree-000001' } });
    const cancellation = calls.filter(call => call.operation === 'remote_send_message').at(-1);
    assert.equal(cancellation.args.sessionId, 'task-explicit'); assert.equal(JSON.parse(cancellation.args.message).op, 'request.cancel');
    assert.ok(!calls.some(call => call.operation === 'remote_interrupt_session'));
    assert.ok(calls.every(call => (call.args.targets ?? [call.args]).every(target => target.backend === 'harness' && target.workspaceId === 'phone-capabilities')));
  } finally { await client.close(); await registration.close(); await new Promise(resolve => http.close(resolve)); }
});

async function checkSmsArguments(client, target, calls) {
  const params = { recipient: '+15550001', text: '测试短信' };
  for (const [index, subscription] of [{}, { subscriptionId: 2 }].entries()) {
    const smsParams = { ...params, ...subscription };
    const result = await client.callTool({ name: 'android_send_sms', arguments: {
      ...target, request_id: `request-sms-send-000${index}`, params: smsParams,
    } });
    assert.equal(result.isError, undefined);
    const sent = calls.filter(call => call.operation === 'remote_send_message').at(-1);
    const { op, args } = JSON.parse(sent.args.message);
    assert.equal(op, 'plugin.invoke');
    assert.equal(args.capabilityId, 'org.openandroidintelligence.sms.send@1.0.0');
    assert.deepEqual(args.params, smsParams);
  }
  const callCount = calls.length;
  const invalid = [null, -1, 2.5, '2', 2147483647];
  for (const [index, subscriptionId] of invalid.entries()) {
    const result = await client.callTool({ name: 'android_send_sms', arguments: {
      ...target, request_id: `request-sms-invalid-00${index}`, params: { ...params, subscriptionId },
    } });
    assert.equal(result.isError, true);
  }
  assert.equal(calls.length, callCount);
}

test('桥路由独立复核 bearer、回环、精确 Host/Origin 和账号代际', async () => {
  let epoch = 'one';
  const bridge = new PhoneMcpBridge({}, { snapshot: () => epoch });
  assert.deepEqual(await bridge.call('status', {}), { available: true, protocol: 1, phoneOnly: true });
  epoch = 'two'; await assert.rejects(bridge.call('status', {}), /BRIDGE_AUTHORITY_CHANGED/u);
  let handler;
  const registration = registerPhoneMcpRoute({ bridge, bearer: 'token-token-token-token',
    connection: { requestRejection: () => 401 },
    webServer: { host: '127.0.0.1', port: 43123, protocol: 'http:', getOrigin: () => 'http://127.0.0.1:43123', register(route) { handler = route.handler; return () => {}; } } });
  const cases = [
    [{ authorization: 'Bearer wrong', host: '127.0.0.1:43123' }, 401],
    [{ authorization: 'Bearer token-token-token-token', host: '127.0.0.1:43123', origin: 'https://evil.invalid' }, 403],
    [{ authorization: 'Bearer token-token-token-token', host: 'evil.invalid:43123' }, 403],
  ];
  for (const [headers, expected] of cases) {
    let status;
    await handler({ method: 'POST', headers, socket: { remoteAddress: '127.0.0.1' } }, { writeHead(value) { status = value; }, end() {} });
    assert.equal(status, expected);
  }
  await registration.close();
});

test('Stdio 保留桥返回的 409 授权失效错误码，不伪装成功或笼统覆盖错误', async () => {
  let epoch = 'auth-1';
  const bridge = new PhoneMcpBridge({
    status() { return { connected: true, connectedTargetDeviceId: 'phone-1', recoveryGeneration: 0 }; },
    async devices() { return []; },
    async discoverToolWorkspaces() { return { workspaces: [{ backend: 'harness', workspaceId: 'phone-capabilities' }] }; },
    async runSessionTool() { return { status: 'idle', records: [] }; },
  }, { snapshot: () => epoch });
  let handler;
  const webServer = { host: '127.0.0.1', port: 0, protocol: 'http:', getOrigin() { return `http://127.0.0.1:${http.address().port}`; }, register(route) { handler = route.handler; return () => {}; } };
  const http = createServer((req, res) => handler(req, res));
  http.listen(0, '127.0.0.1'); await once(http, 'listening');
  webServer.port = http.address().port;
  const registration = registerPhoneMcpRoute({ bridge, connection: { requestRejection: () => 401 }, webServer });
  const client = new Client({ name: 'phone-mcp-auth-error-test', version: '1.0.0' });
  const transport = new StdioClientTransport({
    command: process.execPath,
    args: [new URL('../src/stdio.mjs', import.meta.url).pathname],
    env: { ...process.env, OAI_ANDROID_BRIDGE_URL: webServer.getOrigin(), OAI_ANDROID_BRIDGE_BEARER: registration.bearer },
    stderr: 'pipe',
  });
  try {
    await client.connect(transport);
    const ok = await client.callTool({ name: 'android_bridge_status', arguments: {} });
    assert.equal(ok.isError, undefined);
    assert.equal(ok.structuredContent.available, true);
    epoch = 'auth-2';
    const revoked = await client.callTool({ name: 'android_bridge_status', arguments: {} });
    assert.equal(revoked.isError, true);
    assert.match(revoked.content[0].text, /BRIDGE_AUTHORITY_CHANGED/u);
  } finally { await client.close(); await registration.close(); await new Promise(resolve => http.close(resolve)); }
});

test('Stdio 入口支持回环 HTTP 默认端口 80 并继续拒绝 :0、非回环与非法端口', async () => {
  const stdioScript = new URL('../src/stdio.mjs', import.meta.url).pathname;
  for (const origin of ['http://127.0.0.1:80', 'http://127.0.0.1', 'http://[::1]:80', 'http://[::1]']) {
    const client = new Client({ name: 'phone-mcp-port80-test', version: '1.0.0' });
    const transport = new StdioClientTransport({
      command: process.execPath,
      args: [stdioScript],
      env: { ...process.env, OAI_ANDROID_BRIDGE_URL: origin, OAI_ANDROID_BRIDGE_BEARER: 'port80-stdio-bearer-001' },
      stderr: 'pipe',
    });
    try {
      await client.connect(transport);
      const listed = await client.listTools();
      assert.ok(listed.tools.some(tool => tool.name === 'android_bridge_status'), origin);
    } finally {
      await client.close();
    }
  }

  for (const invalidOrigin of [undefined, '', 'http://127.0.0.1:0', 'http://127.0.0.1:080', 'http://127.0.0.1:65536', 'https://127.0.0.1:80', 'http://localhost:80', 'http://127.0.0.1:80/extra']) {
    const env = { ...process.env, OAI_ANDROID_BRIDGE_BEARER: 'port80-stdio-bearer-001' };
    if (invalidOrigin === undefined) delete env.OAI_ANDROID_BRIDGE_URL;
    else env.OAI_ANDROID_BRIDGE_URL = invalidOrigin;
    const run = spawnSync(process.execPath, [stdioScript], { encoding: 'utf8', env, timeout: 5000 });
    assert.notEqual(run.status, 0, String(invalidOrigin));
    assert.match(run.stderr, /BRIDGE_LOOPBACK_URL_REQUIRED/u, String(invalidOrigin));
  }
});
