import { AsyncLocalStorage } from 'node:async_hooks';
import { createHash } from 'node:crypto';

const installations = new WeakMap();
const endpoints = new Map([
  ['remote_create_session', 'session/create'],
  ['remote_send_message', 'session/prompt'],
  ['remote_interrupt_session', 'session/cancel'],
]);
const noSendMessages = {
  PHONE_TARGET_NOT_CONNECTED: '请在 DSH Remote 面板连接目标手机并保持连接。本次操作未发送。',
  PHONE_TARGET_CONNECTION_CHANGED: '目标手机连接已变化，本次操作未发送。',
  DSH_PHONE_CONNECTION_GUARD_UNAVAILABLE: '当前 DSH 版本无法核验所选手机连接，本次操作未发送。',
};
const MAX_NOT_DISPATCHED_RECEIPTS = 512;

function parseMetadataEnvelope(text) {
  const cli = /^(phone\.capabilities|request\.status)[ \t]+--request-id[ \t]+([A-Za-z0-9_-]{16,128})[ \t]+(\{[\s\S]*\})$/u.exec(text);
  try {
    return cli ? { request_id: cli[2], op: cli[1], args: JSON.parse(cli[3]) } : JSON.parse(text);
  } catch (error) {
    if (error instanceof SyntaxError) return null;
    throw error;
  }
}

function isMetadataArgs(op, args) {
  if (!args || typeof args !== 'object' || Array.isArray(args)) return false;
  const keys = Object.keys(args);
  return (op === 'phone.capabilities' && keys.length === 0)
    || (op === 'request.status' && keys.length === 2 && typeof args.targetRequestId === 'string' && typeof args.targetTaskSessionId === 'string');
}

function metadataPrompt(message) {
  if (typeof message !== 'string') return false;
  const envelope = parseMetadataEnvelope(message.trim());
  // 解析失败时仍由原连接门禁裁决，不能进入允许临时连接的只读路径。
  if (!envelope || Object.keys(envelope).length !== 3) return false;
  const { request_id: requestId, op, args } = envelope;
  return typeof requestId === 'string' && /^[A-Za-z0-9_-]{16,128}$/u.test(requestId) && isMetadataArgs(op, args);
}

function protectedEndpoint(operation, input) {
  if (input?.backend !== 'harness' || input.workspaceId !== 'phone-capabilities') return undefined;
  if (operation === 'remote_send_message' && input.sessionId === 'control-bus' && metadataPrompt(input.message)) return undefined;
  return endpoints.get(operation);
}

function phoneToolNotDispatched(input, code) {
  const { hostId, backend, workspaceId, operationId, sessionId } = input;
  return {
    hostId, backend, workspaceId, operationId, ...(sessionId === undefined ? {} : { sessionId }),
    status: 'rejected', dispatched: false, error: { code, message: noSendMessages[code] },
  };
}

export function wasBlockedBeforeSend(receipt) {
  return receipt?.status === 'rejected' && receipt.dispatched === false && Object.hasOwn(noSendMessages, receipt.error?.code);
}

export function selectedPhoneToolConnection(runtime) {
  return installations.get(runtime)?.selectedKey() ?? null;
}

export async function runPhoneSessionTool(runtime, operation, input, signal, fence = {}) {
  const installation = installations.get(runtime);
  if (installation) return installation.run(operation, input, signal, fence);
  if (fence.connectionChanged) {
    const existing = await runtime.runSessionTool('remote_get_operation', { operationId: input.operationId }, signal);
    if (existing?.status !== 'not_found') throw new Error('BRIDGE_CONNECTION_CHANGED');
    return phoneToolNotDispatched(input, 'PHONE_TARGET_CONNECTION_CHANGED');
  }
  return runtime.runSessionTool(operation, input, signal);
}

export function invalidatePhoneToolAuthority(runtime) {
  installations.get(runtime)?.invalidate();
}

