// 使用固定上游原始 Client、Noise、选路和能力探测；不替换线上协议实现。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { releaseCommit, remoteVersion, upstreamModules } from './upstream-modules.mjs';
import * as ws from 'ws';
import { Context } from '@deepseek-ai/cordis';

const expectedClientTimeZone = 'Asia/Shanghai';
process.env.TZ = expectedClientTimeZone;
globalThis.WebSocket = ws.WebSocket;
const { load } = await upstreamModules();
const { ClientSecureTransport } = await load('packages/plugin/src/client-secure-transport.ts');
const { probeRemoteHostFeatures } = await load('packages/plugin/src/client-capabilities.ts');
const { HarnessAlphaClient, RemoteClientCore } = await load('packages/client-core/src/index.ts');
const { AdaptiveTransport } = await load('packages/webrtc/src/index.ts');
const { generateKeyPair } = await load('packages/crypto/src/index.ts');
const { RemoteSessionTools } = await load('packages/plugin/src/remote-session-tools.ts');
const { readRemoteWorkspaceBaseline } = await load('packages/plugin/src/client-workspace-queries.ts');
const { remoteDiscoveryTools } = await load('packages/plugin/src/remote-tools.ts');
const { installedRuntime, installedRuntimeVerification, installedRuntimeFullChainVerifier } = await import('./installed-runtime.mjs');

const harnessRoot = new URL('./harness-fixtures/', import.meta.url);
const harnessSource = JSON.parse(await readFile(new URL('source.json', harnessRoot), 'utf8'));
for (const entry of harnessSource.files) {
  assert.equal(createHash('sha256').update(await readFile(new URL(entry.path, harnessRoot))).digest('hex'), entry.sha256);
}
const { installConnection } = await import('./harness-fixtures/dsh-client-connection/lib/client.node.js');
const { ClientRemoteEvents } = await import('./harness-fixtures/dsh-api-gateway/lib/types/client/remote-events.js');
const { default: sessionContract } = await import('./harness-fixtures/dsh-api-session-controller/lib/typert.remote-client.js');
const { RemoteTypertGateway } = await load('packages/plugin/src/remote-typert-gateway.ts');
const [origin, hostId] = process.argv.slice(2);
assert.ok(origin?.startsWith('http://127.0.0.1:') && hostId, '互通探针仅连接隔离本地服务');
async function api(path, body, bearer, signal) {
  const response = await fetch(origin + path, { method: body ? 'POST' : 'GET', signal,
    headers: { ...(bearer ? { Authorization: `Bearer ${bearer}` } : {}), ...(body ? { 'Content-Type': 'application/json' } : {}) },
    ...(body ? { body: JSON.stringify(body) } : {}) });
  assert.equal(response.status, 200, `固定服务请求失败：${path}`);
  return response.json();
}
function hostDeviceView(value) {
  assert.ok(value !== null && typeof value === 'object' && !Array.isArray(value), '设备目录项类型错误');
  assert.equal(value.role, 'host', '设备目录混入非 Host');
  for (const field of ['deviceId', 'name', 'platform', 'membershipId']) {
    assert.equal(typeof value[field], 'string', `设备目录字段类型错误：${field}`);
    assert.ok(value[field].length > 0, `设备目录字段为空：${field}`);
  }
  return {
    deviceId: value.deviceId, name: value.name, platform: value.platform, membershipId: value.membershipId,
    ...(typeof value.online === 'boolean' ? { online: value.online } : {}),
    ...(Number.isSafeInteger(value.lastSeenAt) ? { lastSeenAt: value.lastSeenAt } : {}),
    ...(typeof value.clientVersion === 'string' ? { clientVersion: value.clientVersion } : {}),
    ...(typeof value.harnessVersion === 'string' ? { harnessVersion: value.harnessVersion } : {}),
  };
}
// 与固定上游 ClientServerApi.devicePages()+ClientModeRuntime.devices() 相同的分页、游标、deviceId
// 去重和逐项 presence 规则；安装包可用时由真实原生函数替代这一段。
async function listHostDevices(accessToken, signal) {
  const devices = [];
  const ids = new Set();
  const cursors = new Set();
  let cursor;
  for (;;) {
    signal?.throwIfAborted();
    const query = new URLSearchParams({ limit: '50' });
    if (cursor !== undefined) query.set('cursor', cursor);
    const page = await api(`/api/v1/devices?${query}`, undefined, accessToken, signal);
    assert.ok(Array.isArray(page.items), '设备目录缺少 items');
    const next = page.nextCursor;
    if (next !== undefined && next !== null) {
      assert.equal(typeof next, 'string', '设备目录游标类型错误');
      assert.ok(next.length > 0 && next.length <= 512, '设备目录游标长度错误');
      assert.ok(page.items.length > 0, '设备目录空页不能继续分页');
      assert.ok(!cursors.has(next), '设备目录游标重复');
    }
    for (const item of page.items) {
      const device = hostDeviceView(item);
      assert.ok(!ids.has(device.deviceId), `设备目录返回重复 deviceId：${device.deviceId}`);
      ids.add(device.deviceId);
      devices.push(device);
    }
    if (typeof next !== 'string') break;
    cursor = next;
    cursors.add(cursor);
  }
  const presence = await Promise.all(devices.map(async device => {
    signal?.throwIfAborted();
    const value = await api(`/api/v1/devices/${encodeURIComponent(device.deviceId)}/presence`, undefined, accessToken, signal);
    assert.equal(value.deviceId, device.deviceId, 'presence 返回了错误 deviceId');
    assert.equal(typeof value.online, 'boolean', 'presence online 类型错误');
    assert.ok(value.lastSeenAt === null || value.lastSeenAt === undefined || Number.isSafeInteger(value.lastSeenAt), 'presence lastSeenAt 类型错误');
    return { online: value.online, ...(Number.isSafeInteger(value.lastSeenAt) ? { lastSeenAt: value.lastSeenAt } : {}) };
  }));
  return devices.map((device, index) => ({ ...device, ...presence[index] }));
}
async function discoverHost(accessToken, wantedHostId, signal) {
  const devices = await listHostDevices(accessToken, signal);
  const found = devices.find(item => item.deviceId === wantedHostId);
  assert.ok(found, `设备目录未发现指定 Android Host：${wantedHostId}`);
  return found;
}
let stage = '账号登录与设备目录发现';
const login = await api('/api/v1/auth/login', { email: 'fixture@example.test', password: 'fixture-local-password' });
const identity = { deviceId: crypto.randomUUID(), name: '上游原客户端互通探针', ...generateKeyPair() };
const tokens = await api('/api/v1/devices/register', { v: 1, device: { deviceId: identity.deviceId, name: identity.name,
  platform: 'linux', role: 'client', identityKey: identity.publicKey, clientVersion: remoteVersion } }, login.token);
