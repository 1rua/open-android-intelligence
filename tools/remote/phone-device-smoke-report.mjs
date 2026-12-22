import fs from 'node:fs';
import { isId } from '../../integrations/skills/oai-phone-control/scripts/bindings.mjs';

const states = new Set(['completed', 'failed', 'denied', 'awaiting_confirmation', 'running', 'outcome_unknown', 'cancelled', 'not_dispatched']);
// 手机端已明确限制操作时，保留原因并结束本轮验收，后续步骤不再发起请求。
const stopReasons = new Set([
  'LOCAL_CONTROL_PAUSED', 'PHONE_BACKGROUND_DISABLED', 'SCREEN_DEVICE_LOCKED', 'LOCAL_EMERGENCY_STOP',
  'LOCAL_AUTHORIZATION_CHANGED', 'LOCAL_USER_REJECTED', 'SYSTEM_PERMISSION_REVOKED',
  'PHONE_CONTROL_DISABLED', 'PHONE_REBIND_REQUIRED', 'PHONE_REAUTHORIZATION_REQUIRED',
  'PHONE_STATUS_REQUIRED', 'DEVICE_SELECTION_REQUIRED',
]);
const interrupted = new Set(['denied', 'awaiting_confirmation', 'cancelled', 'not_dispatched']);
const safeErrors = new Set([
  ...stopReasons,
  'PHONE_TIMEOUT', 'PORT_BUSY', 'INTERRUPTED', 'DEVICE_MISMATCH',
  'INVALID_BINDING', 'INSECURE_BINDING', 'BINDING_UNAVAILABLE', 'BINDING_CHANGED', 'INVALID_CLIENT_LIST',
  'LOCAL_CAPABILITY_DISABLED', 'LOCAL_READ_ONLY',
  'ACCESSIBILITY_SERVICE_UNAVAILABLE', 'NOTIFICATION_LISTENER_UNAVAILABLE',
  'NOTIFICATION_ACCESS_REQUIRED', 'READ_SMS_REQUIRED', 'READ_CALL_LOG_REQUIRED',
  'SNAPSHOT_STALE', 'SCREEN_REDACTION_UNPROVABLE', 'SCREEN_LOCAL_UI_CHANGED',
  'SCREEN_WINDOW_UNAVAILABLE', 'SCREEN_CAPTURE_STALE_FRAME', 'SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED',
  'SCREEN_TARGET_NOT_SCROLLABLE', 'SCREEN_STATE_UNAVAILABLE', 'SCREEN_LOCAL_UI_LAYOUT_TIMEOUT',
  'IMAGE_CLEANUP_FAILED',
]);

// 只允许预定义的字段进入报告。错误、节点或短信中出现的任意额外文字不能写到终端。
class CheckFailure extends Error {
  constructor(reason, verdict = 'FAILED', state) {
    super(reason);
    this.record = { verdict, reason, state };
  }
}

export function requireFact(condition, reason, verdict) {
  if (!condition) throw new CheckFailure(reason, verdict);
}

// 采用 Skill 的设备标识格式，并确保后续回执仍来自同一台手机。
export function requireMatchingDevice(reply, deviceId) {
  requireFact(isId(reply?.deviceId) && (deviceId === undefined || deviceId === reply.deviceId), 'DEVICE_MISMATCH');
}

export function failureRecord(error) {
  if (error instanceof CheckFailure) return error.record;
  const reason = safeErrors.has(error?.message) ? error.message : 'CHECK_FAILED';
  if (reason === 'PHONE_STATUS_REQUIRED') return { verdict: 'BLOCKED', reason };
  return { verdict: 'FAILED', reason };
}

// 已派发后才暂停时结果仍不确定，保留失败状态，不以权限阻断掩盖。
function blocked(state, reason) {
  if (state === 'not_dispatched') return reason === 'DEVICE_SELECTION_REQUIRED';
  if (interrupted.has(state)) return true;
  if (state !== 'failed') return false;
  return stopReasons.has(reason) || ['SCREEN_REDACTION_UNPROVABLE', 'SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED'].includes(reason);
}

export function completed(reply) {
  const state = states.has(reply?.state) ? reply.state : 'invalid';
  if (state === 'completed') return reply;
  const reason = safeErrors.has(reply?.error) ? reply.error : 'ACTION_NOT_COMPLETED';
  throw new CheckFailure(reason, blocked(state, reason) ? 'BLOCKED' : 'FAILED', state);
}

const uuid = /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/;
const modes = new Set(['manual', 'read_only', 'automatic']);
const bindings = new Set(['verified', 'saved', 'pending', 'unbound', 'invalid', 'rebind_required', 'reauthorization_required']);
const statusBlocked = new Set([
  'PHONE_TIMEOUT', 'PHONE_STATUS_REQUIRED', 'PHONE_REBIND_REQUIRED', 'PHONE_REAUTHORIZATION_REQUIRED', 'PHONE_PROOF_REJECTED',
]);
const bindingErrors = new Set(['INVALID_BINDING', 'INSECURE_BINDING', 'BINDING_UNAVAILABLE']);
const hostErrors = new Set(['HOST_STATUS_TIMEOUT', 'HOST_STATUS_UNAVAILABLE', 'INVALID_CLIENT_LIST']);
const routes = new Set(['LAN', 'P2P', 'TURN', 'Relay']);

function boolean(value) {
  requireFact(typeof value === 'boolean', 'INVALID_STATUS');
  return value;
}

