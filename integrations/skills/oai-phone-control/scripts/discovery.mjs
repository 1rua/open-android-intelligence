import { randomUUID } from 'node:crypto';
import { readBindings } from './bindings.mjs';
import { isId, isObject, verified } from './exchange.mjs';

function validName(value) {
  return typeof value === 'string' && value.trim() && Buffer.byteLength(value) <= 128 &&
    !/[\u0000-\u001f\u007f-\u009f]/u.test(value);
}

// 只接收本机控制入口给出的客户端快照，避免将完整的账户和配置输出给模型。
function clientRow(client) {
  if (!isObject(client) || !isId(client.deviceId)) throw Error('INVALID_CLIENT_LIST');
  const { deviceId, platform, mode } = client;
  const name = displayName(client.name);
  if (mode !== undefined && !['LAN', 'P2P', 'TURN', 'Relay'].includes(mode)) throw Error('INVALID_CLIENT_LIST');
  if (!validPlatform(platform)) throw Error('INVALID_CLIENT_LIST');
  return { deviceId, name, connected: true, responded: false, binding: 'unbound',
    ...(platform && { platform }), ...(mode && { mode }) };
}

function displayName(raw) {
  if (typeof raw !== 'string' || Buffer.byteLength(raw) > 128) throw Error('INVALID_CLIENT_LIST');
  return raw.replace(/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/gu, ' ').trim();
}

function validPlatform(value) {
  return value === undefined || (typeof value === 'string' && /^[a-z0-9][a-z0-9._-]{0,63}$/.test(value));
}

function mergePhone(client, phone) {
  const { binding, name: reportedName } = phone;
  const name = binding === 'verified' && reportedName ? reportedName : client?.name || reportedName;
  const row = { ...phone, ...client, name, binding, responded: true };
  if (reportedName && reportedName !== name) row.reportedName = reportedName;
  if (client?.name && client.name !== name) row.registeredName = client.name;
  return row;
}

function matches(binding, message, proof) {
  return binding && verified(binding.key, message, proof);
}

// 发现只采集本次监听期间的响应，不创建绑定，也不交付控制任务。
export class Discovery {
  #challenges = new Map();
  #devices = new Map();
  #clients;
  #hostError;
  #directory;

  constructor(job, { directory }) {
    this.job = job;
    this.#directory = directory;
    if (!Object.keys(job.args).length) return;
    const { connectedClients } = job.args;
    if (!Array.isArray(connectedClients) || Object.keys(job.args).length !== 1) throw Error('INVALID_CLIENT_LIST');
    this.#clients = connectedClients.map(clientRow);
  }

  // 由已授权的本机入口提供控制函数。目录读取与探测共用时限，拒绝时仍能列出实际响应。
  async readHost(hostControl, signal) {
    if (!hostControl || this.#clients || this.job.op !== 'devices') return;
    this.#hostError = 'HOST_STATUS_TIMEOUT';
    try {
      const status = await hostControl('status', {}, signal);
      const clients = status?.host?.connectedClients;
      if (!Array.isArray(clients)) throw Error('INVALID_CLIENT_LIST');
      this.#clients = clients.map(clientRow);
      this.#hostError = undefined;
    } catch (error) {
      this.#hostError = error?.message === 'INVALID_CLIENT_LIST' ? 'INVALID_CLIENT_LIST' : 'HOST_STATUS_UNAVAILABLE';
    }
  }

  #binding(deviceId) {
    try {
      return readBindings(this.#directory, deviceId).get(deviceId);
    } catch (error) {
      if (!['INVALID_BINDING', 'INSECURE_BINDING'].includes(error.message)) throw error;
      // 发现可以列出记录异常的设备，但不能把损坏的绑定当成可重新配对的空记录。
      return { invalid: true };
    }
  }

  #snapshot() {
    const rows = new Map();
    for (const row of this.#clients ?? []) {
      const record = this.#binding(row.deviceId);
      if (record?.invalid) row.binding = 'invalid';
      else if (record) row.binding = record.active ? 'saved' : 'pending';
      rows.set(row.deviceId, row);
    }
    for (const [deviceId, phone] of this.#devices) {
      rows.set(deviceId, mergePhone(rows.get(deviceId), phone));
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
    if (this.#challenges.size >= 128) return { status: 429 };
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
    const binding = this.#verify(deviceId, message, proof);
    if (!binding) return { status: 403 };
    const previous = this.#devices.get(deviceId);
    if (previous?.binding === 'verified' && binding !== 'verified') return { status: 204 };
    this.#devices.set(deviceId, { deviceId, platform: 'android', name: deviceName, binding, responded: true });
    return { status: 204 };
  }

  #verify(deviceId, message, proof) {
    const record = this.#binding(deviceId);
    if (record?.invalid) return 'invalid';
    if (!record) return proof === undefined ? 'unbound' : 'reauthorization_required';
    if (proof === undefined) return record.active ? 'rebind_required' : 'pending';
    if (matches(record.active, message, proof)) return 'verified';
    if (matches(record.pending, message, proof)) return 'pending';
    return undefined;
  }

  result() {
    return { status: 403 };
  }

  complete() {
    const scope = this.#clients ? 'host_and_phone_probes' : 'phone_probes';
    return { state: 'completed', scope, devices: this.#snapshot(),
      ...(this.#hostError && { hostError: this.#hostError }) };
  }
}
