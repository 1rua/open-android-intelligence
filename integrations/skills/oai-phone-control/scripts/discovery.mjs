import { randomUUID } from 'node:crypto';
import { isBindingReadError, readBindings } from './bindings.mjs';
import { isId, isObject, verified } from './exchange.mjs';

const proofRanks = { unsigned: 0, pending: 1, active: 2 };
const controlCharacters = /[\u0000-\u001f\u007f-\u009f]/gu;
const maxUnverifiedCandidates = 128;
const maxChallenges = 128;

function isNameWithinLimit(value) {
  return typeof value === 'string' && Buffer.byteLength(value) <= 128;
}

function validName(value) {
  return isNameWithinLimit(value) && value.trim() && value.search(controlCharacters) === -1;
}

// 只接收本机控制入口给出的客户端快照，避免将完整的账户和配置输出给模型。
function clientRow(client) {
  if (!isObject(client) || !isId(client.deviceId) || !isNameWithinLimit(client.name)) throw Error('INVALID_CLIENT_LIST');
  const { deviceId, platform, mode } = client;
  const name = displayName(client.name);
  if (mode !== undefined && !['LAN', 'P2P', 'TURN', 'Relay'].includes(mode)) throw Error('INVALID_CLIENT_LIST');
  if (!validPlatform(platform)) throw Error('INVALID_CLIENT_LIST');
  return { deviceId, name, connected: true, responded: false, binding: 'unbound',
    ...(platform && { platform }), ...(mode && { mode }) };
}

function clientRows(clients) {
  if (!Array.isArray(clients)) throw Error('INVALID_CLIENT_LIST');
  const rows = new Map();
  for (const client of clients) {
    const row = clientRow(client);
    rows.set(row.deviceId, row);
  }
  return rows;
}

function displayName(raw) {
  return raw.replace(controlCharacters, ' ').replace(/[\u2028\u2029]/gu, ' ').trim();
}

function validPlatform(value) {
  return value === undefined || (typeof value === 'string' && /^[a-z0-9][a-z0-9._-]{0,63}$/.test(value));
}

function mergePhone(phone, client = {}) {
  const { error, name: registeredName, ...clientInfo } = client;
  const { binding, name: reportedName } = phone;
  const name = binding === 'verified' && reportedName ? reportedName : registeredName || reportedName;
  // 绑定状态和错误原因取自同一次核验，主机目录补充设备信息。
  const row = { ...phone, ...clientInfo, name, binding, responded: true };
  if (reportedName && reportedName !== name) row.reportedName = reportedName;
  if (registeredName && registeredName !== name) row.registeredName = registeredName;
  return row;
}

function matches(binding, message, proof) {
  return binding && verified(binding.key, message, proof);
}

function keepPrevious(previous, rank, deviceName) {
  if (!previous) return false;
  if (previous.rank !== rank) return previous.rank > rank;
  // 旧协议只确认 ID，不用空名称清除同一绑定已验签的名称。
  return !deviceName && Boolean(previous.phone.name);
}

// 发现只采集本次监听期间的响应，不创建绑定，也不交付控制任务。
export class Discovery {
  #challenges = new Map();
  #devices = new Map();
  #unverifiedCandidates = new Set();
  #truncated = false;
  #clients;
  #hostError;
  #directory;

  constructor(job, { directory }) {
    this.job = job;
    this.#directory = directory;
    if (!Object.keys(job.args).length) return;
    const { connectedClients } = job.args;
    if (Object.keys(job.args).length !== 1) throw Error('INVALID_CLIENT_LIST');
    this.#setClients(connectedClients);
  }

  // 由已授权的本机入口提供控制函数。目录读取与探测共用时限，拒绝时仍能列出实际响应。
  async readHost(hostControl, signal) {
    if (!hostControl || this.#clients || this.job.op !== 'devices') return;
    this.#hostError = 'HOST_STATUS_TIMEOUT';
    try {
      const status = await hostControl('status', {}, signal);
      this.#setClients(status?.host?.connectedClients);
      this.#hostError = undefined;
    } catch (error) {
      this.#hostError = error?.message === 'INVALID_CLIENT_LIST' ? 'INVALID_CLIENT_LIST' : 'HOST_STATUS_UNAVAILABLE';
    }
  }

  #setClients(clients) {
    this.#clients = clientRows(clients);
    for (const deviceId of this.#unverifiedCandidates) {
      if (this.#clients.has(deviceId)) this.#unverifiedCandidates.delete(deviceId);
    }
  }

  #binding(deviceId) {
    try {
      return readBindings(this.#directory, deviceId).get(deviceId);
    } catch (failure) {
      const error = failure.message;
      if (!isBindingReadError(error)) throw failure;
      // 发现可以列出记录异常的设备，但不能把损坏的绑定当成可重新配对的空记录。
      return { error };
    }
  }

  #snapshot() {
    const rows = new Map();
    for (const row of this.#clients?.values() ?? []) {
      const record = this.#binding(row.deviceId);
      // 主机快照中的设备也保留本机读取绑定时的具体错误。
      if (record?.error) {
        rows.set(row.deviceId, { ...row, binding: 'invalid', error: record.error });
        continue;
      }
      rows.set(row.deviceId, record ? { ...row, binding: record.active ? 'saved' : 'pending' } : row);
    }
    for (const [deviceId, { phone }] of this.#devices) {
      rows.set(deviceId, mergePhone(phone, rows.get(deviceId)));
    }
    return [...rows.values()];
  }