const discovered = await discoverHost(tokens.accessToken, hostId, AbortSignal.timeout(10_000));
assert.equal(discovered.deviceId, hostId);
assert.equal(discovered.platform, 'android');
const presence = { online: discovered.online };
assert.equal(presence.online, true, '设备目录发现的 Android Host 未在线');
const descriptor = await api(`/api/v1/devices/${hostId}`, undefined, tokens.accessToken);
const target = { deviceId: hostId, name: descriptor.name, publicKey: descriptor.identityKey, membershipId: descriptor.membershipId };
const transport = new AdaptiveTransport(origin.replace('http:', 'ws:') + '/ws/v1/connect', {
  role: 'client', deviceId: identity.deviceId, accessToken: tokens.accessToken,
  targetDeviceId: hostId, forceRelay: true, preferredTransports: ['relay'],
});
const client = new RemoteClientCore(new ClientSecureTransport(transport, identity, target), 5_000);
const rpcTrace = [];
const directRpc = client.rpc.bind(client);
client.rpc = async (route, payload, signal, options) => {
  const endpoint = payload && typeof payload === 'object' && typeof payload.endpoint === 'string' ? payload.endpoint : route;
  rpcTrace.push({ route, endpoint });
  return directRpc(route, payload, signal, options);
};
const forbiddenFileWorkspaceRpc = new Set(['directory.list', 'directoryPicker/list', 'workspace.open']);
function assertNoFileWorkspaceRpc(trace, label) {
  const forbidden = trace.filter(item => forbiddenFileWorkspaceRpc.has(item.endpoint));
  assert.deepEqual(forbidden, [], `${label}不应依赖普通文件目录/workspace.open：${JSON.stringify(forbidden)}`);
}
stage = '控制连接与Noise握手';
let lifecycle;
let events;
let eventsClientId;
let eventGenerationEnded;
let connection;
let discoveryRuntime;
const owner = new Context();
const deliveries = [];
const waiting = new Set();
function waitEvent(predicate) {
  const seen = deliveries.find(predicate);
  if (seen) return Promise.resolve(seen);
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => { waiting.delete(observer); reject(Error('官方事件消费者未收到预期通知')); }, 4_000);
    const observer = value => { if (predicate(value)) { clearTimeout(timer); waiting.delete(observer); resolve(value); } };
    waiting.add(observer);
  });
}
function assistantReceipt(item) {
  const content = JSON.parse(item.json)?.event?.data?.message?.content;
  if (!Array.isArray(content)) return;
  const text = content.find(part => part?.type === 'text')?.text;
  if (typeof text === 'string') return JSON.parse(text);
}

