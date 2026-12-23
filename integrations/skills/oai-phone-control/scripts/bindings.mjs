import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';
import { lstatSync, mkdirSync, readFileSync, readdirSync, renameSync } from 'node:fs';
import { join } from 'node:path';
import { stagePrivateFile } from './private-file.mjs';

const bindingReadErrors = new Set(['INVALID_BINDING', 'INSECURE_BINDING', 'BINDING_UNAVAILABLE']);

export function isId(value) {
  return typeof value === 'string' && /^[a-zA-Z0-9_-]{16,128}$/.test(value);
}

// 只在当前系统用户的私有目录读写本 Skill 的绑定，拒绝链接和共享文件。
function checkPrivate(path, directory) {
  const info = lstatSync(path, { throwIfNoEntry: false });
  if (!info) return false;
  const typeMatches = directory ? info.isDirectory() : info.isFile() && info.nlink === 1;
  const unsafe = process.platform !== 'win32' && (info.uid !== process.getuid() || (info.mode & 0o077));
  if (!typeMatches || unsafe) throw Error('INSECURE_BINDING');
  return true;
}

function recordName(deviceId) {
  // 文件名使用完整标识的摘要，避免路径注入及不同设备在大小写不敏感文件系统上冲突。
  return 'device-' + createHash('sha256').update(deviceId).digest('hex') + '.json';
}

function readRecord(directory, name) {
  const path = join(directory, name);
  if (!checkPrivate(path, false)) return undefined;
  try {
    const value = JSON.parse(readFileSync(path, 'utf8'));
    if (!isId(value?.deviceId)) throw Error('INVALID_BINDING');
    return value;
  } catch (error) {
    if (error instanceof SyntaxError) throw Error('INVALID_BINDING');
    throw error;
  }
}

function decodeBinding(deviceId, key) {
  if (typeof key !== 'string' || !/^[A-Za-z0-9+/]{43}=$/.test(key)) throw Error('INVALID_BINDING');
  return { deviceId, key: Buffer.from(key, 'base64') };
}

function loadLegacy(directory, bindings, name, state, target) {
  const record = readRecord(directory, name);
  if (!record) return;
  const { deviceId, bindingKey } = record;
  if (target !== undefined && target !== deviceId) return;
  const current = bindings.get(deviceId) ?? {};
  current[state] = decodeBinding(deviceId, bindingKey);
  bindings.set(deviceId, current);
}

function loadDevice(directory, name) {
  const record = readRecord(directory, name);
  if (!record) return undefined;
  const { deviceId, active, pending } = record;
  if (recordName(deviceId) !== name || (active === undefined && pending === undefined)) throw Error('INVALID_BINDING');
  return [deviceId, {
    ...(active !== undefined && { active: decodeBinding(deviceId, active) }),
    ...(pending !== undefined && { pending: decodeBinding(deviceId, pending) }),
  }];
}

export function isBindingReadError(reason) {
  return bindingReadErrors.has(reason);
}

function bindingReadError(error) {
  if (isBindingReadError(error.message)) return error.message;
  if (['ENOENT', 'EACCES', 'EPERM', 'EIO'].includes(error.code)) return 'BINDING_UNAVAILABLE';
}

// 在读取绑定时转换已知文件系统错误，调用方只收到固定原因。
function readBinding(load, onInvalid) {
  try {
    return load();
  } catch (failure) {
    const reason = bindingReadError(failure);
    if (!reason) throw failure;
    if (onInvalid) {
      onInvalid(reason);
      return undefined;
    }
    if (reason === failure.message) throw failure;
    throw Error(reason, { cause: failure });
  }
}