  claim(input) {
    const { deviceId, nonce, discovery, challenge } = input;
    if (!isId(deviceId) || !isId(nonce)) return { status: 400 };
    if (challenge !== undefined) return this.#identify(input);
    if (input.proof !== undefined || (discovery !== undefined && discovery !== true)) return { status: 400 };
    // 旧手机没有发现分支，未绑定时只能记录候选 ID，绝不向它发送绑定材料。
    if (!discovery && input.bindingMissing === true) return this.#record(deviceId, '', undefined);
    if (this.#challenges.size >= maxChallenges) return this.#rejectOverflow();
    const id = randomUUID();
    this.#challenges.set(id, { deviceId, nonce, discovery });
    return { status: 200, body: { discovery, challenge: id } };
  }

  #identify({ deviceId, nonce, challenge, discovery, deviceName, proof }) {
    const entry = this.#challenges.get(challenge);
    if (!entry || entry.deviceId !== deviceId || entry.nonce !== nonce || entry.discovery !== discovery) {
      return { status: 403 };
    }
    this.#challenges.delete(challenge);
    if (!discovery) {
      if (!proof) return { status: 403 };
      return this.#record(deviceId, '', proof, `claim:${deviceId}:${nonce}:${challenge}`);
    }
    if (!validName(deviceName)) return { status: 400 };
    return this.#record(deviceId, deviceName, proof, `discovery:${deviceId}:${nonce}:${challenge}:${deviceName}`);
  }

  #record(deviceId, deviceName, proof, message) {
    const { binding, error, rank = proofRanks.unsigned } = this.#verify(deviceId, message, proof) ?? {};
    if (!binding) return { status: 403 };
    if (keepPrevious(this.#devices.get(deviceId), rank, deviceName)) return { status: 204 };
    if (!this.#admitDevice(deviceId, rank)) return this.#rejectOverflow();
    // 验签使用手机发来的原名，合并目录和响应时才统一为单行名称。
    const phone = { deviceId, platform: 'android', name: displayName(deviceName), binding, responded: true, ...(error && { error }) };
    this.#devices.set(deviceId, { phone, rank });
    return { status: 204 };
  }

  // 只限制目录外的未核验新候选。已有响应和凭本机密钥核验的手机仍可参与发现。
  #admitDevice(deviceId, rank) {
    if (rank > proofRanks.unsigned) {
      this.#unverifiedCandidates.delete(deviceId);
      return true;
    }
    if (this.#clients?.has(deviceId) || this.#devices.has(deviceId)) return true;
    if (this.#unverifiedCandidates.size >= maxUnverifiedCandidates) return false;
    this.#unverifiedCandidates.add(deviceId);
    return true;
  }

  // 即使只有一台手机已响应，拒收过其他候选也不能据此自动选机。
  #rejectOverflow() {
    this.#truncated = true;
    return { status: 429 };
  }

  #verify(deviceId, message, proof) {
    const record = this.#binding(deviceId);
    if (record?.error) return { binding: 'invalid', error: record.error };
    if (!record) return { binding: proof === undefined ? 'unbound' : 'reauthorization_required' };
    if (proof === undefined) return { binding: record.active ? 'rebind_required' : 'pending' };
    if (matches(record.active, message, proof)) return { binding: 'verified', rank: proofRanks.active };
    if (matches(record.pending, message, proof)) return { binding: 'pending', rank: proofRanks.pending };
    return undefined;
  }

  result() {
    return { status: 403 };
  }

  complete() {
    const scope = this.#clients ? 'host_and_phone_probes' : 'phone_probes';
    return { state: 'completed', scope, devices: this.#snapshot(),
      ...(this.#truncated && { truncated: true }),
      ...(this.#hostError && { hostError: this.#hostError }) };
  }
}
