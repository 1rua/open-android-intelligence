import { createHash, randomUUID } from 'node:crypto';
import { inspectReceiptPage, queriedReceipt, shouldRecoverReceipt } from './bridge-receipt-history.mjs';
import { inputs, receiptWithoutOldContent } from './bridge-protocol.mjs';
import { artifactError, parseResultArtifact, readResultBytes, validateReference } from './result-artifact.mjs';
import { runPhoneSessionTool, selectedPhoneToolConnection, wasBlockedBeforeSend } from './phone-tool-connection.mjs';

export { BRIDGE_PREFIX, parseLoopbackHttpOrigin, registerPhoneMcpRoute } from './bridge-route.mjs';
const operations = new Set(['ui.dump_tree', 'ui.capture_som', 'ui.tap', 'ui.long_press', 'ui.swipe', 'ui.input_text',
  'ui.global_action', 'ui.scroll', 'ui.drag', 'ui.launch_app', 'plugin.invoke']);
const PASSTHROUGH_BRIDGE_ERRORS = new Set([
  'BRIDGE_AUTHORITY_CHANGED',
  'BRIDGE_AUTHORITY_UNAVAILABLE',
  'BRIDGE_CONNECTION_CHANGED',
  'BRIDGE_RUNTIME_UNAVAILABLE',
  'DSH_AUTHORIZATION_CONTROL_REQUIRED',
]);

function isSessionNotInWorkspaceError(error) {
  return error instanceof Error && (error.code ?? error.message) === 'SESSION_NOT_IN_WORKSPACE';
}

function liveConnectedTarget(status) {
  if (!status || status.connected === false) return undefined;
  return typeof status.connectedTargetDeviceId === 'string' && status.connectedTargetDeviceId.length > 0
    ? status.connectedTargetDeviceId
    : undefined;
}

function connectionSnapshot(runtime) {
  const status = runtime.status?.();
  if (!status) return undefined;
  return {
    connected: status.connected,
    connectedTargetDeviceId: liveConnectedTarget(status),
    recoveryGeneration: status.recoveryGeneration,
    selectedConnection: selectedPhoneToolConnection(runtime),
  };
}

function sameConnection(before, after) {
  if (!before || !after) return before === after;
  return before.connected === after.connected
    && before.connectedTargetDeviceId === after.connectedTargetDeviceId
    && before.recoveryGeneration === after.recoveryGeneration
    && before.selectedConnection === after.selectedConnection;
}

function requireArtifactAccess(runtime, taskSessionId) {
  if (typeof runtime.withToolRemote !== 'function' || typeof runtime.remoteTypertGateway !== 'function'
    || typeof runtime.sessionTools?.requireSession !== 'function') throw artifactError(taskSessionId);
}

function changedConnection(runtime, fence) {
  return fence !== undefined && !sameConnection(fence, connectionSnapshot(runtime));
}

function recordCreatedSession(result, onSessionCreated) {
  if (!onSessionCreated || result?.status !== 'accepted' || typeof result.sessionId !== 'string' || !result.sessionId) {
    return false;
  }
  onSessionCreated(result.sessionId);
  return true;
}

function checkWorkspace(discovery) {
  const rows = discovery.workspaces ?? discovery.items ?? [];
  if (!rows.some(row => row.workspaceId === 'phone-capabilities' && (row.backend === undefined || row.backend === 'harness'))) {
    const unavailable = Array.isArray(discovery.unavailable) && discovery.unavailable.some(row => row.backend === 'harness');
    const error = new Error(unavailable ? 'PHONE_WORKSPACE_UNAVAILABLE' : 'PHONE_WORKSPACE_MISSING');
    error.category = unavailable ? 'target_unavailable' : 'target_missing';
    throw error;
  }
}

