import { AsyncLocalStorage } from 'node:async_hooks';
import { createHash } from 'node:crypto';
import { requestIdPattern } from './bridge-protocol.mjs';
import { replaceRuntimeMethod } from './runtime-methods.mjs';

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
  const cli = /^(phone\.capabilities|request\.status)[ \t]+--request-id[ \t]+([^ \t]+)[ \t]+(\{[\s\S]*\})$/u.exec(text);
  if (cli && !requestIdPattern.test(cli[2])) return null;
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
  return typeof requestId === 'string' && requestIdPattern.test(requestId) && isMetadataArgs(op, args);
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
    installation = new PhoneToolGuard(runtime);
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

function block(guard) {
  return guard.blocked ??= guard.hadConnection ? 'PHONE_TARGET_CONNECTION_CHANGED' : 'PHONE_TARGET_NOT_CONNECTED';
}

function fingerprint(operation, input) {
  return createHash('sha256').update(JSON.stringify([operation, Object.entries(input).sort()])).digest('hex');
}

class PhoneToolGuard {
  scope = new AsyncLocalStorage();
  keys = new WeakMap();
  operations = new Map();
  restoreMethods = [];
  generation = 0;
  users = 0;
  inFlight = 0;
  rejectionCount = 0;

  constructor(runtime) {
    this.runtime = runtime;
    const { runSessionTool, withToolRemote, activeRemote, setMode } = runtime;
    if (typeof runSessionTool !== 'function') throw new Error('DSH_PHONE_SESSION_TOOL_UNAVAILABLE');
    this.upstream = runSessionTool.bind(runtime);
    this.compatible = typeof withToolRemote === 'function' && typeof activeRemote === 'function';
    this.selection = () => this.compatible ? activeRemote.call(runtime) : undefined;
    const replace = (key, method) => this.restoreMethods.push(replaceRuntimeMethod(runtime, key, method));
    if (this.compatible) {
      try { replace('withToolRemote', this.carrier(withToolRemote)); }
      catch { this.compatible = false; }
    }
    const installation = this;
    try {
      replace('runSessionTool', function (operation, input, signal) {
        if (this !== runtime) return runSessionTool.call(this, operation, input, signal);
        return installation.run(operation, input, signal);
      });
      if (typeof setMode === 'function') {
        replace('setMode', function (mode, ...args) {
          if (this === runtime && mode === 'local') installation.invalidate();
          return setMode.call(this, mode, ...args);
        });
      }
    } catch (error) {
      this.restoreIfIdle();
      throw error;
    }
  }

  invalidate() {
    this.generation++;
    this.operations.clear();
    this.rejectionCount = 0;
  }

  acquire() { this.users++; }

  release() {
    if (--this.users === 0) this.invalidate();
    // 上游在异步预检才读取 withToolRemote，已进入的调用结束后再恢复。
    this.restoreIfIdle();
  }

  restoreIfIdle() {
    if (this.users > 0 || this.inFlight > 0) return;
    for (const restore of this.restoreMethods.reverse()) restore();
    installations.delete(this.runtime);
  }

  selectedKey() { return this.keyFor(this.selection()); }

  keyFor(remote) {
    if (!remote) return null;
    if (!this.keys.has(remote)) this.keys.set(remote, Symbol());
    return this.keys.get(remote);
  }

  isCurrent(guard) {
    return this.users > 0 && guard.generation === this.generation && guard.remote && this.selection() === guard.remote;
  }

  capture(endpoint, hostId, { expectedConnection, connectionChanged = false } = {}) {
    const selected = this.selection();
    const forTarget = selected?.target.deviceId === hostId ? selected : undefined;
    const key = this.keyFor(forTarget);
    const wanted = expectedConnection === undefined ? key : expectedConnection;
    return { endpoint, hostId, generation: this.generation, hadConnection: connectionChanged || wanted !== null,
      remote: !connectionChanged && wanted === key ? forTarget : undefined };
  }