// 发现只读，不创建绑定目录。旧文件按设备读入，独立记录优先，已确认的设备不受其他设备写入影响。
export function readBindings(directory, target, onInvalid) {
  const bindings = new Map();
  if (!readBinding(() => checkPrivate(directory, true))) return bindings;
  // 点名查询只读目标的新记录。缺少独立记录时再查旧格式，其他设备的文件损坏不影响它。
  if (target !== undefined) {
    const entry = readBinding(() => loadDevice(directory, recordName(target)));
    if (entry) return bindings.set(...entry);
  }
  readBinding(() => loadLegacy(directory, bindings, 'binding.json', 'active', target), onInvalid);
  readBinding(() => loadLegacy(directory, bindings, 'pending.json', 'pending', target), onInvalid);
  if (target !== undefined) return bindings;
  for (const name of readBinding(() => readdirSync(directory))) {
    if (!/^device-[0-9a-f]{64}\.json$/.test(name)) continue;
    const entry = readBinding(() => loadDevice(directory, name), onInvalid);
    if (entry) bindings.set(...entry);
  }
  return bindings;
}

function matches(binding, candidate) {
  return Boolean(binding && candidate && timingSafeEqual(binding.key, candidate.key));
}

function sameRecord(previous, current) {
  const same = (left, right) => (!left && !right) || matches(left, right);
  return same(previous.active, current.active) && same(previous.pending, current.pending);
}

function writeRecord(directory, deviceId, previous, next) {
  if (!checkPrivate(directory, true)) mkdirSync(directory, { mode: 0o700 });
  const data = JSON.stringify({ deviceId,
    active: next.active?.key.toString('base64'), pending: next.pending?.key.toString('base64') });
  stagePrivateFile(directory, data, temporary => {
    // 同一回环监听串行处理绑定。写入前仍核对原记录，避免旧请求覆盖新密钥。
    if (!sameRecord(previous, readBindings(directory, deviceId).get(deviceId) ?? {})) throw Error('BINDING_CHANGED');
    renameSync(temporary, join(directory, recordName(deviceId)));
  });
}

export class BindingStore {
  constructor({ directory, deviceId, rebind, boundOnly }, op) {
    this.directory = directory;
    this.mayBind = op === 'phone.status' && !boundOnly;
    this.explicit = deviceId !== undefined;
    const bindings = readBindings(directory, deviceId);
    if (!this.explicit && bindings.size > 1) throw Error('DEVICE_SELECTION_REQUIRED');
    this.deviceId = deviceId ?? bindings.keys().next().value;
    this.rebind = rebind && this.mayBind;
    if (!bindings.get(this.deviceId)?.active && !this.mayBind) throw Error('PHONE_STATUS_REQUIRED');
    if (!this.deviceId) throw Error('DEVICE_SELECTION_REQUIRED');
  }

  #current(deviceId) {
    if (deviceId !== this.deviceId) throw Error('DEVICE_MISMATCH');
    const bindings = readBindings(this.directory, this.explicit ? deviceId : undefined);
    if (!this.explicit && (bindings.size !== 1 || !bindings.has(deviceId))) throw Error('DEVICE_SELECTION_REQUIRED');
    return bindings.get(deviceId) ?? {};
  }

  candidates(deviceId, missing) {
    const current = this.#current(deviceId);
    if (missing) {
      if (!this.mayBind || (current.active && !this.rebind)) return [];
      return [{ key: randomBytes(32), fresh: true, previous: current }];
    }
    return [current.active, current.pending].filter(Boolean);
  }

  // 先复核当前绑定后再派发，确认中的密钥仅可继续状态查询。
  begin(deviceId, candidate) {
    const current = this.#current(deviceId);
    if (matches(current.active, candidate)) return true;
    if (!this.mayBind || (current.active && !this.rebind)) return false;
    if (!candidate.fresh) return matches(current.pending, candidate);
    if (!sameRecord(current, candidate.previous)) return false;
    writeRecord(this.directory, deviceId, current, { active: current.active, pending: candidate });
    return true;
  }

  confirm(deviceId, candidate) {
    const current = this.#current(deviceId);
    if (matches(current.active, candidate)) return;
    if (!this.mayBind || !matches(current.pending, candidate)) throw Error('BINDING_CHANGED');
    if (current.active && !this.rebind) throw Error('PHONE_REBIND_REQUIRED');
    writeRecord(this.directory, deviceId, current, { active: candidate });
  }
}