/** 经固定上游公开 runSessionTool 与受限 scoped 文件载体访问手机，始终显式传手机 target，不选择或切换桌面工作区。 */
export class PhoneMcpBridge {
  #closed = false;
  #ledger = new Map();
  constructor(runtime, authority) { this.runtime = runtime; this.authority = authority; this.epoch = undefined; }
  async bind(signal = new AbortController().signal) {
    await this.#current(signal);
    return this.epoch;
  }
  #revoke() {
    this.#closed = true;
    this.authority.revoke?.();
    throw new Error('BRIDGE_AUTHORITY_CHANGED');
  }
  #checkEpoch(runtime, epoch) {
    if (this.#closed || (typeof this.runtime === 'function' && this.runtime() !== runtime)) this.#revoke();
    if (this.epoch === undefined) this.epoch = epoch;
    else if (epoch !== this.epoch) this.#revoke();
  }
  async #current(signal, fence) {
    if (this.#closed) throw new Error('BRIDGE_AUTHORITY_CHANGED');
    const runtime = typeof this.runtime === 'function' ? this.runtime() : this.runtime;
    if (!runtime) {
      if (this.epoch !== undefined) this.#revoke();
      throw new Error('BRIDGE_RUNTIME_UNAVAILABLE');
    }
    const epoch = await this.authority.snapshot(runtime, signal);
    this.#checkEpoch(runtime, epoch);
    // 单次调用内锁住连接目标与恢复代次，断开、换目标或重连时立即中止；不永久锁死后续新连接上的回执查询。
    if (changedConnection(runtime, fence)) throw new Error('BRIDGE_CONNECTION_CHANGED');
    return runtime;
  }
  async #tool(operation, args, signal, fence, { guardedWrite = false, onSessionCreated } = {}) {
    const runtime = await this.#current(signal);
    const connectionChanged = changedConnection(runtime, fence);
    if (connectionChanged && !guardedWrite) throw new Error('BRIDGE_CONNECTION_CHANGED');
    const result = await runPhoneSessionTool(runtime, operation, args, signal, {
      expectedConnection: fence?.selectedConnection,
      connectionChanged,
    });
    // 先保存已受理的任务 ID。发 prompt 前仍须复核原连接，公开响应仍须复核授权。
    const keepReceipt = recordCreatedSession(result, onSessionCreated) || wasBlockedBeforeSend(result);
    await this.#current(signal, keepReceipt ? undefined : fence);
    if (connectionChanged && !keepReceipt) throw new Error('BRIDGE_CONNECTION_CHANGED');
    return result;
  }
  async #target(args, signal, requireConnected = false, fence = undefined) {
    const runtime = await this.#current(signal, fence);
    const connected = liveConnectedTarget(runtime.status?.());
    if (requireConnected && connected !== args.hostId) {
      const error = new Error('PHONE_TARGET_NOT_CONNECTED'); error.category = 'target_unavailable'; throw error;
    }
    if (connected !== undefined && connected !== args.hostId) {
      const error = new Error('PHONE_TARGET_CONNECTION_MISMATCH'); error.category = 'target_unavailable'; throw error;
    }
    const discovery = await runtime.discoverToolWorkspaces(args.hostId, signal);
    await this.#current(signal, fence);
    checkWorkspace(discovery);
  }
  async call(operation, input, signal = new AbortController().signal) {
    if (!Object.hasOwn(inputs, operation)) throw new Error('BRIDGE_OPERATION_UNSUPPORTED');
    const args = inputs[operation].parse(input);
    const runtime = await this.#current(signal);
    const fence = connectionSnapshot(runtime);
    if (operation === 'status') return { available: true, protocol: 1, phoneOnly: true };
    if (operation === 'list_devices') return this.#listDevices(runtime, signal, fence);
    const fixed = { hostId: args.hostId, backend: 'harness', workspaceId: 'phone-capabilities' };
    const cached = this.#cachedQuery(operation, fixed, args);
    if (cached) return cached;
    const write = operation === 'start' || operation === 'cancel';
    if (!write || !this.#hasLocalDenial(operation, args)) await this.#target(args, signal, write, fence);
    return this.#callTarget(operation, fixed, args, signal, fence);
  }
  async #listDevices(runtime, signal, fence) {
    const devices = await runtime.devices(signal);
    await this.#current(signal, fence);
    const items = [];
    for (const device of devices) {
      const connected = liveConnectedTarget(runtime.status?.());
      // 只公开已验证的手机目录。已有连接时不另建探测连接。
      if (device.online === false || (connected !== undefined && connected !== device.deviceId)) continue;
      try {
        await this.#target({ hostId: device.deviceId }, signal, false, fence);
        items.push({ hostId: device.deviceId, name: device.name, backend: 'harness', workspaceId: 'phone-capabilities' });
      } catch (error) {
        if (signal.aborted) throw error;
        await this.#current(signal, fence);
      }
    }
    return { devices: items };
  }
  // 未派发的请求可以离线查阅。相同请求重新提交仍由派发入口核验完整指纹。
  #hasLocalDenial(operation, args) {
    const replayId = operation === 'start' ? args.request.request_id : args.request_id;
    return this.#ledger.get(replayId)?.notDispatched?.hostId === args.hostId;
  }
  #cachedQuery(operation, fixed, args) {
    if (operation !== 'request_result' && operation !== 'request_status') return undefined;
    const receipt = this.#notDispatched(fixed, args.taskSessionId, args.targetRequestId);
    if (!receipt || operation === 'request_result') return receipt;
    return { ...fixed, taskSessionId: 'control-bus', request_id: args.request_id, state: 'completed',
      execution: { status: 'succeeded' }, result: receipt };
  }
  async #callTarget(operation, fixed, args, signal, fence) {
    if (operation === 'read_artifact') return this.#tool('remote_download_file', { ...fixed, sessionId: args.taskSessionId, path: `artifacts/${args.artifactId}` }, signal, fence);
    if (operation === 'capabilities') return this.#send(fixed, 'control-bus', { request_id: randomUUID(), op: 'phone.capabilities', args: {} }, signal, fence);
    if (operation === 'request_result') return this.#readResult(fixed, args.taskSessionId, args.targetRequestId, signal, fence);
    if (operation === 'request_status') return this.#requestStatus(fixed, args, signal, fence);
    if (operation === 'cancel') {
      const request = { request_id: args.request_id, op: 'request.cancel', args: { targetRequestId: args.targetRequestId } };
      return this.#dispatch(fixed, args.taskSessionId, request, signal, fence);
    }
    if (!operations.has(args.request.op)) throw new Error('CONTROL_OPERATION_UNSUPPORTED');
    if (!args.taskSessionId && !['ui.dump_tree', 'ui.capture_som'].includes(args.request.op)) throw new Error('TASK_SESSION_REQUIRED');
    return this.#dispatch(fixed, args.taskSessionId, args.request, signal, fence);
  }
  async #requestStatus(fixed, args, signal, fence) {
    const request = { request_id: args.request_id, op: 'request.status', args: { targetRequestId: args.targetRequestId, targetTaskSessionId: args.taskSessionId } };
    const receipt = await this.#send(fixed, 'control-bus', request, signal, fence);
    if (receipt?.state !== 'completed') return receipt;
    const nested = receipt.result;
    if (!nested || typeof nested !== 'object' || nested.request_id !== args.targetRequestId || nested.taskSessionId !== args.taskSessionId) {
      throw Object.assign(new Error('BRIDGE_RECEIPT_IDENTITY_MISMATCH'), { taskSessionId: args.taskSessionId, state: 'outcome_unknown' });
    }
    return receipt;
  }
  async #dispatch(fixed, taskSessionId, request, signal, fence) {
    const fingerprint = createHash('sha256').update(JSON.stringify([fixed, request])).digest('hex');
    const key = request.request_id;
    const old = this.#ledger.get(key);
    if (old) {
      if (old.fingerprint !== fingerprint || (taskSessionId !== undefined && old.taskSessionId !== taskSessionId)) throw new Error('REQUEST_ID_CONFLICT');
      if (old.pending) return old.pending;
      if (old.notDispatched) return old.notDispatched;
      if (!old.taskSessionId) throw new Error('PHONE_TASK_CREATE_UNCERTAIN');
      return this.#observe(fixed, old, key, signal, fence);
    }
    // 仅当前进程保存关联；重启使用返回的taskSessionId和既有状态/结果查询契约。
    const entry = { fingerprint, taskSessionId, pending: undefined };
    this.#ledger.set(key, entry);
    entry.pending = (async () => {
      try {
        if (!entry.taskSessionId) {
          const created = await this.#tool('remote_create_session', { ...fixed, operationId: randomUUID() }, signal, fence, {
            guardedWrite: true,
            onSessionCreated: sessionId => { entry.taskSessionId = sessionId; },
          });
          if (wasBlockedBeforeSend(created)) {
            this.#ledger.delete(key);
            throw new Error(created.error.code);
          }
          if (!entry.taskSessionId) throw new Error('PHONE_TASK_CREATE_UNCERTAIN');
        }
        return await this.#send(fixed, entry.taskSessionId, request, signal, fence, {
          saveNotDispatched: receipt => { entry.notDispatched = receipt; },
        });
      } catch (error) {
        // 连接代次变化或等待中断后保留原请求ID的未知含义；只允许原request_id查询，不自动换连接或重投。
        if (entry.taskSessionId && error.message !== 'BRIDGE_AUTHORITY_CHANGED') {
          throw Object.assign(error, { taskSessionId: entry.taskSessionId, state: 'outcome_unknown' });
        }
        throw error;
      }
    })();
    try { return await entry.pending; } finally { entry.pending = undefined; }
  }
  async #observe(fixed, entry, requestId, signal, fence) {
    entry.pending = this.#readResult(fixed, entry.taskSessionId, requestId, signal, fence);
    try { return await entry.pending; } finally { entry.pending = undefined; }
  }
  #notDispatched(fixed, taskSessionId, requestId) {
    const receipt = this.#ledger.get(requestId)?.notDispatched;
    return receipt?.taskSessionId === taskSessionId && receipt.hostId === fixed.hostId ? receipt : undefined;
  }
  async #send(fixed, taskSessionId, request, signal, fence, { resolveArtifact = true, saveNotDispatched } = {}) {
    const receipt = await this.#tool('remote_send_message', { ...fixed, sessionId: taskSessionId,
      operationId: request.request_id, message: JSON.stringify(request) }, signal, fence,
    { guardedWrite: request.op !== 'phone.capabilities' && request.op !== 'request.status' });
    if (wasBlockedBeforeSend(receipt)) {
      const notDispatched = { ...fixed, taskSessionId, request_id: request.request_id, state: 'denied',
        execution: { status: 'not_started' }, resultAvailable: false, error: receipt.error };
      saveNotDispatched?.(notDispatched);
      return notDispatched;
    }
    if (receipt.status !== 'accepted') return { ...fixed, taskSessionId, request_id: request.request_id, state: 'outcome_unknown', receipt };
    // 手机在同步受理状态查询时写出回执，可以直接读，不等待同一总线的其他请求。
    const statusQuery = request.op === 'request.status';
    if (!statusQuery) {
      await this.#tool('remote_wait_sessions', { targets: [{ ...fixed, sessionId: taskSessionId }], timeoutMs: 30000 }, signal, fence);
    }
    return this.#readResult(fixed, taskSessionId, request.request_id, signal, fence, { allowStatusLookup: !statusQuery, resolveArtifact });
  }
  async #readResultArtifactBytes(fixed, taskSessionId, ref, signal, fence) {
    const current = () => this.#current(signal, fence);
    const runtime = await current();
    requireArtifactAccess(runtime, taskSessionId);
    try {
      const bytes = await readResultBytes(runtime, fixed, taskSessionId, ref, signal, current);
      await current();
      return bytes;
    } catch (error) {
      if (signal.aborted) throw error;
      if (error instanceof Error && PASSTHROUGH_BRIDGE_ERRORS.has(error.message)) throw error;
      await current();
      if (error instanceof Error && (error.code ?? error.message) === 'CONTROL_ARTIFACT_UNAVAILABLE') return null;
      throw artifactError(taskSessionId);
    }
  }
  async #resolveResultArtifact(fixed, taskSessionId, requestId, summary, signal, fence) {
    const ref = summary.resultArtifact;
    if (!ref || typeof ref !== 'object') return { ...fixed, taskSessionId, ...summary };
    validateReference(ref, taskSessionId);
    const rawBytes = await this.#readResultArtifactBytes(fixed, taskSessionId, ref, signal, fence);
    if (rawBytes !== null) {
      const full = parseResultArtifact(rawBytes, ref, taskSessionId, requestId);
      return { ...fixed, taskSessionId, ...full, resultArtifact: ref };
    }
    // 文件不可用本身不证明撤权或成功，只回读同一请求一次，不再读取任何文件引用。
    if (summary.state !== 'completed' || summary.execution?.status !== 'succeeded') throw artifactError(taskSessionId);
    signal.throwIfAborted();
    const refreshed = await this.#readResult(fixed, taskSessionId, requestId, signal, fence, { resolveArtifact: false });
    signal.throwIfAborted();
    const checked = receiptWithoutOldContent.safeParse(refreshed);
    if (!checked.success || checked.data.request_id !== requestId || checked.data.taskSessionId !== taskSessionId) {
      throw artifactError(taskSessionId);
    }
    return { ...fixed, ...checked.data };
  }
  async #readResult(fixed, taskSessionId, requestId, signal, fence, { allowStatusLookup = true, resolveArtifact = true } = {}) {
    const notDispatched = this.#notDispatched(fixed, taskSessionId, requestId);
    if (notDispatched) return notDispatched;
    const identity = { taskSessionId, request_id: requestId };
    const observation = await this.#observeReceiptHistory(fixed, identity, signal, fence, allowStatusLookup);
    if (observation.receipt) {
      return resolveArtifact
        ? this.#resolveResultArtifact(fixed, taskSessionId, requestId, observation.receipt, signal, fence)
        : observation.receipt;
    }
    if (observation.awaitingConfirmation) {
      return { ...fixed, ...identity, state: 'awaiting_confirmation', resultAvailable: false };
    }
    if (!observation.requiresLookup) {
      return { ...fixed, ...identity, state: 'accepted', resultAvailable: false };
    }
    return this.#lookupReceipt(fixed, identity, signal, fence, resolveArtifact);
  }

  async #observeReceiptHistory(fixed, identity, signal, fence, allowStatusLookup) {
    const args = { ...fixed, sessionId: identity.taskSessionId };
    const observation = { sawTruncated: false, localApprovalPending: undefined };
    let cursor;
    let initialStatus;
    let page;
    do {
      page = await this.#loadReceiptPage(args, cursor, signal, fence);
      if (!page) return { requiresLookup: true };
      if (initialStatus === undefined) initialStatus = page.status;
      const canAwait = allowStatusLookup && !cursor && page.status === 'needs_user_input';
      const found = inspectReceiptPage(page.records, identity, observation, canAwait);
      if (found) return found;
      cursor = page.nextCursor;
    } while (cursor);
    return { requiresLookup: allowStatusLookup && shouldRecoverReceipt(initialStatus ?? page.status, identity, observation) };
  }

  async #loadReceiptPage(args, cursor, signal, fence) {
    try {
      return await this.#tool('remote_read_session', cursor ? { ...args, cursor } : args, signal, fence);
    } catch (error) {
      if (signal.aborted || args.sessionId === 'control-bus' || !isSessionNotInWorkspaceError(error)) throw error;
      // 重连后旧会话可能离开工作区。复核当前连接后再走同一目标的账本。
      await this.#current(signal, fence);
      return undefined;
    }
  }

  async #lookupReceipt(fixed, identity, signal, fence, resolveArtifact) {
    const { taskSessionId, request_id: requestId } = identity;
    const fallbackId = `receipt-${randomUUID()}`;
    const receipt = await this.#send(fixed, 'control-bus', { request_id: fallbackId, op: 'request.status',
      args: { targetRequestId: requestId, targetTaskSessionId: taskSessionId } }, signal, fence, { resolveArtifact });
    if (receipt.state !== 'completed') return { ...fixed, ...identity, ...queriedReceipt(receipt, fallbackId) };
    const nested = receipt.result && typeof receipt.result === 'object' ? receipt.result : undefined;
    if (!nested || nested.request_id !== requestId || nested.taskSessionId !== taskSessionId) {
      throw Object.assign(new Error('BRIDGE_RECEIPT_IDENTITY_MISMATCH'), { taskSessionId, state: 'outcome_unknown' });
    }
    if (!resolveArtifact) return nested;
    if (nested.resultArtifact) return this.#resolveResultArtifact(fixed, taskSessionId, requestId, nested, signal, fence);
    return { ...fixed, taskSessionId, ...nested, resultAvailable: nested.resultAvailable === true };
  }
  close() { this.#closed = true; }
}
