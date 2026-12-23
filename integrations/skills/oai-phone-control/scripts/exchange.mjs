import { createHmac, randomUUID, timingSafeEqual } from 'node:crypto';
import { mkdtempSync } from 'node:fs';
import { join } from 'node:path';
import { BindingStore, isId } from './bindings.mjs';
import { writePrivateImage } from './private-file.mjs';

export const port = 41783;
const chunkBytes = 96 * 1024;
const maxResultBytes = 64 * 1024 * 1024;
const states = new Set(['completed', 'failed', 'denied', 'awaiting_confirmation', 'running', 'outcome_unknown', 'cancelled']);
const pngHeader = Buffer.from('89504e470d0a1a0a', 'hex');

export { isId };

export function isObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

// JSON 解析和文件系统异常可能携带内容片段，只公开固定错误码。
export function safeError(message) {
  return /^[A-Z][A-Z_]+$/.test(message) ? message : 'INVALID_INPUT_OR_RESPONSE';
}

export function exchangeFailure(exchange, error) {
  const code = error.code === 'EADDRINUSE' ? 'PORT_BUSY' : error.message;
  return {
    requestId: exchange.job.requestId, deviceId: exchange.deviceId, targetRequestId: exchange.job.args.targetRequestId,
    state: exchange.claimed ? 'outcome_unknown' : 'not_dispatched', error: safeError(code),
  };
}

function sign(key, message) {
  return createHmac('sha256', key).update(message).digest('hex');
}

export function verified(key, message, proof) {
  if (typeof proof !== 'string' || !/^[0-9a-f]{64}$/.test(proof)) return false;
  return timingSafeEqual(Buffer.from(sign(key, message)), Buffer.from(proof));
}

function decode(value) {
  if (typeof value !== 'string' || !value) throw Error('INVALID_BASE64');
  const data = Buffer.from(value, 'base64');
  if (data.toString('base64') !== value) throw Error('INVALID_BASE64');
  return data;
}

function applyTarget(output, targetRequestId, result) {
  output.targetRequestId = targetRequestId;
  if (output.state === 'completed' && result === undefined) output.resultAvailable = false;
}

function validateReceipt(receipt, job) {
  if (!isObject(receipt) || receipt.requestId !== job.requestId || !states.has(receipt.state)) throw Error('INVALID_RECEIPT');
  if (receipt.targetRequestId !== job.args.targetRequestId) throw Error('TARGET_MISMATCH');
  if (!job.op.startsWith('request.') && receipt.state === 'completed' && !isObject(receipt.result)) {
    throw Error('MISSING_RESULT');
  }
}

function readReceipt(data, job) {
  const receipt = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(data));
  validateReceipt(receipt, job);
  const { requestId, state, targetRequestId, result, error, imageBase64 } = receipt;
  const output = { requestId, state };
  if (targetRequestId) applyTarget(output, targetRequestId, result);
  if (result !== undefined) output.result = result;
  if (error !== undefined) output.error = error;
  const image = imageBase64 === undefined ? undefined : readImage(imageBase64, job, state);
  return { receipt: output, image };
}

function readImage(value, job, state) {
  if (state !== 'completed' || !(job.op === 'ui.capture_som' || job.op.startsWith('request.'))) {
    throw Error('INVALID_IMAGE');
  }
  const data = decode(value);
  if (!data.subarray(0, pngHeader.length).equals(pngHeader)) throw Error('INVALID_IMAGE');
  return data;
}

// 手机只提供图片字节。电脑自行决定文件名，避免将屏幕内容写到日志或工作区。
function saveImage(data, temp) {
  const directory = mkdtempSync(join(temp, 'oai-phone-'));
  const file = join(directory, 'screen.png');
  writePrivateImage(file, data);
  return file;
}

function checkChunk({ requestId, index, total, chunk, proof }, job, key) {
  if (!Number.isInteger(total) || total < 1 || total > Math.ceil(maxResultBytes / chunkBytes)) return false;
  if (!Number.isInteger(index) || index < 0 || index >= total) return false;
  if (requestId !== job.requestId || typeof chunk !== 'string') return false;
  return verified(key, `result:${requestId}:${index}:${total}:${chunk}`, proof);
}

export class Exchange {
  #challenges = new Map();
  #bindings;
  #candidate;
  #blocked = false;
  #options;
  #parts = [];
  #size = 0;
  #total;
  #final;
  #claimProofRejected = false;
  claimed = false;