function businessTerminal(records, requestId) {
  for (const item of records) {
    if (item.type !== 'assistant/message') continue;
    try {
      const value = assistantReceipt(item);
      if (value?.request_id === requestId) return value;
    } catch (error) {
      // 普通正文不是业务回执，调用方会校验是否找到了目标请求的终态。
      if (!(error instanceof SyntaxError)) throw error;
    }
  }
}
try {
  await client.connect();
  stage = '真实能力探测';
  const features = await probeRemoteHostFeatures(client, descriptor.clientVersion);
  assert.equal(features.remoteGateway, true);
  assert.equal(features.sessionFormat, 3);
  stage = '官方桌面事件代际就绪';
  const gateway = new RemoteTypertGateway(client);
  installConnection({ provide: (_name, value) => { connection = value; } }, {
    interactions: 'answer', transport: { rpc: {
      call: async (_channel, endpoint, payload, signal) => gateway.dispatch(endpoint, payload, signal),
    } }, recovery: { generationReadyTimeoutMs: 3_000, generationReadyWarnMs: 2_500,
      backoffBaseMs: 1, backoffMaxMs: 1, backoffFactor: 1 },
  });
  events = new ClientRemoteEvents(owner, connection, (endpoint, payload, signal) => ({
    async *[Symbol.asyncIterator]() {
      const stream = await gateway.open(endpoint, payload, signal);
      try { for await (const item of stream) {
        if (item.type === 'ready') eventsClientId = item.clientId;
        yield item;
      } } finally { await stream.return?.(); eventGenerationEnded?.(); }
    },
  }));
  for (const name of ['api-session/added', 'api-session/status']) events.subscribe(owner, name, (...args) => {
    const value = { name, args }; deliveries.push(value); for (const observer of waiting) observer(value);
  });
  await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(Error('官方桌面事件代际未进入connected')), 4_000);
    lifecycle = connection.start({ onConnected: host => { clearTimeout(timeout); resolve(host); },
      onReconnectRequested: () => { clearTimeout(timeout); reject(Error('官方桌面事件代际失败并进入自动重试')); } });
  });
  assert.equal(connection.state.getSnapshot(), 'connected');
  assert.equal(connection.generation.getSnapshot().host.home, '/phone-capabilities');
  stage = '官方SessionControl投影契约';
  const control = await gateway.open('session/control', { args: {} }, AbortSignal.timeout(5_000));
  const controlIterator = control[Symbol.asyncIterator]();
  try {
    const baseline = await controlIterator.next();
    assert.equal(baseline.done, false);
    const schema = sessionContract.descriptors.find(item => item.namespace === 'session' && item.method === 'control').result.create();
    // 旧数组不能冒充按 sessionId 索引的投影映射，使用官方生成的真实结果解析器锁住该缺陷。
    assert.throws(() => schema.parse({ type: 'baseline', value: { projections: [] } }));
    const parsed = schema.parse(baseline.value);
    assert.ok(parsed.value.projections['control-bus']);
  } finally { await controlIterator.return?.(); }
  const remote = { client, features };
  stage = '已安装0.6.11运行时全链路验证';
  let fullChainRuntimeVerification;
  let discoveryClient;
  if (installedRuntime !== undefined) {
    const chain = await installedRuntimeFullChainVerifier(installedRuntime, client, target, features, rpcTrace,
      { origin, identity, tokens });
    fullChainRuntimeVerification = chain.verification;
    discoveryRuntime = discoveryClient = chain.instance;
  } else {
    discoveryClient = {
      devices: signal => listHostDevices(tokens.accessToken, signal),
      discoverToolWorkspaces: async (targetDeviceId, signal) => {
        assert.equal(targetDeviceId, hostId, '固定源码工作区发现收到错误 Host');
        const workspaces = [], unavailable = [];
        if (features.remoteGateway) {
          try {
            for (const row of await readRemoteWorkspaceBaseline(new RemoteTypertGateway(client), signal)) {
              workspaces.push({ backend: 'harness', ...row });
            }
          } catch {
            signal.throwIfAborted();
            unavailable.push({ backend: 'harness', code: 'BACKEND_UNAVAILABLE' });
          }
        }
        return { workspaces, unavailable };
      },
    };
  }
  const discoveryTools = remoteDiscoveryTools(() => discoveryClient);
  const listHostsTool = discoveryTools.find(tool => tool.name === 'remote_list_hosts');
  const listWorkspacesTool = discoveryTools.find(tool => tool.name === 'remote_list_workspaces');
  assert.ok(listHostsTool && listWorkspacesTool, '固定上游未注册桌面发现工具');
  const discoveryTraceStart = rpcTrace.length;
  stage = '官方桌面remote_list_hosts入口';
  const discoveredHosts = await listHostsTool.execute({}, { signal: AbortSignal.timeout(10_000) });
  assert.deepEqual(Object.keys(discoveredHosts), ['hosts']);
  assert.equal(discoveredHosts.hosts.length, 1, '固定服务应只返回一个在线 Host');
  assert.equal(new Set(discoveredHosts.hosts.map(item => item.hostId)).size, discoveredHosts.hosts.length, '官方 Host 发现返回重复 hostId');
  const officialHost = discoveredHosts.hosts[0];
  assert.deepEqual(officialHost, { hostId, name: descriptor.name, platform: descriptor.platform });
  stage = '官方桌面remote_list_workspaces入口';
  const discoveredWorkspaces = await listWorkspacesTool.execute({ hostId }, { signal: AbortSignal.timeout(10_000) });
  assert.deepEqual(Object.keys(discoveredWorkspaces), ['hostId', 'workspaces', 'unavailable']);
  assert.equal(discoveredWorkspaces.hostId, hostId);
  assert.deepEqual(discoveredWorkspaces.unavailable, []);
  assert.equal(new Set(discoveredWorkspaces.workspaces.map(item => `${item.backend}:${item.workspaceId}`)).size,
    discoveredWorkspaces.workspaces.length, '官方工作区发现返回重复 backend/workspaceId');
  const officialWorkspace = discoveredWorkspaces.workspaces.find(item => item.backend === 'harness' && item.workspaceId === 'phone-capabilities');
  assert.ok(officialWorkspace, '官方工作区发现未返回 phone-capabilities');
  assert.equal(officialWorkspace.path, 'phone-capabilities');
  assert.ok(officialWorkspace.title.length > 0, '官方工作区标题为空');
  assert.equal(discoveredWorkspaces.workspaces.length, 1, '固定手机 Host 应只返回一个工作区');
  const discoveryTrace = rpcTrace.slice(discoveryTraceStart);
  assert.ok(discoveryTrace.some(item => item.endpoint === 'workspace/follow'), 'remote_list_workspaces 必须读取 workspace/follow 基线');
  assertNoFileWorkspaceRpc(discoveryTrace, 'remote_list_workspaces');
  assert.equal(connection.state.getSnapshot(), 'connected');
  assert.equal(client.getStats().connected, true, '发现期间不得替换控制握手');
  const tools = new RemoteSessionTools(async (_host, signal, query) => query(remote, signal));
  const signal = AbortSignal.timeout(10_000);
  const workspace = { hostId, backend: 'harness', workspaceId: 'phone-capabilities' };
  stage = 'Typert幂等打开手机虚拟工作区';
  const openTraceStart = rpcTrace.length;
  const openedFirst = await gateway.invoke({ namespace: 'workspace', method: 'create', args: { request: { path: 'phone-capabilities' } }, signal });
  const openedSecond = await gateway.invoke({ namespace: 'workspace', method: 'create', args: { request: { path: 'phone-capabilities' } }, signal });
  assert.equal(openedFirst?.created, false, 'workspace/create 幂等打开手机虚拟工作区必须返回 created:false');
  assert.equal(openedFirst?.workspace?.workspaceId, 'phone-capabilities');
  assert.equal(openedFirst?.workspace?.path, 'phone-capabilities');
  assert.deepEqual(openedFirst, openedSecond, '重复 workspace/create 必须返回同一共享手机工作区记录');
  const openTrace = rpcTrace.slice(openTraceStart);
  assert.equal(openTrace.filter(item => item.endpoint === 'workspace/create').length, 2);
  assert.equal(openTrace.filter(item => item.endpoint === 'session/create').length, 0, 'workspace/create 不得隐式创建任务');
  const rejectedOpen = await gateway.dispatch('workspace/create', { args: { request: { path: 'other-workspace' } } }, signal);
  assert.equal(rejectedOpen.ok, false, '非手机虚拟路径必须被 workspace/create 拒绝');
  assert.equal(rejectedOpen.error?.code, 'CONTROL_WORKSPACE_NOT_FOUND');
  stage = 'Typert工作区与会话目录';
  const listing = await tools.run('remote_list_sessions', workspace, signal);
  assert.ok(listing.sessions.some(item => item.sessionId === 'control-bus'));
  stage = 'Typert创建任务与能力请求';
  const createTraceStart = rpcTrace.length;
  const created = await tools.run('remote_create_session', { ...workspace, operationId: 'interop-create-00000001' }, signal);
  const secondCreated = await tools.run('remote_create_session', { ...workspace, operationId: 'interop-create-00000002' }, signal);
  const createTrace = rpcTrace.slice(createTraceStart);
  assert.ok(createTrace.some(item => item.endpoint === 'workspace/follow'), 'remote_create_session 应先验证 workspace/follow 基线');
  assert.equal(createTrace.filter(item => item.endpoint === 'session/create').length, 2, '两次独立 remote_create_session 必须各自调用 session/create');
  assertNoFileWorkspaceRpc(createTrace, 'remote_create_session');
  assert.equal(created.status, 'accepted');
  assert.equal(secondCreated.status, 'accepted');
  assert.notEqual(created.sessionId, secondCreated.sessionId, '独立任务创建必须返回不同 sessionId');
  assert.notEqual(created.sessionId, 'control-bus');
  assert.notEqual(secondCreated.sessionId, 'control-bus');
  await waitEvent(item => item.name === 'api-session/added' && item.args[0]?.sessionId === created.sessionId);
  const requestId = 'interop-capabilities-00000001';
  const sent = await tools.run('remote_send_message', { ...workspace, sessionId: created.sessionId, operationId: requestId,
    message: JSON.stringify({ request_id: requestId, op: 'phone.capabilities', args: {} }) }, signal);
  assert.equal(sent.status, 'accepted');
  stage = 'Typert读取请求回执';
  await tools.run('remote_wait_sessions', { targets: [{ ...workspace, sessionId: created.sessionId }], timeoutMs: 2_000 }, signal);
  const history = await tools.run('remote_read_session', { ...workspace, sessionId: created.sessionId }, signal);
  assert.equal(history.status, 'idle');
  const capabilityTerminal = businessTerminal(history.records, requestId);
  assert.equal(capabilityTerminal?.state, 'completed');
  assert.equal(capabilityTerminal?.execution?.status, 'succeeded');
  stage = '官方桌面Prompt携带时区元数据';
  assert.equal(Intl.DateTimeFormat().resolvedOptions().timeZone, expectedClientTimeZone);
  const desktop = new HarnessAlphaClient(client, {
    clientVersion: descriptor.clientVersion,
    ...(descriptor.harnessVersion === undefined ? {} : { harnessVersion: descriptor.harnessVersion }),
    sessionFormat: features.sessionFormat,
    capabilities: features.capabilities,
  });
  const desktopOpened = await desktop.workspaceCreate('phone-capabilities');
  assert.equal(desktopOpened.created, false, 'HarnessAlphaClient.workspaceCreate 必须返回 created:false');
  assert.equal(desktopOpened.workspace.workspaceId, 'phone-capabilities');
  const timeZoneRequest = 'interop-timezone-0000001';
  await desktop.sessionPrompt(created.sessionId, JSON.stringify({ request_id: timeZoneRequest,
    op: 'phone.capabilities', args: {} }), timeZoneRequest);
  const timeZoneWait = await tools.run('remote_wait_sessions', {
    targets: [{ ...workspace, sessionId: created.sessionId }], timeoutMs: 2_000,
  }, signal);
  assert.equal(timeZoneWait.sessions[0].status, 'idle');
  const timeZoneHistory = await tools.run('remote_read_session', { ...workspace, sessionId: created.sessionId }, signal);
  const timeZoneTerminal = businessTerminal(timeZoneHistory.records, timeZoneRequest);
  assert.equal(timeZoneTerminal?.state, 'completed');
  assert.equal(timeZoneTerminal?.execution?.status, 'succeeded');
  stage = '官方事件消费者持续观察真实执行状态';
  const runningRequest = 'interop-execute-00000001';
  const running = await tools.run('remote_send_message', { ...workspace, sessionId: created.sessionId, operationId: runningRequest,
    message: JSON.stringify({ request_id: runningRequest, op: 'ui.dump_tree', args: {} }) }, signal);
  assert.equal(running.status, 'accepted');
  await waitEvent(item => item.name === 'api-session/status' && item.args[0] === created.sessionId && item.args[1] === true);
  await client.rpc('probe.release', {});
  await waitEvent(item => item.name === 'api-session/status' && item.args[0] === created.sessionId && item.args[1] === false);
  stage = 'Typert读取真实执行终态';
  const runningHistory = await tools.run('remote_read_session', { ...workspace, sessionId: created.sessionId }, signal);
  const runningTerminal = businessTerminal(runningHistory.records, runningRequest);
  assert.equal(runningTerminal?.state, 'completed');
  assert.equal(runningTerminal?.execution?.status, 'succeeded');
  assert.equal(connection.state.getSnapshot(), 'connected');
  stage = 'Typert经control-bus核验原请求回执';
  const statusQueryId = 'interop-status-00000001';
  const statusSent = await tools.run('remote_send_message', { ...workspace, sessionId: 'control-bus', operationId: statusQueryId,
    message: JSON.stringify({ request_id: statusQueryId, op: 'request.status', args: { targetRequestId: runningRequest, targetTaskSessionId: created.sessionId } }) }, signal);
  assert.equal(statusSent.status, 'accepted');
  const busHistory = await tools.run('remote_read_session', { ...workspace, sessionId: 'control-bus' }, signal);
  const statusTerminal = businessTerminal(busHistory.records, statusQueryId);
  assert.equal(statusTerminal?.request_id, statusQueryId);
  assert.equal(statusTerminal?.taskSessionId, 'control-bus');
  assert.equal(statusTerminal?.state, 'completed');
  assert.equal(statusTerminal?.result?.request_id, runningRequest);
  assert.equal(statusTerminal?.result?.taskSessionId, created.sessionId);
  assert.equal(statusTerminal?.result?.state, 'completed');
  assert.equal(statusTerminal?.result?.execution?.status, 'succeeded');
  assert.equal(statusTerminal?.result?.resultAvailable, true);
  stage = '真实事件回答与订阅关闭';
  const answered = await gateway.dispatch('$events/result', { args: { clientId: eventsClientId, eventId: 'unknown',
    outcome: { kind: 'rejected', error: { name: 'Error', message: '', code: '' } } } }, signal);
  assert.equal(answered.ok, true);
  const generationEnded = new Promise(resolve => { eventGenerationEnded = resolve; });
  lifecycle.stop(); await events.dispose(); await generationEnded;
  const stale = await gateway.dispatch('$events/result', { args: { clientId: eventsClientId, eventId: 'unknown', outcome: { kind: 'next' } } }, signal);
  assert.equal(stale.ok, false);
  console.log(JSON.stringify({ status: 'PASS', upstream: releaseCommit, release: releaseCommit, hostVersion: descriptor.clientVersion,
    transport: client.getStats().mode, sessionFormat: features.sessionFormat, workspace: workspace.workspaceId,
    capabilities: features.capabilities, harnessVersion: descriptor.harnessVersion ?? null,
    discoveryRuntime: installedRuntime === undefined ? 'fixed-source-adapter' : 'installed-0.6.11', runtimeVerification: installedRuntimeVerification ?? null, fullChainRuntimeVerification: fullChainRuntimeVerification ?? null,
    desktopHosts: discoveredHosts.hosts.length, desktopWorkspaces: discoveredWorkspaces.workspaces.length,
    workspaceDiscoveryRpc: 'workspace/follow', createSessionRpc: 'session/create', forbiddenFileWorkspaceRpcs: [],
    directoryDiscovered: true, presenceOnline: presence.online, clientTimeZone: expectedClientTimeZone }));
} catch (error) {
  console.error(JSON.stringify({ status: 'FAIL', stage, code: error.code ?? error.name, message: error.message }));
  process.exitCode = 1;
} finally { await discoveryRuntime?.close(); lifecycle?.stop(); await events?.dispose(); await client.close(); }
