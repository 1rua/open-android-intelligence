import { randomUUID } from 'node:crypto';
import { mkdir, writeFile, rename, chmod } from 'node:fs/promises';
import { dirname, isAbsolute, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { PhoneMcpBridge, registerPhoneMcpRoute } from './src/bridge.mjs';
import { installPhoneToolConnectionGuard, invalidatePhoneToolAuthority } from './src/phone-tool-connection.mjs';

export const name = 'oai-android-mcp';
export const inject = ['dsHarnessRemoteClient', 'connection', 'webServer'];

const HOST_AUTHORIZATION_ERRORS = new Set([
  'ACCOUNT_AUTH_REQUIRED', 'AUTH_REQUIRED', 'AUTH_INVALID', 'TOKEN_EXPIRED', 'DEVICE_REVOKED', 'DEVICE_OWNERSHIP_REQUIRED',
]);

function abortError(signal) {
  return signal?.reason instanceof Error ? signal.reason : Object.assign(new Error('BRIDGE_REQUEST_ABORTED'), { name: 'AbortError' });
}

function authoritySnapshot(runtime) {
  if (!runtime || typeof runtime.status !== 'function') throw new Error('BRIDGE_RUNTIME_UNAVAILABLE');
  let status;
  try { status = runtime.status(); } catch { throw new Error('BRIDGE_AUTHORITY_UNAVAILABLE'); }
  if (!status || status.identityReady !== true || status.available !== true || status.clientAuthRequired === true) throw new Error('BRIDGE_AUTHORITY_UNAVAILABLE');
  if (typeof status.serverUrl !== 'string' || !status.serverUrl || typeof status.deviceId !== 'string' || !status.deviceId) throw new Error('BRIDGE_AUTHORITY_UNAVAILABLE');
  // 与上游 ds-harness-remote@v0.6.11 client-runtime.ts:745 对齐：仅在配对受限或 Host 终态鉴权错误时阻断，不因本机 Host 暂态网络错误误杀健康 Client 桥。
  if (status.host && (status.host.pairingHostOnly === true || status.host.accountRequired === true || HOST_AUTHORIZATION_ERRORS.has(status.host.error))) {
    throw new Error('BRIDGE_AUTHORITY_UNAVAILABLE');
  }
  const hostDeviceId = typeof status.host?.deviceId === 'string' && status.host.deviceId.length > 0 ? status.host.deviceId : null;
  const hostAccount = typeof status.host?.account === 'string' && status.host.account.length > 0 ? status.host.account : null;
  return {
    core: JSON.stringify([status.serverUrl, status.deviceId]),
    hostDeviceId,
    hostAccount,
  };
}

const configuredClientObservers = new WeakMap();

function clientAuthorizationScope(api) {
  if (api?.role !== 'client' || typeof api.baseUrl !== 'string' || typeof api.store?.path !== 'string') return undefined;
  return JSON.stringify([api.baseUrl, api.store.path]);
}

/** 固定 DSH 0.6.11 用新的 ClientServerApi 处理设置页授权；凭据续期不调用 saveTokens。 */
function observeConfiguredClientAuthorization(server, revoke) {
  const scope = clientAuthorizationScope(server);
  const prototype = scope === undefined ? undefined : Object.getPrototypeOf(server);
  const methods = ['authorizeWithAccount', 'saveTokens'];
  if (!prototype || methods.some(key => typeof prototype[key] !== 'function')) {
    throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED');
  }
  let scopes = configuredClientObservers.get(prototype);
  if (!scopes) {
    scopes = new Map();
    const restoreMethods = [];
    const restore = () => {
      for (const restoreMethod of restoreMethods) restoreMethod();
      configuredClientObservers.delete(prototype);
    };
    try {
      for (const key of methods) {
        const own = Object.getOwnPropertyDescriptor(prototype, key);
        const original = prototype[key];
        const wrapped = async function (...args) {
          const observed = scopes.get(clientAuthorizationScope(this));
          if (!observed) return original.apply(this, args);
          observed.pending++;
          try {
            const result = await original.apply(this, args);
            // 保存入口也覆盖启用桥前已发出、随后才收到授权响应的设置请求。
            if (key === 'saveTokens') {
              for (const listener of [...observed.listeners]) listener();
            }
            return result;
          } finally {
            observed.pending--;
            observed.detach();
          }
        };
        Object.defineProperty(prototype, key, { value: wrapped, configurable: true, writable: true, enumerable: own?.enumerable ?? false });
        restoreMethods.push(() => {
          if (prototype[key] !== wrapped) return;
          if (own) Object.defineProperty(prototype, key, own);
          else delete prototype[key];
        });
      }
    } catch (error) {
      restore();
      throw error;
    }
    configuredClientObservers.set(prototype, scopes);
    scopes.restore = restore;
  }
  let observed = scopes.get(scope);
  if (!observed) {
    observed = { pending: 0, listeners: new Set(), detach() {
      if (observed.pending > 0 || observed.listeners.size > 0 || scopes.get(scope) !== observed) return;
      scopes.delete(scope);
      if (scopes.size === 0) scopes.restore();
    } };
    scopes.set(scope, observed);
  }
  observed.listeners.add(revoke);
  return {
    get transitioning() { return observed.pending > 0; },
    dispose() { if (observed.listeners.delete(revoke)) observed.detach(); },
  };
}

const runtimeAuthObservers = new WeakMap();

/** 固定 DSH 0.6.11 的控制入口动态调用这些方法。每个 runtime 只挂一组包装。 */
function observeRuntimeAuthTransitions(runtime, revoke) {
  let entry = runtimeAuthObservers.get(runtime);
  if (!entry) {
    const listeners = new Set();
    const restoreMethods = [];
    entry = { pending: 0, listeners, detach };
    function detach() {
      if (entry.pending > 0 || listeners.size > 0) return;
      for (const restore of restoreMethods) restore();
      runtimeAuthObservers.delete(runtime);
    }
    function invalidate() {
      for (const listener of [...listeners]) listener();
    }
    try {
      for (const key of ['clearClientAuthorization', 'authorizeClientWithAccount', 'pollClientOAuthQrLogin']) {
        const original = runtime[key];
        if (typeof original !== 'function') throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED');
        const own = Object.getOwnPropertyDescriptor(runtime, key);
        const wrapped = async function (...args) {
          entry.pending++;
          try {
            // 注销一进入就吊销，登录期间暂停签发和调用，成功后再吊销上一代。
            if (key === 'clearClientAuthorization') invalidate();
            const result = await original.apply(this, args);
            if (key === 'authorizeClientWithAccount' || (key === 'pollClientOAuthQrLogin' && result?.status === 'complete')) invalidate();
            return result;
          } finally {
            entry.pending--;
            detach();
          }
        };
        Object.defineProperty(runtime, key, { value: wrapped, configurable: true, writable: true, enumerable: own?.enumerable ?? false });
        restoreMethods.push(() => {
          if (runtime[key] !== wrapped) return;
          if (own) Object.defineProperty(runtime, key, own);
          else delete runtime[key];
        });
      }
    } catch {
      detach();
      throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED');
    }
    runtimeAuthObservers.set(runtime, entry);
  }
  entry.listeners.add(revoke);
  return {
    get transitioning() { return entry.pending > 0; },
    dispose() { if (entry.listeners.delete(revoke)) entry.detach(); },
  };
}

/** 授权绑定当前注入的 runtime 与公开身份字段，不保存 token 或 Cookie。 */
export function createRuntimeAuthority(onRevoke) {
  let observation;
  let configuredClientObservation;
  let observedRuntime;
  let bound;
  let boundHostDeviceId = null;
  let boundHostAccount = null;
  let revoked = false;
  const dispose = () => {
    observation?.dispose();
    observation = undefined;
    configuredClientObservation?.dispose();
    configuredClientObservation = undefined;
  };
  const revoke = () => {
    if (revoked) return;
    revoked = true;
    dispose();
    onRevoke?.();
  };
  function checkTransition(signal) {
    if (signal?.aborted) throw abortError(signal);
    if (revoked) throw new Error('BRIDGE_AUTHORITY_CHANGED');
    if (observation?.transitioning || configuredClientObservation?.transitioning) throw new Error('BRIDGE_AUTHORITY_UNAVAILABLE');
  }
  function fail(error) {
    if (bound !== undefined) { revoke(); throw new Error('BRIDGE_AUTHORITY_CHANGED'); }
    throw error;
  }
  return {
    revoke,
    dispose,
    async snapshot(runtime, signal) {
      checkTransition(signal);
      if (observedRuntime !== undefined && runtime !== observedRuntime) {
        revoke();
        throw new Error('BRIDGE_AUTHORITY_CHANGED');
      }
      if (!runtime) throw new Error('BRIDGE_RUNTIME_UNAVAILABLE');
      if (typeof runtime.handleControl !== 'function') fail(new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED'));
      // 先观察登录变化，再读取异步凭据状态，避免把上一代的迟到结果用于签发。
      if (!observation) {
        observation = observeRuntimeAuthTransitions(runtime, revoke);
        try { configuredClientObservation = observeConfiguredClientAuthorization(runtime.server, revoke); }
        catch { dispose(); throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED'); }
        observedRuntime = runtime;
        checkTransition(signal);
      }
      let before;
      try { before = authoritySnapshot(runtime); }
      catch (error) { fail(error); }
      let result;
      try { result = await runtime.handleControl('client.authorization.status', {}, signal); }
      catch {
        checkTransition(signal);
        fail(new Error('BRIDGE_AUTHORITY_UNAVAILABLE'));
      }
      checkTransition(signal);
      if (result?.ok !== true || result.value?.hasCredentials !== true) fail(new Error('BRIDGE_AUTHORITY_UNAVAILABLE'));
      let after;
      try { after = authoritySnapshot(runtime); }
      catch (error) { fail(error); }
      if (after.core !== before.core || (bound !== undefined && after.core !== bound)
        || (before.hostDeviceId !== null && after.hostDeviceId !== null && after.hostDeviceId !== before.hostDeviceId)
        || (before.hostAccount !== null && after.hostAccount !== null && after.hostAccount !== before.hostAccount)) {
        revoke();
        throw new Error('BRIDGE_AUTHORITY_CHANGED');
      }
      const hostDeviceId = after.hostDeviceId ?? before.hostDeviceId;
      const hostAccount = after.hostAccount ?? before.hostAccount;
      // 允许 Host 信息懒加载，但已知身份不能切换。
      if ((hostDeviceId !== null && boundHostDeviceId !== null && hostDeviceId !== boundHostDeviceId)
        || (hostAccount !== null && boundHostAccount !== null && hostAccount !== boundHostAccount)) {
        revoke();
        throw new Error('BRIDGE_AUTHORITY_CHANGED');
      }
      boundHostDeviceId = hostDeviceId ?? boundHostDeviceId;
      boundHostAccount = hostAccount ?? boundHostAccount;
      bound = after.core;
      return bound;
    },
  };
}

/** Cordis 安装入口；所有服务均由现有 DSH 注入，插件不创建监听器或读取 Remote 密钥。 */
export async function apply(ctx, config) {
  if (!config || typeof config.privateConfigPath !== 'string' || !config.privateConfigPath) throw new Error('PRIVATE_MCP_CONFIG_PATH_REQUIRED');
  if (!isAbsolute(config.privateConfigPath)) throw new Error('PRIVATE_MCP_CONFIG_PATH_ABSOLUTE_REQUIRED');
  const webServer = ctx.get('webServer');
  const connection = ctx.get('connection');
  if (!webServer || !connection) throw new Error('DSH_WEB_SERVICES_REQUIRED');
  if (!Number.isInteger(webServer.port) || webServer.port < 1 || webServer.port > 65535) throw new Error('DSH_WEB_SERVER_PORT_UNAVAILABLE');
  // Cordis effect 返回可等待的释放函数，显式等待初始化才会报告真实启用状态。
  await ctx.effect(async () => {
    let registration;
    let releasePhoneToolGuard;
    let guardedRuntime;
    const authority = createRuntimeAuthority(() => {
      if (guardedRuntime) invalidatePhoneToolAuthority(guardedRuntime);
      void registration?.revoke().catch(() => console.warn('[oai-android-mcp] BRIDGE_ROUTE_DISPOSE_FAILED：旧授权已吊销，移除本机路由失败。'));
    });
    const bridge = new PhoneMcpBridge(() => ctx.get('dsHarnessRemoteClient'), authority);
    try {
      await bridge.bind();
      guardedRuntime = ctx.get('dsHarnessRemoteClient');
      releasePhoneToolGuard = installPhoneToolConnectionGuard(guardedRuntime);
      registration = registerPhoneMcpRoute({ webServer, connection, bridge });
      const directory = dirname(config.privateConfigPath);
      await mkdir(directory, { recursive: true, mode: 0o700 });
      await chmod(directory, 0o700);
      const temporary = join(directory, `.oai-mcp-${process.pid}-${randomUUID()}.tmp`);
      const bridgeScript = fileURLToPath(new URL('./src/stdio.mjs', import.meta.url));
      await writeFile(temporary, JSON.stringify({ mcpServers: { 'oai-android': { command: process.execPath,
        args: [bridgeScript], env: {
          OAI_ANDROID_BRIDGE_URL: registration.origin, OAI_ANDROID_BRIDGE_BEARER: registration.bearer,
        } } } }, null, 2), { mode: 0o600, flag: 'wx' });
      await chmod(temporary, 0o600);
      // 发布前后复核同一登录代次。注销回调也会同步关闭路由，使任何迟到文件中的凭据失效。
      await bridge.bind();
      await rename(temporary, config.privateConfigPath);
      await bridge.bind();
    } catch (error) {
      releasePhoneToolGuard?.();
      authority.dispose();
      if (registration) await registration.close();
      throw error;
    }
    return async () => {
      releasePhoneToolGuard();
      authority.dispose();
      await registration.close();
    };
  });
}
