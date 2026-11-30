import { createHash, randomBytes, randomUUID, timingSafeEqual } from 'node:crypto';
import { z } from 'zod';
import { runPhoneSessionTool, selectedPhoneToolConnection, wasBlockedBeforeSend } from './phone-tool-connection.mjs';

export const BRIDGE_PREFIX = '/oai-android-mcp/v1';
const MAX_RESULT_ARTIFACT_BYTES = 50 * 1024 * 1024;
const RESULT_ARTIFACT_CHUNK_BYTES = 256 * 1024;
const id = z.string().min(1).max(256);
const requestId = z.string().regex(/^[A-Za-z0-9_-]{16,128}$/u);
const target = z.object({ hostId: id, backend: z.literal('harness'), workspaceId: z.literal('phone-capabilities') }).strict();
const binding = target.extend({ taskSessionId: id });
const envelope = z.object({ request_id: requestId, op: z.string(), args: z.record(z.string(), z.unknown()) }).strict();
const scopedFileIdentity = z.object({
  absolutePath: z.string().min(1),
  version: z.string().min(1),
  bytes: z.number().int().min(0).max(MAX_RESULT_ARTIFACT_BYTES),
});
const scopedFileChunk = scopedFileIdentity.extend({
  offset: z.number().int().min(0),
  data: z.instanceof(Uint8Array),
  eof: z.boolean(),
});
const completedReceipt = z.object({
  request_id: requestId,
  taskSessionId: id,
  state: z.literal('completed'),
  execution: z.object({ status: z.literal('succeeded') }).strict(),
  error: z.null().optional(),
}).strict();
const receiptWithoutOldContent = z.discriminatedUnion('resultAvailable', [
  completedReceipt.extend({ resultAvailable: z.literal(false) }),
  completedReceipt.extend({
    resultAvailable: z.literal(true),
    result: z.object({ performed: z.boolean() }).strict(),
    ui: z.object({
      snapshotId: z.null(), nodes: z.tuple([]).optional(), packageName: z.null().optional(), foregroundPackage: z.null().optional(),
      observationError: z.literal('LOCAL_AUTHORIZATION_CHANGED'),
      settled: z.boolean().optional(), reason: z.enum(['quiet', 'timeout']).optional(),
    }).strict(),
    artifacts: z.tuple([]),
  }),
]);
const inputs = {
  status: z.object({}).strict(),
  list_devices: z.object({}).strict(),
  capabilities: target,
  start: target.extend({ taskSessionId: id.optional(), request: envelope }),
  request_status: binding.extend({ targetRequestId: requestId, request_id: requestId }),
  cancel: binding.extend({ targetRequestId: requestId, request_id: requestId }),
  read_artifact: binding.extend({ artifactId: z.string().regex(/^[A-Za-z0-9_-]+$/u) }),
  request_result: binding.extend({ targetRequestId: requestId }),
  delivery: target.extend({ taskSessionId: id.optional(), resume: z.boolean().optional(), request_id: requestId, deliveryId: z.string().regex(/^delivery_[0-9a-f]{32}$/u), eventId: z.string().regex(/^push_[0-9a-f]{64}$/u), payloadDigest: z.string().regex(/^sha256:[0-9a-f]{64}$/u), acknowledge: z.boolean() }),
};
const operations = new Set(['ui.dump_tree', 'ui.capture_som', 'ui.tap', 'ui.long_press', 'ui.swipe', 'ui.input_text',
  'ui.global_action', 'ui.scroll', 'ui.drag', 'ui.launch_app', 'plugin.invoke']);
const diagnosticOperations = new Set(['status', 'list_devices', 'capabilities', 'request_status', 'request_result', 'read_artifact']);
const loopbackAddresses = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1']);
const loopbackHosts = new Set(['127.0.0.1', '::1', '[::1]']);
const LOOPBACK_HTTP_ORIGIN_PATTERN = /^http:\/\/(127\.0\.0\.1|\[::1\])(?::([1-9]\d{0,4}))?\/?$/u;
const PASSTHROUGH_BRIDGE_ERRORS = new Set([
  'BRIDGE_AUTHORITY_CHANGED',
  'BRIDGE_AUTHORITY_UNAVAILABLE',
  'BRIDGE_CONNECTION_CHANGED',
  'BRIDGE_RUNTIME_UNAVAILABLE',
  'DSH_AUTHORIZATION_CONTROL_REQUIRED',
]);

