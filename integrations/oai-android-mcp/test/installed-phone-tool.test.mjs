import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { pathToFileURL } from 'node:url';
import { installPhoneToolConnectionGuard } from '../src/phone-tool-connection.mjs';

const target = { hostId: 'fixture-phone', backend: 'harness', workspaceId: 'phone-capabilities' };
const sessionId = 'example-task';
const installedEntry = process.env.OAI_DSH_REMOTE_ENTRY;

// 只替换隔离手机的传输边界。会话工具、工作区预检和 RPC 参数来自正式发布包。
function selectedPhone(calls) {
  const listeners = new Set();
  const closed = new Set();
  const client = {
    onEvent(listener) { listeners.add(listener); return () => listeners.delete(listener); },
    onClose(listener) { closed.add(listener); return () => closed.delete(listener); },
    async rpc(route, params, _signal, options) {
      calls.push({ route, endpoint: params.endpoint, options });
      if (route === 'harness.transport.describe') return { capabilities: ['harness.remote.v3'] };
      if (route === 'harness.remote.stream.close') return {};
      if (route === 'harness.remote.stream.open') {
        const item = { workspaceId: target.workspaceId, path: target.workspaceId, title: '隔离手机', sessionIds: [sessionId] };
        const value = { type: 'baseline', cursor: 0, value: { items: [item] } };
        for (const handler of listeners) handler({ event: 'harness.remote.frame', data: { streamId: params.streamId, hasValue: true, value } });
        return {};
      }
      if (params.endpoint === 'session/list') {
        return { ok: true, value: { items: [{ sessionId, title: '任务', running: false, blank: false, updatedAt: 1000 }] } };
      }
      if (params.endpoint === 'session/prompt') return { ok: true, value: { accepted: true } };
      throw new Error('未知手机请求');
    },
  };
  return { target: { deviceId: target.hostId }, client, features: { remoteGateway: true } };
}

test('0.6.11 正式包的原生会话工具经过手机连接校验仍保留上游会话目录超时', {
  skip: !installedEntry, timeout: 5000,
}, async () => {
  const entry = pathToFileURL(installedEntry);
  const manifest = JSON.parse(await readFile(new URL('../package.json', entry), 'utf8'));
  assert.equal(manifest.version, '0.6.11');
  const dsh = await import(entry.href);
  const config = dsh.resolveConfig({ role: 'client', serverUrl: 'https://fixture.invalid', hostControl: { enabled: false } });
  const unexpected = () => { throw new Error('原生会话工具不应调用本地网关'); };
  const local = { invoke: unexpected, dispatchRpc: unexpected, openWireStream: unexpected, failure: unexpected };
  const runtime = new dsh.ClientModeRuntime(config, {}, {}, local, console);
  const calls = [];
  runtime.connected = selectedPhone(calls);
  const release = installPhoneToolConnectionGuard(runtime);
  try {
    const result = await runtime.runSessionTool('remote_send_message', {
      ...target, sessionId, message: '测试消息', operationId: 'phone-message-0001',
    }, AbortSignal.timeout(3000));
    assert.equal(result.status, 'accepted');
    assert.deepEqual(calls.find(call => call.endpoint === 'session/list').options, { timeoutMs: 60_000 });
    assert.equal(calls.filter(call => call.endpoint === 'session/prompt').length, 1);
  } finally {
    release();
    runtime.connected = undefined;
    await runtime.close();
  }
});
