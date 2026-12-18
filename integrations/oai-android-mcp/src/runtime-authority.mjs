import { replaceRuntimeMethod } from './runtime-methods.mjs';

const HOST_AUTHORIZATION_ERRORS = new Set([
  'ACCOUNT_AUTH_REQUIRED', 'AUTH_REQUIRED', 'AUTH_INVALID', 'TOKEN_EXPIRED', 'DEVICE_REVOKED', 'DEVICE_OWNERSHIP_REQUIRED',
]);

const configuredClientObservers = new WeakMap();
const runtimeAuthObservers = new WeakMap();

function abortError(signal) {
  return signal?.reason instanceof Error ? signal.reason : Object.assign(new Error('BRIDGE_REQUEST_ABORTED'), { name: 'AbortError' });
}

function identity(value) {
  return typeof value === 'string' && value.length > 0 ? value : null;
}

function hostRestricted(host) {
  // 本机 Host 的网络暂态错误不会使仍有凭据的 Client 失效。
  return host && (host.pairingHostOnly === true || host.accountRequired === true || HOST_AUTHORIZATION_ERRORS.has(host.error));
}

function ready(status) {
  return status && status.identityReady === true && status.available === true && status.clientAuthRequired !== true;
}

function authoritySnapshot(runtime) {
  if (!runtime || typeof runtime.status !== 'function') throw new Error('BRIDGE_RUNTIME_UNAVAILABLE');
  let status;
  try { status = runtime.status(); } catch { throw new Error('BRIDGE_AUTHORITY_UNAVAILABLE'); }
  if (!ready(status) || !identity(status.serverUrl) || !identity(status.deviceId) || hostRestricted(status.host)) {
    throw new Error('BRIDGE_AUTHORITY_UNAVAILABLE');
  }
  return {
    core: JSON.stringify([status.serverUrl, status.deviceId]),
    hostDeviceId: identity(status.host?.deviceId),
    hostAccount: identity(status.host?.account),
  };
}

function clientAuthorizationScope(api) {
  if (api?.role !== 'client' || typeof api.baseUrl !== 'string' || typeof api.store?.path !== 'string') return undefined;
  return JSON.stringify([api.baseUrl, api.store.path]);
}

function listen(observed, revoke) {
  observed.listeners.add(revoke);
  return {
    get transitioning() { return observed.pending > 0; },
    dispose() { if (observed.listeners.delete(revoke)) observed.detach(); },
  };
}

function invalidate(observed) {
  for (const listener of [...observed.listeners]) listener();
}

function observeMethods(target, keys, resolve) {
  const restoreMethods = [];
  const restore = () => { for (const restoreMethod of restoreMethods) restoreMethod(); };
  try {
    for (const key of keys) {
      const original = target[key];
      if (typeof original !== 'function') throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED');
      const wrapped = async function (...args) {
        const observed = resolve(this);
        if (!observed) return original.apply(this, args);
        observed.pending++;
        try {
          // 注销立即吊销，登录在完成时吊销。保存入口覆盖桥启用前已发出的设置请求。
          if (key === 'clearClientAuthorization') invalidate(observed);
          const result = await original.apply(this, args);
          if (key === 'saveTokens' || key === 'authorizeClientWithAccount'
            || (key === 'pollClientOAuthQrLogin' && result?.status === 'complete')) invalidate(observed);
          return result;
        } finally {
          observed.pending--;
          observed.detach();
        }
      };
      restoreMethods.push(replaceRuntimeMethod(target, key, wrapped));
    }
  } catch {
    restore();
    throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED');
  }
  return restore;
}

/** 设置页会创建新的 ClientServerApi，按服务地址与凭据存储路径区分授权范围。 */
function observeConfiguredClientAuthorization(server, revoke) {
  const scope = clientAuthorizationScope(server);
  const prototype = scope === undefined ? undefined : Object.getPrototypeOf(server);
  if (!prototype) throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED');
  const methods = ['authorizeWithAccount', 'saveTokens'];
  if (methods.some(key => typeof prototype[key] !== 'function')) throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED');
  let scopes = configuredClientObservers.get(prototype);
  if (!scopes) {
    scopes = new Map();
    scopes.restore = observeMethods(prototype, methods, api => scopes.get(clientAuthorizationScope(api)));
    configuredClientObservers.set(prototype, scopes);
  }
  let observed = scopes.get(scope);
  if (!observed) {
    observed = { pending: 0, listeners: new Set(), detach() {
      if (observed.pending > 0 || observed.listeners.size > 0 || scopes.get(scope) !== observed) return;
      scopes.delete(scope);
      if (scopes.size === 0) {
        scopes.restore();
        configuredClientObservers.delete(prototype);
      }
    } };
    scopes.set(scope, observed);
  }
  return listen(observed, revoke);
}