/** 解析并严格校验本机回环 HTTP origin；http 默认端口 80 在 WHATWG URL 中规范化为空串。 */
export function parseLoopbackHttpOrigin(origin) {
  if (typeof origin !== 'string' || !origin) return undefined;
  const match = LOOPBACK_HTTP_ORIGIN_PATTERN.exec(origin);
  if (!match || match[0] !== origin) return undefined;
  const [, urlHost, explicitPort] = match;
  let parsed;
  try { parsed = new URL(origin); } catch { return undefined; }
  if (parsed.protocol !== 'http:' || parsed.hostname !== urlHost
    || parsed.username || parsed.password || parsed.pathname !== '/' || parsed.search || parsed.hash) {
    return undefined;
  }
  const port = parsed.port === '' ? 80 : Number(parsed.port);
  if (!Number.isInteger(port) || port < 1 || port > 65535) return undefined;
  if (explicitPort !== undefined && Number(explicitPort) !== port) return undefined;
  return {
    url: parsed,
    host: urlHost === '[::1]' ? '::1' : urlHost,
    urlHost,
    port,
  };
}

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
    if (!(operation in inputs)) throw new Error('BRIDGE_OPERATION_UNSUPPORTED');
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

function headerValue(req, name) {
  const value = req.headers[name];
  return typeof value === 'string' ? value : Array.isArray(value) ? value[0] : undefined;
}

function writeJson(res, status, payload) {
  res.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
  res.end(JSON.stringify(payload));
}

function failureCode(error) {
  if (error instanceof z.ZodError) return 'BRIDGE_INPUT_INVALID';
  if (error instanceof Error) {
    const code = error.code ?? error.message;
    if (typeof code === 'string' && /^[A-Z0-9_]+$/u.test(code)) return code;
  }
  return 'BRIDGE_CALL_FAILED';
}

function bridgeFailure(res, status, error) {
  const code = failureCode(error);
  writeJson(res, status, { ok: false, error: { code, message: '手机工具调用失败，请核对授权与原请求状态。', ...(typeof error?.taskSessionId === 'string' ? { taskSessionId: error.taskSessionId } : {}) } });
}

