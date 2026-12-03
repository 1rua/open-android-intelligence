import { createHash, randomUUID } from 'node:crypto';
import { MAX_RESULT_ARTIFACT_BYTES, inputs, receiptWithoutOldContent, scopedFileChunk, scopedFileIdentity } from './bridge-protocol.mjs';
import { runPhoneSessionTool, selectedPhoneToolConnection, wasBlockedBeforeSend } from './phone-tool-connection.mjs';

export { BRIDGE_PREFIX, parseLoopbackHttpOrigin, registerPhoneMcpRoute } from './bridge-route.mjs';
const RESULT_ARTIFACT_CHUNK_BYTES = 256 * 1024;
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

/** 经固定上游公开 runSessionTool 与受限 scoped 文件载体访问手机，始终显式传手机 target，不选择或切换桌面工作区。 */
export class PhoneMcpBridge {
  #closed = false;
  #ledger = new Map();
  constructor(runtime, authority) { this.runtime = runtime; this.authority = authority; this.epoch = undefined; }
  async bind(signal = new AbortController().signal) {
    await this.#current(signal);
    return this.epoch;
  }
  async #current(signal, fence) {
    if (this.#closed) throw new Error('BRIDGE_AUTHORITY_CHANGED');
    const runtime = typeof this.runtime === 'function' ? this.runtime() : this.runtime;
    if (!runtime) {
      if (this.epoch !== undefined) {
        this.#closed = true;
        this.authority.revoke?.();
        throw new Error('BRIDGE_AUTHORITY_CHANGED');
      }
      throw new Error('BRIDGE_RUNTIME_UNAVAILABLE');
    }
    const epoch = await this.authority.snapshot(runtime, signal);
    if (this.#closed || (typeof this.runtime === 'function' && this.runtime() !== runtime)) {
      this.#closed = true;
      this.authority.revoke?.();
      throw new Error('BRIDGE_AUTHORITY_CHANGED');
    }
    if (this.epoch === undefined) this.epoch = epoch;
    else if (epoch !== this.epoch) {
      this.#closed = true;
      this.authority.revoke?.();
      throw new Error('BRIDGE_AUTHORITY_CHANGED');
    }
    // 单次调用内锁住连接目标与恢复代次，断开、换目标或重连时立即中止；不永久锁死后续新连接上的回执查询。
    if (fence !== undefined) {
      const current = connectionSnapshot(runtime);
      if (!sameConnection(fence, current)) throw new Error('BRIDGE_CONNECTION_CHANGED');
    }
    return runtime;
  }
  async #tool(operation, args, signal, fence, { guardedWrite = false, onSessionCreated } = {}) {
    const runtime = await this.#current(signal);
    const connectionChanged = fence !== undefined && !sameConnection(fence, connectionSnapshot(runtime));
    if (connectionChanged && !guardedWrite) throw new Error('BRIDGE_CONNECTION_CHANGED');
    const result = await runPhoneSessionTool(runtime, operation, args, signal, {
      expectedConnection: fence?.selectedConnection,
      connectionChanged,
    });
    const created = onSessionCreated && result?.status === 'accepted' && typeof result.sessionId === 'string' && result.sessionId;
    // 先保存已受理的任务 ID。发 prompt 前仍须复核原连接，公开响应仍须复核授权。
    if (created) onSessionCreated(result.sessionId);
    const beforeSend = wasBlockedBeforeSend(result);
    await this.#current(signal, created || beforeSend ? undefined : fence);
    if (connectionChanged && !created && !beforeSend) throw new Error('BRIDGE_CONNECTION_CHANGED');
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
    const rows = discovery.workspaces ?? discovery.items ?? [];
    if (!rows.some(row => row.workspaceId === 'phone-capabilities' && (row.backend === undefined || row.backend === 'harness'))) {
      const unavailable = Array.isArray(discovery.unavailable) && discovery.unavailable.some(row => row.backend === 'harness');
      const error = new Error(unavailable ? 'PHONE_WORKSPACE_UNAVAILABLE' : 'PHONE_WORKSPACE_MISSING');
      error.category = unavailable ? 'target_unavailable' : 'target_missing';
      throw error;
    }
  }
  async call(operation, input, signal = new AbortController().signal) {
    if (!Object.hasOwn(inputs, operation)) throw new Error('BRIDGE_OPERATION_UNSUPPORTED');
    const args = inputs[operation].parse(input);
    const runtime = await this.#current(signal);
    const fence = connectionSnapshot(runtime);
    if (operation === 'status') return { available: true, protocol: 1, phoneOnly: true };
    if (operation === 'list_devices') {
      const devices = await runtime.devices(signal); await this.#current(signal, fence);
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
    const fixed = { hostId: args.hostId, backend: 'harness', workspaceId: 'phone-capabilities' };
    if (operation === 'request_result' || operation === 'request_status') {
      const receipt = this.#notDispatched(fixed, args.taskSessionId, args.targetRequestId);
      if (receipt) {
        if (operation === 'request_result') return receipt;
        return { ...fixed, taskSessionId: 'control-bus', request_id: args.request_id, state: 'completed',
          execution: { status: 'succeeded' }, result: receipt };
      }
    }
    const replayId = operation === 'start' ? args.request.request_id
      : operation === 'delivery' || operation === 'cancel' ? args.request_id : undefined;
    const replay = this.#ledger.get(replayId)?.notDispatched;
    if (replay?.hostId !== fixed.hostId) {
      const requiresConnected = operation === 'start' || operation === 'cancel' || (operation === 'delivery' && args.resume !== true);
      await this.#target(args, signal, requiresConnected, fence);
    }
    if (operation === 'delivery') {
      const request = { request_id: args.request_id, op: args.acknowledge ? 'push.ack_delivery' : 'push.read_delivery', args: { deliveryId: args.deliveryId, eventId: args.eventId, payloadDigest: args.payloadDigest } };
      // 任务ID只确定归属；新request_id的ACK可以复用读取任务。恢复必须显式只查询。
      if (args.resume && !args.taskSessionId) throw new Error('TASK_SESSION_REQUIRED');
      return this.#dispatch(fixed, args.taskSessionId, request, signal, args.resume === true, fence);
    }
    if (operation === 'read_artifact') return this.#tool('remote_download_file', { ...fixed, sessionId: args.taskSessionId, path: `artifacts/${args.artifactId}` }, signal, fence);
    if (operation === 'capabilities') return this.#send(fixed, 'control-bus', { request_id: randomUUID(), op: 'phone.capabilities', args: {} }, signal, fence);
    if (operation === 'request_result') return this.#readResult(fixed, args.taskSessionId, args.targetRequestId, signal, fence);
    if (operation === 'request_status') {
      const request = { request_id: args.request_id, op: 'request.status', args: { targetRequestId: args.targetRequestId, targetTaskSessionId: args.taskSessionId } };
      const receipt = await this.#send(fixed, 'control-bus', request, signal, fence);
      if (receipt?.state === 'completed') {
        const nested = receipt.result;
        if (!nested || typeof nested !== 'object' || nested.request_id !== args.targetRequestId || nested.taskSessionId !== args.taskSessionId) {
          throw Object.assign(new Error('BRIDGE_RECEIPT_IDENTITY_MISMATCH'), { taskSessionId: args.taskSessionId, state: 'outcome_unknown' });
        }
      }
      return receipt;
    }
    if (operation === 'cancel') {
      const request = { request_id: args.request_id, op: 'request.cancel', args: { targetRequestId: args.targetRequestId } };
      return this.#dispatch(fixed, args.taskSessionId, request, signal, false, fence);
    }
    if (!operations.has(args.request.op)) throw new Error('CONTROL_OPERATION_UNSUPPORTED');
    if (!args.taskSessionId && !['ui.dump_tree', 'ui.capture_som'].includes(args.request.op)) throw new Error('TASK_SESSION_REQUIRED');
    return this.#dispatch(fixed, args.taskSessionId, args.request, signal, false, fence);
  }
  async #dispatch(fixed, taskSessionId, request, signal, resume = false, fence = undefined) {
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
      if (resume) return this.#readResult(fixed, entry.taskSessionId, key, signal, fence);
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
  async #observe(fixed, entry, request_id, signal, fence) {
    entry.pending = this.#readResult(fixed, entry.taskSessionId, request_id, signal, fence);
    try { return await entry.pending; } finally { entry.pending = undefined; }
  }
  #notDispatched(fixed, taskSessionId, request_id) {
    const receipt = this.#ledger.get(request_id)?.notDispatched;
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
  async #readResultArtifactBytes(fixed, taskSessionId, path, expectedBytes, expectedVersion, signal, fence) {
    const runtime = await this.#current(signal, fence);
    if (typeof runtime.withToolRemote !== 'function' || typeof runtime.remoteTypertGateway !== 'function'
      || typeof runtime.sessionTools?.requireSession !== 'function') {
      throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
    }
    // 自动读取长回执只通过受限 workspaceFiles 载体在内存中读块校验，绝不调用 remote_download_file 在用户 Downloads 留下副本。
    try {
      const bytes = await runtime.withToolRemote(fixed.hostId, signal, async (remote, active) => {
        active.throwIfAborted();
        await this.#current(signal, fence);
        if (!remote?.features?.remoteGateway) {
          throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
        }
        const gateway = runtime.remoteTypertGateway(remote);
        if (!gateway || typeof gateway.invoke !== 'function') {
          throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
        }
        await runtime.sessionTools.requireSession(gateway, { ...fixed, sessionId: taskSessionId }, active);
        const call = async (method, extra = {}) => {
          active.throwIfAborted();
          await this.#current(signal, fence);
          const value = await gateway.invoke({
            namespace: 'workspaceFiles',
            method,
            args: { workspaceFileScopeId: taskSessionId, path, ...extra },
            signal: active,
          });
          active.throwIfAborted();
          await this.#current(signal, fence);
          return value;
        };
        const before = scopedFileIdentity.parse(await call('stat'));
        if (before.bytes !== expectedBytes || before.version !== expectedVersion) {
          throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
        }
        const chunks = [];
        let offset = 0;
        for (;;) {
          const length = Math.min(RESULT_ARTIFACT_CHUNK_BYTES, Math.max(1, before.bytes - offset));
          const chunk = scopedFileChunk.parse(await call('readBytes', { range: { offset, length } }));
          if (chunk.absolutePath !== before.absolutePath
            || chunk.version !== before.version
            || chunk.bytes !== before.bytes
            || chunk.offset !== offset
            || chunk.data.length > length
            || offset + chunk.data.length > before.bytes
            || (chunk.eof ? offset + chunk.data.length !== before.bytes : chunk.data.length === 0)) {
            throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
          }
          chunks.push(Buffer.from(chunk.data.buffer, chunk.data.byteOffset, chunk.data.byteLength));
          offset += chunk.data.length;
          if (chunk.eof) break;
        }
        const after = scopedFileIdentity.parse(await call('stat'));
        if (after.absolutePath !== before.absolutePath || after.version !== before.version || after.bytes !== before.bytes) {
          throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
        }
        active.throwIfAborted();
        await this.#current(signal, fence);
        return Buffer.concat(chunks, before.bytes);
      });
      await this.#current(signal, fence);
      return bytes;
    } catch (error) {
      if (signal.aborted) throw error;
      if (error instanceof Error && PASSTHROUGH_BRIDGE_ERRORS.has(error.message)) throw error;
      await this.#current(signal, fence);
      if (error instanceof Error && (error.code ?? error.message) === 'CONTROL_ARTIFACT_UNAVAILABLE') return null;
      throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
    }
  }
  async #resolveResultArtifact(fixed, taskSessionId, request_id, summary, signal, fence) {
    const ref = summary.resultArtifact;
    if (!ref || typeof ref !== 'object') return { ...fixed, taskSessionId, ...summary };
    const path = ref.path;
    const expectedBytes = ref.bytes;
    const expectedVersion = ref.version;
    if (typeof path !== 'string' || !/^artifacts\/[A-Za-z0-9_-]+$/u.test(path)
      || (ref.artifactId !== undefined && path !== `artifacts/${ref.artifactId}`)
      || !Number.isSafeInteger(expectedBytes) || expectedBytes < 0 || expectedBytes > MAX_RESULT_ARTIFACT_BYTES
      || typeof expectedVersion !== 'string' || !/^sha256:[0-9a-f]{64}$/u.test(expectedVersion)) {
      throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
    }
    const rawBytes = await this.#readResultArtifactBytes(fixed, taskSessionId, path, expectedBytes, expectedVersion, signal, fence);
    if (rawBytes === null) {
      // 文件不可用本身不证明撤权或成功。只回读同一请求一次，不再读取任何文件引用。
      if (summary.state === 'completed' && summary.execution?.status === 'succeeded') {
        signal.throwIfAborted();
        const refreshed = await this.#readResult(fixed, taskSessionId, request_id, signal, fence, { resolveArtifact: false });
        signal.throwIfAborted();
        const checked = receiptWithoutOldContent.safeParse(refreshed);
        if (checked.success && checked.data.request_id === request_id && checked.data.taskSessionId === taskSessionId) {
          return { ...fixed, ...checked.data };
        }
      }
      throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
    }
    if (rawBytes.length !== expectedBytes) {
      throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
    }
    const actualVersion = `sha256:${createHash('sha256').update(rawBytes).digest('hex')}`;
    if (actualVersion !== expectedVersion) {
      throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
    }
    let full;
    try { full = JSON.parse(rawBytes.toString('utf8')); }
    catch { throw Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' }); }
    if (!full || typeof full !== 'object' || Array.isArray(full)
      || full.request_id !== request_id
      || (full.taskSessionId !== undefined && full.taskSessionId !== taskSessionId)) {
      throw Object.assign(new Error('BRIDGE_RECEIPT_IDENTITY_MISMATCH'), { taskSessionId, state: 'outcome_unknown' });
    }
    return { ...fixed, taskSessionId, ...full, resultArtifact: ref };
  }
  async #readResult(fixed, taskSessionId, request_id, signal, fence, { allowStatusLookup = true, resolveArtifact = true } = {}) {
    const notDispatched = this.#notDispatched(fixed, taskSessionId, request_id);
    if (notDispatched) return notDispatched;
    let cursor;
    let history;
    let initialStatus;
    let localApprovalPending;
    let sawTruncated = false;
    let sessionMissing = false;
    do {
      try {
        history = await this.#tool('remote_read_session', { ...fixed, sessionId: taskSessionId, ...(cursor ? { cursor } : {}) }, signal, fence);
      } catch (error) {
        if (signal.aborted) throw error;
        if (taskSessionId !== 'control-bus' && isSessionNotInWorkspaceError(error)) {
          // 手机重启后旧任务退出活动目录，但原最小回执仍在账本中；先复核授权与连接栅栏，再转同一目标的 control-bus 回查。
          await this.#current(signal, fence);
          sessionMissing = true;
          break;
        }
        throw error;
      }
      if (initialStatus === undefined) initialStatus = history.status;
      for (const record of [...(history.records ?? [])].reverse()) {
        if (record.truncated) { sawTruncated = true; continue; }
        let event; try { event = JSON.parse(record.json).event; } catch { continue; }
        const data = event?.data;
        // 历史从新到旧读取，只用同一请求的最后一条确认或轮次事件。
        if (localApprovalPending === undefined && data?.request_id === request_id) {
          if (event.type === 'turn/start' || event.type === 'turn/end') localApprovalPending = false;
          if (data.localOnly === true && data.id === `local-${request_id}`
            && (event.type === 'approval/asked' || event.type === 'approval/decided')) {
            localApprovalPending = event.type === 'approval/asked';
            if (allowStatusLookup && !cursor && !sawTruncated && history.status === 'needs_user_input' && localApprovalPending) {
              return { ...fixed, taskSessionId, request_id, state: 'awaiting_confirmation', resultAvailable: false };
            }
          }
        }
        if (event?.type !== 'assistant/message') continue;
        const content = data?.message?.content;
        const text = content?.find(block => block.type === 'text')?.text;
        let result; try { result = JSON.parse(text); } catch { continue; }
        if (result?.request_id !== request_id) continue;
        if (result.taskSessionId !== undefined && result.taskSessionId !== taskSessionId) {
          throw Object.assign(new Error('BRIDGE_RECEIPT_IDENTITY_MISMATCH'), { taskSessionId, state: 'outcome_unknown' });
        }
        return resolveArtifact ? this.#resolveResultArtifact(fixed, taskSessionId, request_id, result, signal, fence) : result;
      }
      cursor = history.nextCursor;
    } while (cursor);
    if (!sessionMissing) {
      const status = initialStatus ?? history.status;
      const settled = status === 'idle' || status === 'failed';
      // 只有首页的快照同时提供会话状态和事件。旧页的确认记录须回查该请求的当前账本。
      const needsRecoveryLookup = taskSessionId !== 'control-bus' && (sawTruncated || settled);
      if (!allowStatusLookup || (!needsRecoveryLookup && localApprovalPending !== true)) {
        return { ...fixed, taskSessionId, request_id, state: 'accepted', resultAvailable: false };
      }
    }
    const fallbackId = `receipt-${randomUUID()}`;
    const receipt = await this.#send(fixed, 'control-bus', { request_id: fallbackId, op: 'request.status',
      args: { targetRequestId: request_id, targetTaskSessionId: taskSessionId } }, signal, fence, { resolveArtifact });
    // 外层回执属于这次查询。查询没有完成时，原请求状态仍无依据。
    if (receipt.state !== 'completed') {
      return { ...fixed, taskSessionId, request_id, resultAvailable: false, query: {
        request_id: fallbackId, taskSessionId: 'control-bus', state: receipt.state,
        ...(receipt.execution === undefined ? {} : { execution: receipt.execution }),
        ...(receipt.error === undefined ? {} : { error: receipt.error }),
        ...(receipt.receipt === undefined ? {} : { receipt: receipt.receipt }),
      } };
    }
    const nested = receipt.result && typeof receipt.result === 'object' ? receipt.result : undefined;
    if (!nested || nested.request_id !== request_id || nested.taskSessionId !== taskSessionId) {
      throw Object.assign(new Error('BRIDGE_RECEIPT_IDENTITY_MISMATCH'), { taskSessionId, state: 'outcome_unknown' });
    }
    if (!resolveArtifact) return nested;
    if (nested.resultArtifact) {
      return this.#resolveResultArtifact(fixed, taskSessionId, request_id, nested, signal, fence);
    }
    return { ...fixed, taskSessionId, ...nested, resultAvailable: nested.resultAvailable === true };
  }
  close() { this.#closed = true; }
}
