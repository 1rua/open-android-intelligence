import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { isolatedRpc } from './isolated-rpc.mjs';
import { pathToFileURL } from 'node:url';
import { remoteVersion } from './upstream-modules.mjs';

const installedRuntimeEntry = process.env.OAI_DSH_REMOTE_ENTRY;
const requireInstalledDiscovery = process.env.OAI_REQUIRE_INSTALLED_DISCOVERY === '1';
export const installedRuntime = installedRuntimeEntry === undefined ? undefined : await (async () => {
  const entryUrl = pathToFileURL(installedRuntimeEntry);
  const packageJson = JSON.parse(await readFile(new URL('../package.json', entryUrl), 'utf8'));
  assert.equal(packageJson.name, 'ds-harness-remote');
  assert.equal(packageJson.version, remoteVersion, '仅允许复用已安装的 0.6.11 官方运行时');
  const runtime = await import(entryUrl.href);
  assert.equal(typeof runtime.ClientModeRuntime, 'function', '已安装包缺少原生 ClientModeRuntime');
  assert.equal(typeof runtime.ClientServerApi, 'function', '已安装包缺少原生 ClientServerApi');
  return runtime;
})();
// 固定版本验证器：直接运行已安装 v0.6.11 的真实 ClientModeRuntime 方法。
// 必须使用安装版的场合明确拒绝降级为源码适配器。
if (requireInstalledDiscovery) assert.ok(installedRuntime, '本次验收要求运行已安装的 0.6.11 官方发现函数');
// 原生发现与工作区操作共用同一运行时。凭据只来自本次临时 Server 注册，信任记录只保留在内存。
async function createVerifierClientRuntime(runtime, target, client, features, registration) {
  const origin = registration?.origin ?? 'http://127.0.0.1:9';
  const identity = registration?.identity ?? { deviceId: 'isolated-client', name: 'isolated-client' };
  const config = runtime.resolveConfig({ role: 'client', serverUrl: origin, hostControl: { enabled: false } });
  const store = {
    async load(serverUrl, deviceId) {
      assert.equal(serverUrl, origin);
      assert.equal(deviceId, identity.deviceId);
      return registration?.tokens;
    },
    async withRefreshLock(operation) { return operation(); },
  };
  const server = new runtime.ClientServerApi(config.serverUrl, store, fetch);
  const peers = new Map();
  const identities = {
    async loadOrCreate() { return identity; },
    trustedPeer: id => peers.get(id),
    async trustPeer(peer) {
      assert.equal(peer.deviceId, target.deviceId, '授权设备应与握手对象一致');
      assert.equal(peer.membershipId, target.membershipId, '授权成员关系应与握手对象一致');
      assert.equal(peer.publicKey, target.publicKey, '授权公钥应与握手对象一致');
      peers.set(peer.deviceId, peer);
      return peer;
    },
  };
  const localGateway = {
    async invoke() { throw new Error('运行时验证不应调用本地 Gateway'); },
    async dispatchRpc() { throw new Error('运行时验证不应调用本地 Gateway'); },
    async openWireStream() { throw new Error('运行时验证不应打开本地流'); },
    failure() { return { code: 'internal', message: '', details: {} }; },
  };
  const logger = { debug() {}, info() {}, warn() {}, error() {} };
  const host = { localHarnessVersion: () => '0.2.2-rc.1', hostStatus: () => ({ pairingHostOnly: false, deviceId: 'isolated-host' }) };
  const instance = new runtime.ClientModeRuntime(config, identities, server, localGateway, logger, host);
  await instance.start();
  instance.connected = { target, client, transport: {}, features, progressRunId: 0 };
  return instance;
}

