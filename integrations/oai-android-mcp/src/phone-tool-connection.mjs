import { AsyncLocalStorage } from 'node:async_hooks';

const installations = new WeakMap();
const endpoints = new Map([
  ['remote_create_session', 'session/create'],
  ['remote_send_message', 'session/prompt'],
  ['remote_interrupt_session', 'session/cancel'],
]);
const notConnected = 'PHONE_TARGET_NOT_CONNECTED';
const connectionChanged = 'PHONE_TARGET_CONNECTION_CHANGED';

function metadataPrompt(message) {
  if (typeof message !== 'string') return false;
  const text = message.trim();
  try {
    const cli = /^(phone\.capabilities|request\.status)[ \t]+--request-id[ \t]+([A-Za-z0-9_-]{16,128})[ \t]+(\{[\s\S]*\})$/u.exec(text);
    const envelope = cli ? { request_id: cli[2], op: cli[1], args: JSON.parse(cli[3]) } : JSON.parse(text);
    if (!envelope || Object.keys(envelope).length !== 3) return false;
    const { request_id, op, args } = envelope;
    if (typeof request_id !== 'string' || !/^[A-Za-z0-9_-]{16,128}$/u.test(request_id) || !args || typeof args !== 'object' || Array.isArray(args)) return false;
    const keys = Object.keys(args);
    return (op === 'phone.capabilities' && keys.length === 0)
      || (op === 'request.status' && keys.length === 2 && typeof args.targetRequestId === 'string' && typeof args.targetTaskSessionId === 'string');
  } catch { return false; }
}

function rejected(input, code) {
  const { hostId, backend, workspaceId, operationId, sessionId } = input;
  return {
    hostId, backend, workspaceId, operationId, ...(sessionId === undefined ? {} : { sessionId }), status: 'rejected', dispatched: false,
    error: { code, message: '请在 DSH Remote 面板连接目标手机并保持连接。本次操作未发送。' },
  };
}

/** 固定 0.6.5 的原生工具和 MCP 都调用同一 runtime。业务调用只借用已选连接。 */
export function installPhoneToolConnectionGuard(runtime) {
  let installation = installations.get(runtime);
  if (!installation) {
    installation = install(runtime);
    installations.set(runtime, installation);
  }
  installation.acquire();
  let disposed = false;
  return () => {
    if (disposed) return;
    disposed = true;
    installation.release();
  };
}

function install(runtime) {
  const { runSessionTool, withToolRemote, activeRemote } = runtime;
  if ([runSessionTool, withToolRemote, activeRemote].some(method => typeof method !== 'function')) {
    throw new Error('DSH_PHONE_CONNECTION_GUARD_UNAVAILABLE');
  }
  const scope = new AsyncLocalStorage();
  let generation = 0;
  let users = 0;
  let inFlight = 0;
  const isCurrent = guard => users > 0 && guard.generation === generation && guard.remote && activeRemote.call(runtime) === guard.remote;
  const block = guard => guard.blocked ??= guard.remote ? connectionChanged : notConnected;
  function guardTool(operation, input, signal) {
    const endpoint = endpoints.get(operation);
    if (this !== runtime || !endpoint || input?.backend !== 'harness' || input.workspaceId !== 'phone-capabilities'
      || operation === 'remote_send_message' && input.sessionId === 'control-bus' && metadataPrompt(input.message)) {
      return runSessionTool.call(this, operation, input, signal);
    }
    const active = activeRemote.call(runtime);
    const guard = { endpoint, hostId: input.hostId, remote: active?.target.deviceId === input.hostId ? active : undefined, generation };
    inFlight++;
    return scope.run(guard, async () => {
      try {
        const result = await runSessionTool.call(runtime, operation, input, signal);
        return guard.blocked && result?.status === 'rejected' ? rejected(input, guard.blocked) : result;
      } catch (error) {
        // 上游仅在没有派发时清除已有的预检条目。有原回执的重复调用仍返回原结果。
        if (error?.message?.startsWith('REMOTE_PREFLIGHT_FAILED:') && (guard.blocked || !isCurrent(guard))) {
          return rejected(input, block(guard));
        }
        throw error;
      } finally {
        inFlight--;
        restoreIfIdle();
      }
    });
  }
  function guardCarrier(hostId, signal, query) {
    const guard = scope.getStore();
    if (this !== runtime || !guard || guard.hostId !== hostId) return withToolRemote.call(this, hostId, signal, query);
    if (!isCurrent(guard)) throw new Error(block(guard));
    // 上游在任何挂起前选择当前连接。传递原连接的数据面，只在业务写入前再核对一次。
    return withToolRemote.call(runtime, hostId, signal, (remote, active) => {
      if (remote !== guard.remote || !isCurrent(guard)) throw new Error(block(guard));
      const client = remote.client;
      const guardedClient = new Proxy(client, {
        get(target, key) {
          if (key === 'rpc') return (method, params, callSignal) => {
            if (method === 'harness.remote.call' && params?.endpoint === guard.endpoint && !isCurrent(guard)) {
              return Promise.resolve({ ok: false, error: { code: block(guard), message: '目标手机连接已变化', details: {} } });
            }
            return target.rpc(method, params, callSignal);
          };
          const value = Reflect.get(target, key, target);
          return typeof value === 'function' ? value.bind(target) : value;
        },
      });
      return query({ ...remote, client: guardedClient }, active);
    });
  }
  const restoreMethods = [];
  try {
    for (const [key, value] of [['withToolRemote', guardCarrier], ['runSessionTool', guardTool]]) {
      const own = Object.getOwnPropertyDescriptor(runtime, key);
      Object.defineProperty(runtime, key, { value, configurable: true, writable: true, enumerable: own?.enumerable ?? false });
      restoreMethods.push(() => {
        if (runtime[key] !== value) return;
        if (own) Object.defineProperty(runtime, key, own);
        else Reflect.deleteProperty(runtime, key);
      });
    }
  } catch (error) {
    for (const restore of restoreMethods.reverse()) restore();
    throw error;
  }
  function restoreIfIdle() {
    if (users > 0 || inFlight > 0) return;
    for (const restore of restoreMethods.reverse()) restore();
    installations.delete(runtime);
  }
  return {
    acquire() { users++; },
    release() {
      if (--users === 0) generation++;
      // 固定上游在异步预检才读取 withToolRemote，等已进入的调用结束后再还原方法。
      restoreIfIdle();
    },
  };
}