  async run(operation, input, signal, fence) {
    signal.throwIfAborted();
    const endpoint = protectedEndpoint(operation, input);
    const operationId = input?.operationId;
    const old = this.operations.get(operationId);
    if (operation === 'remote_get_operation') {
      const upstream = await this.upstream(operation, input, signal);
      if (old && this.operations.get(operationId) === old) {
        // 上游可能已把尚未派发的结果记作普通拒绝，仅在确认拦截时等原裁决。
        if (old.receipt) return old.receipt;
        if (old.guard?.blocked) return old.pending;
      }
      return upstream;
    }
    if (old) return this.replay(old, operation, input, signal);
    if (!endpoint) return this.upstream(operation, input, signal);
    const guard = this.capture(endpoint, input.hostId, fence);
    const entry = { fingerprint: fingerprint(operation, input), guard };
    // 先保留关联，避免上游异步预检期间同 ID 的并发调用重复派发。
    this.operations.set(operationId, entry);
    this.inFlight++;
    entry.pending = this.scope.run(guard, () => this.dispatch(entry, operation, input, signal));
    return entry.pending;
  }

  async replay(old, operation, input, signal) {
    if (old.fingerprint !== fingerprint(operation, input)) throw new Error('OPERATION_ID_CONFLICT');
    if (!old.receipt) return old.pending;
    // 先通过公开回查让上游复核当前运行时和权限。
    const { operationId } = input;
    await this.upstream('remote_get_operation', { operationId }, signal);
    if (this.operations.get(operationId) !== old) throw new Error('REMOTE_AUTHORITY_CHANGED');
    return old.receipt;
  }

  preflightBlocked(error, guard) {
    return error?.message?.startsWith('REMOTE_PREFLIGHT_FAILED:') && (guard.blocked || !this.isCurrent(guard));
  }

  async dispatch(entry, operation, input, signal) {
    const { operationId } = input;
    const { guard } = entry;
    try {
      if (!this.compatible) {
        const existing = await this.upstream('remote_get_operation', { operationId }, signal);
        if (existing?.status !== 'not_found') throw new Error('DSH_PHONE_CONNECTION_GUARD_UNAVAILABLE');
        return this.deny(entry, input, 'DSH_PHONE_CONNECTION_GUARD_UNAVAILABLE');
      }
      let result;
      try {
        result = await this.upstream(operation, input, signal);
      } catch (error) {
        // 该前缀只在固定上游确认未派发时出现，已派发的结果由上游账本裁决。
        if (!this.preflightBlocked(error, guard)) throw error;
        return this.deny(entry, input, block(guard));
      }
      if (!guard.blocked || result?.status !== 'rejected') return result;
      return this.deny(entry, input, guard.blocked, result);
    } finally {
      this.finish(operationId, entry);
    }
  }

  finish(operationId, entry) {
    this.inFlight--;
    if (!entry.receipt && this.operations.get(operationId) === entry) this.operations.delete(operationId);
    this.restoreIfIdle();
  }

  deny(entry, input, code, result) {
    const decision = { ...result, ...phoneToolNotDispatched(input, code) };
    // 容量只限制新增的未派发裁决，可用连接和上游已有回执不受影响。
    if (this.operations.get(input.operationId) === entry) {
      if (this.rejectionCount >= MAX_NOT_DISPATCHED_RECEIPTS) throw new Error('OPERATION_RECEIPT_LIMIT');
      this.rejectionCount++;
      entry.receipt = decision;
    }
    delete entry.guard;
    delete entry.pending;
    return decision;
  }

  carrier(withToolRemote) {
    const installation = this;
    return function (hostId, signal, query) {
      const guard = installation.scope.getStore();
      if (this !== installation.runtime || !guard || guard.hostId !== hostId) return withToolRemote.call(this, hostId, signal, query);
      if (!installation.isCurrent(guard)) throw new Error(block(guard));
      return withToolRemote.call(this, hostId, signal, (remote, active) => {
        if (remote !== guard.remote || !installation.isCurrent(guard)) throw new Error(block(guard));
        return query({ ...remote, client: installation.guardedClient(remote, guard) }, active);
      });
    };
  }

  guardedClient(remote, guard) {
    const installation = this;
    return new Proxy(remote.client, {
      get(target, key) {
        if (key === 'rpc') return (method, params, ...options) => {
          if (method === 'harness.remote.call' && params?.endpoint === guard.endpoint && !installation.isCurrent(guard)) {
            return Promise.resolve({ ok: false, error: { code: block(guard), message: '目标手机连接已变化', details: {} } });
          }
          return target.rpc(method, params, ...options);
        };
        const value = Reflect.get(target, key, target);
        return typeof value === 'function' ? value.bind(target) : value;
      },
    });
  }
}