  get claimProofRejected() { return this.#claimProofRejected; }

  constructor(job, options) {
    this.job = job;
    this.#options = options;
    this.#bindings = new BindingStore(options, job.op);
    this.deviceId = this.#bindings.deviceId;
  }

  // 先交换本次调用的随机挑战，确认身份前不下发任何操作参数。
  claim(input) {
    const { deviceId, nonce, challenge, proof } = input;
    if (this.#blocked || this.claimed || (this.deviceId && deviceId !== this.deviceId)) return { status: 204 };
    if (!isId(deviceId) || !isId(nonce)) return { status: 400 };
    if (challenge === undefined && proof === undefined) return this.#issue(deviceId, nonce, input.bindingMissing);
    const saved = this.#challenges.get(challenge);
    if (!this.#matches(saved, input)) return { status: 403 };
    return this.#dispatch(saved, proof);
  }

  #issue(deviceId, nonce, missing) {
    if (missing !== undefined && missing !== true) return { status: 400 };
    const candidates = this.#bindings.candidates(deviceId, missing);
    // 批量查询的首包没有验签。继续等待同轮的有效回应。
    if (!candidates.length) {
      return this.#options.ignoreUnverifiedBindingFailure ? { status: 204 } : this.#rejectBinding(deviceId, missing);
    }
    // 尚未认证的并发请求不能挤掉已发给手机的挑战。限制单次调用的在途条目，避免无限占用内存。
    if (this.#challenges.size >= 128) return { status: 429 };
    const challenge = randomUUID();
    this.#challenges.set(challenge, { deviceId, nonce, challenge, candidates });
    const body = { challenge };
    if (candidates[0].fresh) body.bindingKey = candidates[0].key.toString('base64');
    return { status: 200, body };
  }

  #rejectBinding(deviceId, missing) {
    if (this.#challenges.size) return { status: 204 };
    this.#blocked = true;
    const error = missing ? 'PHONE_REBIND_REQUIRED' : 'PHONE_REAUTHORIZATION_REQUIRED';
    const receipt = { requestId: this.job.requestId, state: 'not_dispatched', deviceId, error };
    return { status: 204, receipt };
  }

  #matches(saved, input) {
    return saved && saved.deviceId === input.deviceId &&
      saved.nonce === input.nonce && saved.challenge === input.challenge;
  }

  #dispatch({ deviceId, nonce, challenge, candidates }, proof) {
    const message = `claim:${deviceId}:${nonce}:${challenge}`;
    const candidate = candidates.find(entry => verified(entry.key, message, proof));
    // 只有本轮挑战和设备标识已匹配时才记录未核验的拒绝。之后仍允许正确证明继续领取。
    if (!candidate) {
      this.#claimProofRejected = true;
      return { status: 403 };
    }
    this.#claimProofRejected = false;
    this.#challenges.delete(challenge);
    if (!this.#bindings.begin(deviceId, candidate)) return this.#rejectBinding(deviceId, true);
    this.#challenges.clear();
    this.#candidate = candidate;
    this.deviceId = deviceId;
    this.claimed = true;
    const payload = Buffer.from(JSON.stringify(this.job)).toString('base64');
    const signature = sign(candidate.key, `job:${nonce}:${challenge}:${payload}`);
    return { status: 200, body: { payload, proof: signature } };
  }

  // 逐片确认有序写入，重复的同一片可以安全重传，缺片、错序和换包均拒绝。
  result(input) {
    if (!this.claimed || !checkChunk(input, this.job, this.#candidate.key)) return { status: 403 };
    if (this.#final?.error) return this.#final;
    try {
      return this.#append(input);
    } catch (error) {
      // 仅在已验证签名的回执校验失败时终止本次调用。先把状态码送回手机，不回显任何原文。
      this.#final = { status: error.message === 'RESULT_TOO_LARGE' ? 413 : 400, error };
      return this.#final;
    }
  }

  #append({ index, total, chunk }) {
    const bytes = decode(chunk);
    if (bytes.length > chunkBytes) return { status: 413 };
    if (index > this.#parts.length || (this.#total && this.#total !== total)) return { status: 409 };
    if (this.#parts[index]) return this.#repeat(index, bytes);
    this.#size += bytes.length;
    if (this.#size > maxResultBytes) throw Error('RESULT_TOO_LARGE');
    this.#total = total;
    this.#parts.push(bytes);
    if (this.#parts.length !== total) return { status: 200 };
    this.#final = { status: 200, ...readReceipt(Buffer.concat(this.#parts), this.job) };
    return this.#final;
  }

  #repeat(index, bytes) {
    if (!this.#parts[index].equals(bytes)) return { status: 409 };
    if (this.#final && index === this.#total - 1) return this.#final;
    return { status: 200 };
  }

  // 由先完成的 HTTP 确认触发一次。超时或信号先到达时，回执中的图片只存在于内存。
  complete({ receipt, image, error }) {
    if (error) throw error;
    if (Date.now() >= this.job.expiresAtMs) throw Error('PHONE_TIMEOUT');
    if (this.job.op === 'phone.status' && receipt.state === 'completed') {
      this.#bindings.confirm(this.deviceId, this.#candidate);
    }
    if (image) receipt.imagePath = saveImage(image, this.#options.temp);
    return { ...receipt, deviceId: receipt.deviceId ?? this.deviceId };
  }
}