export function statusFields(result) {
  const permissions = {};
  for (const key of ['accessibility', 'notifications', 'readSms', 'sendSms', 'readPhoneState', 'readCallLog']) {
    permissions[key] = boolean(result?.permissions?.[key]);
  }
  const policies = {};
  for (const key of ['screen', 'notification', 'sms', 'call']) {
    const entry = result?.policies?.[key];
    requireFact(modes.has(entry?.mode), 'INVALID_STATUS');
    policies[key] = { enabled: boolean(entry.enabled), mode: entry.mode };
  }
  return { locked: boolean(result.locked), emergencyStopped: boolean(result.emergencyStopped), permissions, policies };
}

function deviceStatus(row) {
  requireMatchingDevice(row);
  const { deviceId, requestId, binding, connected, responded, mode, state, error } = row;
  const target = { deviceId, responded: responded === true, ...(connected === true && { connected }),
    ...(routes.has(mode) && { mode }), ...(bindings.has(binding) && { binding }), ...(uuid.test(requestId) && { requestId }) };
  try {
    if (state === 'not_dispatched' && statusBlocked.has(error)) return { ...target, verdict: 'BLOCKED', state, reason: error };
    const result = completed(row).result;
    requireFact(binding === 'verified' && responded === true && uuid.test(requestId), 'INVALID_STATUS');
    return { ...target, verdict: 'VERIFIED', state: 'completed', ...statusFields(result) };
  } catch (failure) {
    return { ...target, ...failureRecord(failure) };
  }
}

function batchVerdict(results, bindingError, truncated) {
  const attempted = results.filter(row => row.requestId);
  if (bindingErrors.has(bindingError) || results.some(row => row.verdict === 'FAILED')) return { verdict: 'FAILED' };
  if (!attempted.length) return { verdict: 'BLOCKED', reason: 'PHONE_STATUS_REQUIRED' };
  if (truncated || attempted.some(row => row.verdict === 'BLOCKED')) return { verdict: 'BLOCKED' };
  return { verdict: 'VERIFIED' };
}

export function batchStatusReport(reply) {
  const { scope, devices, hostError, bindingError, truncated } = reply;
  requireFact(['bindings_and_phone_probes', 'host_bindings_and_phone_probes'].includes(scope) && Array.isArray(devices), 'INVALID_STATUS');
  const results = devices.map(deviceStatus);
  const invalid = bindingErrors.has(bindingError);
  const status = reply.state === 'completed' ? batchVerdict(results, bindingError, truncated) : failureRecord(Error(reply.error));
  return { ...status, scope, devices: results,
    ...(hostErrors.has(hostError) && { hostError }), ...(invalid && { bindingError }), ...(truncated === true && { truncated }) };
}

// 文件出错须终止整轮检查，不能当作一次手机拒绝后继续派发。
class EvidenceFailure extends CheckFailure {}

class Evidence {
  #fd;

  constructor(path) {
    try {
      this.#fd = fs.openSync(path, 'wx', 0o600);
    } catch {
      throw new EvidenceFailure('EVIDENCE_OPEN_FAILED');
    }
  }

  write(record) {
    try {
      fs.writeFileSync(this.#fd, JSON.stringify({ atMs: Date.now(), ...record }) + '\n');
      fs.fsyncSync(this.#fd);
    } catch {
      throw new EvidenceFailure('EVIDENCE_WRITE_FAILED');
    }
  }

  async request(call, command, runtime) {
    const { op, deviceId } = command;
    let requestId;
    const onRequest = id => {
      requireFact(!requestId && typeof id === 'string' && uuid.test(id), 'INVALID_REQUEST_ID');
      requestId = id;
      // 先存下用于查单的编号。此后若硬中断，无法断言手机是否领走了任务。
      this.write({ event: 'prepared', op, requestId, state: 'outcome_unknown' });
    };
    try {
      const reply = await call(command, { ...runtime, onRequest });
      return this.#receipt(op, deviceId, requestId, reply);
    } catch (error) {
      if (!requestId || error instanceof EvidenceFailure) throw error;
      // 记录编号后连接中断，或收到的内容无法和请求对应，都只能按结果未知处理。
      throw new CheckFailure(failureRecord(error).reason, 'FAILED', 'outcome_unknown');
    }
  }

  #receipt(op, deviceId, requestId, reply) {
    // 未选择手机等前置错误发生在监听前，没有可关联的请求编号。
    if (!requestId && reply?.state === 'not_dispatched') return reply;
    requireFact(requestId && reply?.requestId === requestId, 'REQUEST_ID_MISMATCH');
    requireFact(states.has(reply.state), 'INVALID_RECEIPT');
    requireMatchingDevice(reply, deviceId);
    this.write({ event: 'receipt', op, requestId, state: reply.state });
    return reply;
  }

  check(check, { verdict, reason }) {
    this.write({ event: 'check', check, verdict, reason });
  }

  close() {
    try {
      fs.closeSync(this.#fd);
    } catch {
      throw new EvidenceFailure('EVIDENCE_CLOSE_FAILED');
    }
  }
}

export async function withEvidence(path, run) {
  if (path === undefined) return run();
  const evidence = new Evidence(path);
  try {
    const report = await run(evidence);
    evidence.write({ event: 'summary', verdict: report.verdict });
    return report;
  } finally {
    evidence.close();
  }
}

export function checkRecorder(checks, evidence) {
  let stopped = false;
  return async (name, operation) => {
    try {
      requireFact(!stopped, 'STOPPED', 'BLOCKED');
      checks[name] = { verdict: 'VERIFIED', ...await operation() };
    } catch (error) {
      if (error instanceof EvidenceFailure) throw error;
      const record = failureRecord(error);
      checks[name] = record;
      // 本地预检发现单项权限关闭时只跳过该项。手机中断请求或绑定失效时整轮停止。
      if (record.verdict === 'FAILED' || stopReasons.has(record.reason) || interrupted.has(record.state)) stopped = true;
    }
    evidence?.check(name, checks[name]);
  };
}