/** 原生工具和 MCP 复用同一个挂载点和原连接，不另拨业务连接。 */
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
  const { runSessionTool, withToolRemote, activeRemote, setMode } = runtime;
  if (typeof runSessionTool !== 'function') throw new Error('DSH_PHONE_SESSION_TOOL_UNAVAILABLE');
  const scope = new AsyncLocalStorage();
  const keys = new WeakMap();
  const operations = new Map();
  let compatible = typeof withToolRemote === 'function' && typeof activeRemote === 'function';
  let generation = 0;
  let users = 0;
  let inFlight = 0;
  let rejectionCount = 0;
  const selection = () => compatible ? activeRemote.call(runtime) : undefined;
  function keyFor(remote) {
    if (!remote) return null;
    if (!keys.has(remote)) keys.set(remote, Symbol());
    return keys.get(remote);
  }
  const isCurrent = guard => users > 0 && guard.generation === generation && guard.remote && selection() === guard.remote;
  const block = guard => guard.blocked ??= guard.hadConnection ? 'PHONE_TARGET_CONNECTION_CHANGED' : 'PHONE_TARGET_NOT_CONNECTED';
  const fingerprint = (operation, input) => createHash('sha256').update(JSON.stringify([operation, Object.entries(input).sort()])).digest('hex');

  function invalidate() {
    generation++;
    operations.clear();
    rejectionCount = 0;
  }

  async function run(operation, input, signal, { expectedConnection, connectionChanged = false } = {}) {
    signal.throwIfAborted();
    const endpoint = protectedEndpoint(operation, input);
    const operationId = input?.operationId;
    const old = operations.get(operationId);
    if (operation === 'remote_get_operation') {
      const upstream = await runSessionTool.call(runtime, operation, input, signal);
      if (old && operations.get(operationId) === old) {
        // 上游可能已经把尚未写入载体的结果记作普通拒绝。只在守卫已确定拦截时等原裁决。
        if (old.receipt) return old.receipt;
        if (old.guard?.blocked) return old.pending;
      }
      return upstream;
    }
    if (old) {
      if (old.fingerprint !== fingerprint(operation, input)) throw new Error('OPERATION_ID_CONFLICT');
      if (!old.receipt) return old.pending;
      // 先走公开的原生回查，让上游复核当前运行时和权限。
      await runSessionTool.call(runtime, 'remote_get_operation', { operationId }, signal);
      if (operations.get(operationId) !== old) throw new Error('REMOTE_AUTHORITY_CHANGED');
      return old.receipt;
    }
    if (!endpoint) return runSessionTool.call(runtime, operation, input, signal);

    const selected = selection();
    const forTarget = selected?.target.deviceId === input.hostId ? selected : undefined;
    const wanted = expectedConnection === undefined ? keyFor(forTarget) : expectedConnection;
    const guard = { endpoint, hostId: input.hostId, generation, hadConnection: connectionChanged || wanted !== null,
      remote: !connectionChanged && wanted === keyFor(forTarget) ? forTarget : undefined };
    const entry = { fingerprint: fingerprint(operation, input), guard };
    // 上游预检可能异步删除账本。先保留本地关联，避免同 ID 的并发调用重新派发。
    operations.set(operationId, entry);
    inFlight++;
    entry.pending = scope.run(guard, async () => {
      try {
        let decision;
        if (!compatible) {
          const existing = await runSessionTool.call(runtime, 'remote_get_operation', { operationId }, signal);
          if (existing?.status !== 'not_found') throw new Error('DSH_PHONE_CONNECTION_GUARD_UNAVAILABLE');
          decision = phoneToolNotDispatched(input, 'DSH_PHONE_CONNECTION_GUARD_UNAVAILABLE');
        } else {
          try {
            const result = await runSessionTool.call(runtime, operation, input, signal);
            if (!guard.blocked || result?.status !== 'rejected') return result;
            decision = { ...result, ...phoneToolNotDispatched(input, guard.blocked) };
          } catch (error) {
            // 固定上游只在确认未派发时抛出此前缀，已派发的结果继续用上游账本裁决。
            if (!error?.message?.startsWith('REMOTE_PREFLIGHT_FAILED:') || !(guard.blocked || !isCurrent(guard))) throw error;
            decision = phoneToolNotDispatched(input, block(guard));
          }
        }
        // 本地容量只限制新增的未派发裁决。可用连接和上游已有回执不受影响。
        if (operations.get(operationId) === entry) {
          if (rejectionCount >= MAX_NOT_DISPATCHED_RECEIPTS) throw new Error('OPERATION_RECEIPT_LIMIT');
          rejectionCount++;
          entry.receipt = decision;
        }
        // 裁决只保存摘要，不保留已经退出的连接与异步调用上下文。
        delete entry.guard;
        delete entry.pending;
        return decision;
      } finally {
        inFlight--;
        if (!entry.receipt && operations.get(operationId) === entry) operations.delete(operationId);
        restoreIfIdle();
      }
    });
    return entry.pending;
  }

  // 固定 0.6.11 没有公开的已选连接句柄或 Typert 派发检查。将私有兼容适配限制在这里。
  function guardCarrier(hostId, signal, query) {
    const guard = scope.getStore();
    if (this !== runtime || !guard || guard.hostId !== hostId) return withToolRemote.call(this, hostId, signal, query);
    if (!isCurrent(guard)) throw new Error(block(guard));
    return withToolRemote.call(runtime, hostId, signal, (remote, active) => {
      if (remote !== guard.remote || !isCurrent(guard)) throw new Error(block(guard));
      const guardedClient = new Proxy(remote.client, {
        get(target, key) {
          if (key === 'rpc') return (method, params, ...options) => {
            if (method === 'harness.remote.call' && params?.endpoint === guard.endpoint && !isCurrent(guard)) {
              return Promise.resolve({ ok: false, error: { code: block(guard), message: '目标手机连接已变化', details: {} } });
            }
            return target.rpc(method, params, ...options);
          };
          const value = Reflect.get(target, key, target);
          return typeof value === 'function' ? value.bind(target) : value;
        },
      });
      return query({ ...remote, client: guardedClient }, active);
    });
  }

  const restoreMethods = [];
  function replace(key, value) {
    const own = Object.getOwnPropertyDescriptor(runtime, key);
    Object.defineProperty(runtime, key, { value, configurable: true, writable: true, enumerable: own?.enumerable ?? false });
    restoreMethods.push(() => {
      if (runtime[key] !== value) return;
      if (own) Object.defineProperty(runtime, key, own);
      else Reflect.deleteProperty(runtime, key);
    });
  }
  if (compatible) {
    try { replace('withToolRemote', guardCarrier); }
    catch { compatible = false; }
  }
  try {
    replace('runSessionTool', function (operation, input, signal) {
      if (this !== runtime) return runSessionTool.call(this, operation, input, signal);
      return run(operation, input, signal);
    });
    if (typeof setMode === 'function') {
      replace('setMode', function (mode, ...args) {
        if (this === runtime && mode === 'local') invalidate();
        return setMode.call(this, mode, ...args);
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
    run,
    invalidate,
    selectedKey: () => keyFor(selection()),
    acquire() { users++; },
    release() {
      if (--users === 0) invalidate();
      // 固定上游在异步预检才读取 withToolRemote，等已进入的调用结束后再还原方法。
      restoreIfIdle();
    },
  };
}