async function verifyWorkspaceOpenAndSessionCreate(runtime, instance, targetDeviceId, trace, signal, opPrefix, label) {
  const openTraceStart = trace.length;
  const first = await runtime.ClientModeRuntime.prototype.handleControl.call(instance, 'workspace.open',
    { targetDeviceId, path: 'phone-capabilities' }, signal);
  const second = await runtime.ClientModeRuntime.prototype.handleControl.call(instance, 'workspace.open',
    { targetDeviceId, path: 'phone-capabilities' }, signal);
  assert.equal(first.ok, true, `${label} workspace.open 失败：${JSON.stringify(first)}`);
  assert.equal(second.ok, true, `${label}重复 workspace.open 失败：${JSON.stringify(second)}`);
  assert.deepEqual(first.value.workspace, second.value.workspace, `${label}重复打开同一工作区必须返回同一记录`);
  assert.equal(first.value.workspace.workspace.workspaceId, 'phone-capabilities');
  assert.equal(first.value.workspace.created, false, `${label}打开已有虚拟工作区必须返回 created:false`);
  const openCalls = trace.slice(openTraceStart);
  assert.equal(openCalls.filter(item => item.endpoint === 'workspace/create').length, 2, `${label} workspace.open 必须两次调用 workspace/create`);
  assert.equal(openCalls.filter(item => item.endpoint === 'session/create').length, 0, `${label}打开工作区不得创建任务`);

  const wrong = await runtime.ClientModeRuntime.prototype.handleControl.call(instance, 'workspace.open',
    { targetDeviceId, path: 'other-workspace' }, signal);
  assert.equal(wrong.ok, false, `${label}错误工作区路径必须拒绝`);
  assert.equal(wrong.error.details.remoteCode, 'CONTROL_WORKSPACE_NOT_FOUND');

  const workspace = { hostId: targetDeviceId, backend: 'harness', workspaceId: 'phone-capabilities' };
  const createTraceStart = trace.length;
  const firstCreate = await instance.runSessionTool('remote_create_session', { ...workspace, operationId: `${opPrefix}-create-000001` }, signal);
  const secondCreate = await instance.runSessionTool('remote_create_session', { ...workspace, operationId: `${opPrefix}-create-000002` }, signal);
  assert.equal(firstCreate.status, 'accepted');
  assert.equal(secondCreate.status, 'accepted');
  assert.notEqual(firstCreate.sessionId, secondCreate.sessionId, `${label}独立 session/create 必须返回不同任务 ID`);
  const sessionCreateCalls = trace.slice(createTraceStart).filter(item => item.endpoint === 'session/create').length;
  assert.equal(sessionCreateCalls, 2, `${label}两次独立创建必须各自调用 session/create`);

  const scopeTraceStart = trace.length;
  await assert.rejects(instance.runSessionTool('remote_create_session',
    { ...workspace, workspaceId: 'other-workspace', operationId: `${opPrefix}-scope-0000001` }, signal), /REMOTE_PREFLIGHT_FAILED/u);
  assert.ok(trace.slice(scopeTraceStart).every(item => item.endpoint !== 'session/create'), `${label}错误工作区不得进入 session/create`);
  return { sessionCreateCalls };
}

async function installedRuntimeVerifier(runtime) {
  const source = runtime.ClientModeRuntime.prototype.handleControl.toString();
  assert.match(source, /this\.control\.handleControl\(endpoint, payload, signal\)/u, '已安装 ClientModeRuntime.handleControl 必须委托真实 ClientControl');
  assert.equal(typeof runtime.resolveConfig, 'function', '已安装包缺少 resolveConfig');
  assert.equal(typeof runtime.ClientServerApi, 'function', '已安装包缺少 ClientServerApi');

  const { trace, client, oversizedId, publishArtifact } = isolatedRpc();
  const instance = await createVerifierClientRuntime(runtime, {
    deviceId: 'phone', name: '隔离手机', platform: 'linux', publicKey: 'isolated-key',
    fingerprint: 'isolated-fingerprint', trustedAt: 0, membershipId: 'isolated-membership',
  }, client, {
    commandList: true, fileViewer: false, terminal: false, remoteGateway: true, sessionFormat: 3,
    codex: false, cursor: false, antigravity: false, opencode: false, pluginRoute: false,
  });
  const signal = AbortSignal.timeout(2_000);
  const { sessionCreateCalls } = await verifyWorkspaceOpenAndSessionCreate(runtime, instance, 'phone', trace, signal, 'verify', '固定');

  // 仅安装版探针使用桥，默认固定源码互通只需要自己的 Node 依赖。
  const { PhoneMcpBridge } = await import('../../integrations/oai-android-mcp/src/bridge.mjs');
  const verifyBridge = new PhoneMcpBridge(instance, { snapshot: async () => 'verify-epoch' });
  try {
    await verifyRetiredTask(verifyBridge, trace, signal);
    publishArtifact();
    await verifyArtifact(verifyBridge, trace, signal, oversizedId);
    await instance.handleControl('mode.set', { mode: 'local' }, signal);
  } finally {
    verifyBridge.close();
    await instance.close();
  }
  return { workspacePath: 'workspace/open->workspace/create', workspaceOpenCalls: 2, sessionCreateCalls,
    workspaceScopeRejected: true, distinctSessions: true, retiredTaskFallbackVerified: true, inMemoryResultArtifactVerified: true, isolatedConnectionFacts: true };
}