/** 注册到 DSH 已有 WebServer；该模块不创建 HTTP/WS 监听器。 */
export function registerPhoneMcpRoute({ webServer, connection, bridge, bearer = randomBytes(32).toString('base64url') }) {
  if (typeof connection.requestRejection !== 'function') throw new Error('DSH_LOCAL_REQUEST_VALIDATOR_REQUIRED');
  if (typeof webServer.register !== 'function' || typeof webServer.getOrigin !== 'function') throw new Error('DSH_WEB_SERVER_REQUIRED');
  if (!Number.isInteger(webServer.port) || webServer.port < 1 || webServer.port > 65535 || !loopbackHosts.has(webServer.host)) throw new Error('DSH_WEB_SERVER_LOOPBACK_REQUIRED');
  if (typeof bearer !== 'string' || !/^[A-Za-z0-9._~-]{16,256}$/u.test(bearer)) throw new Error('BRIDGE_BEARER_INVALID');
  const origin = webServer.getOrigin();
  const parsedOrigin = parseLoopbackHttpOrigin(origin);
  const expectedServerHost = webServer.host === '[::1]' ? '::1' : webServer.host;
  if (!parsedOrigin || parsedOrigin.url.protocol !== webServer.protocol
    || parsedOrigin.host !== expectedServerHost || parsedOrigin.port !== webServer.port) {
    throw new Error('DSH_WEB_SERVER_ORIGIN_INVALID');
  }
  const normalizedUrlHost = parsedOrigin.urlHost.toLowerCase();
  const allowedHosts = parsedOrigin.port === 80
    ? new Set([normalizedUrlHost, `${normalizedUrlHost}:80`])
    : new Set([`${normalizedUrlHost}:${parsedOrigin.port}`]);
  const token = Buffer.from(bearer, 'utf8');
  let closed = false;
  let revoked = false;
  let disposed = false;
  const disposeOnce = async () => {
    if (disposed) return;
    disposed = true;
    await dispose();
  };
  const dispose = webServer.register({ kind: 'prefix', path: BRIDGE_PREFIX, async handler(req, res) {
    // 本路由服务 OAI 自己的本机 Stdio，而不是浏览器；不能把 DSH 的 Cookie/API Peer
    // 校验结果当作本通道认证。DSH 通用/Remote 路由的 requestRejection 保持不变。
    const host = headerValue(req, 'host');
    const supplied = headerValue(req, 'authorization');
    const webOrigin = headerValue(req, 'origin');
    const fetchSite = headerValue(req, 'sec-fetch-site');
    const local = loopbackAddresses.has(req.socket?.remoteAddress);
    if (!local) { bridgeFailure(res, 403, new Error('BRIDGE_LOOPBACK_REQUIRED')); return; }
    if (host === undefined || !allowedHosts.has(host.toLowerCase())) { bridgeFailure(res, 403, new Error('BRIDGE_HOST_REJECTED')); return; }
    if (webOrigin !== undefined || fetchSite !== undefined) { bridgeFailure(res, 403, new Error('BRIDGE_WEB_ORIGIN_REJECTED')); return; }
    if (closed) { bridgeFailure(res, 410, new Error('BRIDGE_CLOSED')); return; }
    if (revoked) { bridgeFailure(res, 409, new Error('BRIDGE_AUTHORITY_CHANGED')); return; }
    if (supplied === undefined || !/^Bearer [A-Za-z0-9._~-]+$/u.test(supplied)) { bridgeFailure(res, 401, new Error('BRIDGE_AUTHORIZATION_REJECTED')); return; }
    const actual = Buffer.from(supplied.slice(7), 'utf8');
    if (actual.length !== token.length || !timingSafeEqual(actual, token)) { bridgeFailure(res, 401, new Error('BRIDGE_AUTHORIZATION_REJECTED')); return; }
    const rawUrl = req.url;
    const operationPrefix = `${BRIDGE_PREFIX}/`;
    const operation = typeof rawUrl === 'string' && rawUrl.startsWith(operationPrefix) ? rawUrl.slice(operationPrefix.length) : undefined;
    if (req.method !== 'POST' || !operation || operation.includes('/') || operation.includes('?') || operation.includes('#') || !Object.hasOwn(inputs, operation)) { bridgeFailure(res, 404, new Error('BRIDGE_ROUTE_NOT_FOUND')); return; }
    if (headerValue(req, 'content-type')?.split(';', 1)[0]?.trim().toLowerCase() !== 'application/json') { bridgeFailure(res, 415, new Error('BRIDGE_CONTENT_TYPE_REQUIRED')); return; }
    const abort = new AbortController(); req.on('close', () => { if (!req.complete) abort.abort(); });
    const parts = []; let size = 0;
    try {
      for await (const part of req) {
        const chunk = Buffer.from(part); size += chunk.length;
        if (size > 2 * 1024 * 1024) { bridgeFailure(res, 413, new Error('BRIDGE_MESSAGE_TOO_LARGE')); abort.abort(); return; }
        parts.push(chunk);
      }
      let input; try { input = JSON.parse(Buffer.concat(parts).toString('utf8')); } catch { bridgeFailure(res, 400, new Error('BRIDGE_BODY_INVALID')); return; }
      const value = await bridge.call(operation, input, abort.signal);
      if (revoked) throw new Error('BRIDGE_AUTHORITY_CHANGED');
      if (closed) throw new Error('BRIDGE_CLOSED');
      writeJson(res, 200, { ok: true, value });
    } catch (error) {
      if (abort.signal.aborted && !res.headersSent) return;
      const code = failureCode(error);
      // 诊断保留真实安全 HTTP 状态；固定工具操作维持既有 200 + ok:false 结果映射。
      const status = diagnosticOperations.has(operation)
        ? code === 'BRIDGE_AUTHORIZATION_REJECTED' ? 401 : ['BRIDGE_HOST_REJECTED', 'BRIDGE_WEB_ORIGIN_REJECTED', 'BRIDGE_LOOPBACK_REQUIRED'].includes(code) ? 403
          : ['BRIDGE_RUNTIME_UNAVAILABLE', 'BRIDGE_AUTHORITY_UNAVAILABLE', 'BRIDGE_AUTHORITY_CHANGED'].includes(code) ? 409 : code === 'BRIDGE_CLOSED' ? 410 : 200
        : 200;
      bridgeFailure(res, status, error);
    }
  } });
  return {
    bearer,
    origin,
    close: async () => { closed = true; bridge.close(); token.fill(0); await disposeOnce(); },
    revoke: async () => { revoked = true; bridge.close(); token.fill(0); await disposeOnce(); },
  };
}