function observeRuntimeAuthTransitions(runtime, revoke) {
  let entry = runtimeAuthObservers.get(runtime);
  if (!entry) {
    const keys = ['clearClientAuthorization', 'authorizeClientWithAccount', 'pollClientOAuthQrLogin'];
    entry = { pending: 0, listeners: new Set(), detach() {
      if (entry.pending > 0 || entry.listeners.size > 0) return;
      restore();
      runtimeAuthObservers.delete(runtime);
    } };
    const restore = observeMethods(runtime, keys, () => entry);
    runtimeAuthObservers.set(runtime, entry);
  }
  return listen(entry, revoke);
}

function observeAuthority(revoke) {
  let observation;
  let configured;
  let observedRuntime;
  function dispose() {
    observation?.dispose();
    observation = undefined;
    configured?.dispose();
    configured = undefined;
  }
  return {
    dispose,
    transitioning: () => observation?.transitioning || configured?.transitioning,
    changed: runtime => observedRuntime !== undefined && runtime !== observedRuntime,
    start(runtime) {
      if (observation) return;
      // 先观察登录变化，异步凭据查询返回时再检查是否仍为同一个登录代次。
      observation = observeRuntimeAuthTransitions(runtime, revoke);
      try { configured = observeConfiguredClientAuthorization(runtime.server, revoke); }
      catch { dispose(); throw new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED'); }
      observedRuntime = runtime;
    },
  };
}

function bindHostField(before, after, bound, changed) {
  // 允许 Host 信息懒加载，暂时缺失时保留上次绑定。
  if (before !== null && after !== null && before !== after) changed();
  const current = after ?? before;
  if (current !== null && bound != null && current !== bound) changed();
  return current ?? bound ?? null;
}

function bindIdentity(before, after, bound, changed) {
  if (after.core !== before.core || (bound !== undefined && after.core !== bound.core)) changed();
  return {
    core: after.core,
    hostDeviceId: bindHostField(before.hostDeviceId, after.hostDeviceId, bound?.hostDeviceId, changed),
    hostAccount: bindHostField(before.hostAccount, after.hostAccount, bound?.hostAccount, changed),
  };
}

/** 授权仅绑定注入的运行时与公开身份字段，不保存令牌或 Cookie。 */
export function createRuntimeAuthority(onRevoke) {
  let bound;
  let revoked = false;
  const observation = observeAuthority(revoke);
  function revoke() {
    if (revoked) return;
    revoked = true;
    observation.dispose();
    onRevoke?.();
  }
  function changed() {
    revoke();
    throw new Error('BRIDGE_AUTHORITY_CHANGED');
  }
  function checkTransition(signal) {
    if (signal?.aborted) throw abortError(signal);
    if (revoked) throw new Error('BRIDGE_AUTHORITY_CHANGED');
    if (observation.transitioning()) throw new Error('BRIDGE_AUTHORITY_UNAVAILABLE');
  }
  function fail(error) {
    if (bound !== undefined) changed();
    throw error;
  }
  function read(runtime) {
    try { return authoritySnapshot(runtime); } catch (error) { fail(error); }
  }
  async function snapshot(runtime, signal) {
    checkTransition(signal);
    if (observation.changed(runtime)) changed();
    if (!runtime) throw new Error('BRIDGE_RUNTIME_UNAVAILABLE');
    if (typeof runtime.handleControl !== 'function') fail(new Error('DSH_AUTHORIZATION_CONTROL_REQUIRED'));
    observation.start(runtime);
    checkTransition(signal);
    const before = read(runtime);
    let result;
    try { result = await runtime.handleControl('client.authorization.status', {}, signal); }
    catch {
      checkTransition(signal);
      fail(new Error('BRIDGE_AUTHORITY_UNAVAILABLE'));
    }
    checkTransition(signal);
    if (result?.ok !== true || result.value?.hasCredentials !== true) fail(new Error('BRIDGE_AUTHORITY_UNAVAILABLE'));
    bound = bindIdentity(before, read(runtime), bound, changed);
    return bound.core;
  }
  return { revoke, dispose: observation.dispose, snapshot };
}