// 工作区仅含控制总线时，正式版先确认任务已退役，再向总线查询终态。
async function verifyRetiredTask(verifyBridge, trace, signal) {
  const retiredStart = trace.length;
  const retiredReceipt = await verifyBridge.call('request_result', {
    hostId: 'phone', backend: 'harness', workspaceId: 'phone-capabilities',
    taskSessionId: 'retired-task-0611', targetRequestId: 'verify-retired-00001',
  }, signal);
  assert.equal(retiredReceipt.request_id, 'verify-retired-00001');
  assert.equal(retiredReceipt.taskSessionId, 'retired-task-0611');
  assert.equal(retiredReceipt.state, 'completed');
  assert.equal(retiredReceipt.resultAvailable, false);
  const retiredTrace = trace.slice(retiredStart);
  assert.ok(retiredTrace.some(item => item.endpoint === 'session/list'), '0.6.11 应先经 session/list 命中 SESSION_NOT_IN_WORKSPACE');
  assert.ok(retiredTrace.some(item => item.endpoint === 'session/prompt'), '0.6.11 命中 SESSION_NOT_IN_WORKSPACE 后必须回查 control-bus request.status');
}

// 长回执经过正式版文件接口在内存读取，不写入用户下载目录。
async function verifyArtifact(verifyBridge, trace, signal, oversizedId) {
  const artifactStart = trace.length;
  const loadedLong = await verifyBridge.call('request_result', {
    hostId: 'phone', backend: 'harness', workspaceId: 'phone-capabilities',
    taskSessionId: 'active-artifact-task', targetRequestId: oversizedId,
  }, signal);
  assert.equal(loadedLong.result.snapshotId, 'snap-0611');
  assert.equal(loadedLong.result.payload.length, 20_000);
  const artifactTrace = trace.slice(artifactStart);
  assert.ok(artifactTrace.some(item => item.endpoint === 'workspaceFiles/stat'), '0.6.11 内存长回执必须走 workspaceFiles/stat');
  assert.ok(artifactTrace.some(item => item.endpoint === 'workspaceFiles/readBytes'), '0.6.11 内存长回执必须走 workspaceFiles/readBytes');
}

export const installedRuntimeVerification = installedRuntime === undefined ? undefined : await installedRuntimeVerifier(installedRuntime);

// 完整联测中的同一入口验证：固定 v0.6.11 运行时直接连接真实隔离 Server/Android Host，
// 只追踪调用，不改写原 Client、Noise、门面或响应。
export async function installedRuntimeFullChainVerifier(runtime, baseClient, baseTarget, features, trace, registration) {
  const runtimeClient = {
    getStats: () => baseClient.getStats(),
    onEvent: handler => baseClient.onEvent(handler),
    onClose: handler => baseClient.onClose(handler),
    close: async () => {},
    // baseClient.rpc 已在主链路记账到 rpcTrace，这里只透传，避免双记账。
    rpc: async (route, payload, signal, options) => baseClient.rpc(route, payload, signal, options),
  };
  const instance = await createVerifierClientRuntime(runtime, baseTarget, runtimeClient, features, registration);
  await verifyWorkspaceOpenAndSessionCreate(runtime, instance, baseTarget.deviceId, trace, AbortSignal.timeout(10_000), 'real', '真实');
  return { instance, verification: { workspaceOpenCalls: 2, workspaceCreateRpc: 2, openedBeforeSessionCreate: true, scopeRejected: true,
    distinctSessionCreate: true, realAndroidFacade: true } };
}
if (process.env.OAI_RUNTIME_VERIFY_ONLY === '1') {
  assert.ok(installedRuntimeVerification, '验证模式必须提供已安装的 0.6.11 运行时');
  await new Promise(resolve => process.stdout.write(`${JSON.stringify({ status: 'PASS', runtime: '0.6.11', runtimeVerification: installedRuntimeVerification })}\n`, resolve));
  process.exit(0);
}
