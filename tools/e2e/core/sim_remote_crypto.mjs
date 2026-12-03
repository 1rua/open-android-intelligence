// 仿真加密入口，提供 Noise IK 与 DSHF 的原生后备实现。
import { createCipheriv, createDecipheriv, createHash, createHmac } from 'node:crypto';
import { fromBase64Url, nativeGenerateX25519Pair, x25519Dh } from './sim_remote_keys.mjs';
import { discoverRuntimeDependencies } from './sim_remote_runtime.mjs';

export { fromBase64Url, nativeGenerateX25519Pair, toBase64Url } from './sim_remote_keys.mjs';
export { collectNodeModulesDirs, verifyFixtureCatalog } from './sim_remote_runtime.mjs';

// ---------- Noise_IK_25519_ChaChaPoly_SHA256 纯 Node 原生兜底实现 ----------

const NOISE_PROTOCOL_NAME = Buffer.from('Noise_IK_25519_ChaChaPoly_SHA256', 'ascii'); // 刚好 32 字节

function sha256Bytes(...chunks) {
  const h = createHash('sha256');
  for (const c of chunks) h.update(c);
  return new Uint8Array(h.digest());
}

function hmacSha256(key, data) {
  return new Uint8Array(createHmac('sha256', key).update(data).digest());
}

function noiseHkdf2(chainingKey, ikm) {
  const tempKey = hmacSha256(chainingKey, ikm);
  const out1 = hmacSha256(tempKey, Uint8Array.of(0x01));
  const out2 = hmacSha256(tempKey, Buffer.concat([out1, Uint8Array.of(0x02)]));
  return [out1, out2];
}

function noiseNonce12(counter) {
  const nonce = Buffer.alloc(12);
  nonce.writeBigUInt64LE(BigInt(counter), 4);
  return nonce;
}

function aeadEncrypt(key, counter, ad, plaintext) {
  const cipher = createCipheriv('chacha20-poly1305', key, noiseNonce12(counter), {
    authTagLength: 16,
  });
  if (ad && ad.byteLength > 0) cipher.setAAD(ad);
  const body = cipher.update(plaintext);
  const tail = cipher.final();
  const tag = cipher.getAuthTag();
  return new Uint8Array(Buffer.concat([body, tail, tag]));
}

function aeadDecrypt(key, counter, ad, ciphertextWithTag) {
  if (ciphertextWithTag.byteLength < 16) {
    throw new Error('NOISE_AUTHENTICATION_FAILED');
  }
  const ct = ciphertextWithTag.subarray(0, ciphertextWithTag.byteLength - 16);
  const tag = ciphertextWithTag.subarray(ciphertextWithTag.byteLength - 16);
  const decipher = createDecipheriv('chacha20-poly1305', key, noiseNonce12(counter), {
    authTagLength: 16,
  });
  if (ad && ad.byteLength > 0) decipher.setAAD(ad);
  decipher.setAuthTag(tag);
  const p1 = decipher.update(ct);
  const p2 = decipher.final();
  return new Uint8Array(Buffer.concat([p1, p2]));
}

class NativeCipherState {
  constructor(key = null) {
    this.key = key;
    this.nonce = 0n;
  }
  hasKey() {
    return this.key !== null;
  }
  initializeKey(key) {
    this.key = key ? new Uint8Array(key) : null;
    this.nonce = 0n;
  }
  encryptWithAd(ad, plaintext) {
    if (!this.key) return new Uint8Array(plaintext);
    const out = aeadEncrypt(this.key, this.nonce, ad, plaintext);
    this.nonce += 1n;
    return out;
  }
  decryptWithAd(ad, ciphertext) {
    if (!this.key) return new Uint8Array(ciphertext);
    const out = aeadDecrypt(this.key, this.nonce, ad, ciphertext);
    this.nonce += 1n;
    return out;
  }
}

export class NativeNoiseIkSession {
  constructor(options) {
    this.role = options.role; // 'initiator' | 'responder'
    this.s = nativeGenerateX25519Pair(fromBase64Url(options.localPrivateKey));
    this.expectedRemoteStatic = fromBase64Url(options.remotePublicKey);
    this.rs = this.role === 'initiator' ? new Uint8Array(this.expectedRemoteStatic) : null;
    this.e = null;
    this.re = null;
    this.fixedEphemeral = options.fixedEphemeralPrivateKey
      ? fromBase64Url(options.fixedEphemeralPrivateKey)
      : null;

    // InitializeSymmetric("Noise_IK_25519_ChaChaPoly_SHA256")
    this.h = new Uint8Array(NOISE_PROTOCOL_NAME);
    this.ck = new Uint8Array(NOISE_PROTOCOL_NAME);
    this.cipher = new NativeCipherState(null);

    // MixHash(prologue)
    this.mixHash(options.prologue);
    // IK 预消息: <- s （混合 responder 的静态公钥）
    if (this.role === 'initiator') {
      this.mixHash(this.rs);
    } else {
      this.mixHash(this.s.publicBytes);
    }

    this.step = 0; // 0: 等待 msg1, 1: 等待 msg2, 2: 完成
    this.sendCipher = null;
    this.recvCipher = null;
    this.destroyed = false;
  }

  get complete() {
    return this.step === 2 && !this.destroyed;
  }

  mixHash(data) {
    this.h = sha256Bytes(this.h, data);
  }

  mixKey(ikm) {
    const [newCk, tempK] = noiseHkdf2(this.ck, ikm);
    this.ck = newCk;
    this.cipher.initializeKey(tempK);
  }

  encryptAndHash(plaintext) {
    const ct = this.cipher.encryptWithAd(this.h, plaintext);
    this.mixHash(ct);
    return ct;
  }

  decryptAndHash(ciphertext) {
    const pt = this.cipher.decryptWithAd(this.h, ciphertext);
    this.mixHash(ciphertext);
    return pt;
  }

  split() {
    const [c1, c2] = noiseHkdf2(this.ck, new Uint8Array(0));
    const cs1 = new NativeCipherState(c1);
    const cs2 = new NativeCipherState(c2);
    if (this.role === 'initiator') {
      this.sendCipher = cs1;
      this.recvCipher = cs2;
    } else {
      this.sendCipher = cs2;
      this.recvCipher = cs1;
    }
    this.step = 2;
  }

  writeHandshake(payload = new Uint8Array()) {
    if (this.destroyed || this.complete) throw new Error('NOISE_STATE_INVALID');
    if (this.role === 'initiator' && this.step === 0) {
      this.e = nativeGenerateX25519Pair(this.fixedEphemeral);
      this.mixHash(this.e.publicBytes);
      this.mixKey(x25519Dh(this.e.privateBytes, this.rs));
      const encS = this.encryptAndHash(this.s.publicBytes);
      this.mixKey(x25519Dh(this.s.privateBytes, this.rs));
      const encPayload = this.encryptAndHash(payload);
      this.step = 1;
      return new Uint8Array(Buffer.concat([this.e.publicBytes, encS, encPayload]));
    }
    if (this.role === 'responder' && this.step === 1) {
      this.e = nativeGenerateX25519Pair(this.fixedEphemeral);
      this.mixHash(this.e.publicBytes);
      this.mixKey(x25519Dh(this.e.privateBytes, this.re));
      this.mixKey(x25519Dh(this.e.privateBytes, this.rs));
      const encPayload = this.encryptAndHash(payload);
      this.split();
      return new Uint8Array(Buffer.concat([this.e.publicBytes, encPayload]));
    }
    throw new Error('NOISE_HANDSHAKE_ORDER');
  }

  readHandshake(message) {
    if (this.destroyed || this.complete) throw new Error('NOISE_STATE_INVALID');
    if (this.role === 'responder' && this.step === 0) {
      if (message.byteLength < 32 + 48 + 16) throw new Error('NOISE_FRAME_INVALID');
      this.re = message.subarray(0, 32);
      this.mixHash(this.re);
      this.mixKey(x25519Dh(this.s.privateBytes, this.re));
      const encS = message.subarray(32, 80);
      this.rs = this.decryptAndHash(encS);
      if (!constantTimeEqual(this.rs, this.expectedRemoteStatic)) {
        this.destroy();
        throw new Error('PEER_IDENTITY_MISMATCH');
      }
      this.mixKey(x25519Dh(this.s.privateBytes, this.rs));
      const payload = this.decryptAndHash(message.subarray(80));
      this.step = 1;
      return payload;
    }
    if (this.role === 'initiator' && this.step === 1) {
      if (message.byteLength < 32 + 16) throw new Error('NOISE_FRAME_INVALID');
      this.re = message.subarray(0, 32);
      this.mixHash(this.re);
      this.mixKey(x25519Dh(this.e.privateBytes, this.re));
      this.mixKey(x25519Dh(this.s.privateBytes, this.re));
      const payload = this.decryptAndHash(message.subarray(32));
      this.split();
      return payload;
    }
    throw new Error('NOISE_HANDSHAKE_ORDER');
  }

  encrypt(plaintext) {
    if (!this.complete || !this.sendCipher) throw new Error('NOISE_NOT_READY');
    return this.sendCipher.encryptWithAd(null, plaintext);
  }

  decrypt(ciphertext) {
    if (!this.complete || !this.recvCipher) throw new Error('NOISE_NOT_READY');
    return this.recvCipher.decryptWithAd(null, ciphertext);
  }

  sendingCounter() {
    return this.sendCipher ? this.sendCipher.nonce : 0n;
  }

  receivingCounter() {
    return this.recvCipher ? this.recvCipher.nonce : 0n;
  }

  destroy() {
    this.destroyed = true;
    this.sendCipher = null;
    this.recvCipher = null;
  }
}

function constantTimeEqual(left, right) {
  if (!left || !right || left.byteLength !== right.byteLength) return false;
  let diff = 0;
  for (let i = 0; i < left.byteLength; i += 1) diff |= left[i] ^ right[i];
  return diff === 0;
}

export function createNoisePrologue(connectionId, hostDeviceId, clientDeviceId) {
  return new TextEncoder().encode(
    `DSH-REMOTE\0v=1\0connection=${connectionId}\0host=${hostDeviceId}\0client=${clientDeviceId}`,
  );
}

// ---------- DSHF 分块编解码（与固定上游 protocol 100% 对齐） ----------

const SECURE_FRAGMENT_MAGIC = Uint8Array.of(0x44, 0x53, 0x48, 0x46); // DSHF
const SECURE_FRAGMENT_VERSION = 1;
const SECURE_FRAGMENT_HEADER_BYTES = 17;
const SECURE_FRAGMENT_CHUNK_BYTES = 48 * 1024;
const MAX_SECURE_MESSAGE_BYTES = 4 * 1024 * 1024;

function isSecureFragment(frame) {
  if (frame.byteLength < SECURE_FRAGMENT_MAGIC.byteLength) return false;
  return SECURE_FRAGMENT_MAGIC.every((byte, index) => frame[index] === byte);
}

export class NativeSecureMessageCodec {
  constructor() {
    this.nextMessageId = 1;
    this.assemblies = new Map();
  }

  encode(message) {
    if (message.byteLength > MAX_SECURE_MESSAGE_BYTES) {
      throw new Error('SECURE_MESSAGE_TOO_LARGE');
    }
    if (message.byteLength <= SECURE_FRAGMENT_CHUNK_BYTES) {
      return [message];
    }
    const id = this.nextMessageId;
    this.nextMessageId = id === 0xffff_ffff ? 1 : id + 1;
    const total = Math.ceil(message.byteLength / SECURE_FRAGMENT_CHUNK_BYTES);
    const frames = [];
    for (let index = 0; index < total; index += 1) {
      const start = index * SECURE_FRAGMENT_CHUNK_BYTES;
      const chunk = message.subarray(
        start,
        Math.min(message.byteLength, start + SECURE_FRAGMENT_CHUNK_BYTES),
      );
      const frame = new Uint8Array(SECURE_FRAGMENT_HEADER_BYTES + chunk.byteLength);
      frame.set(SECURE_FRAGMENT_MAGIC);
      frame[4] = SECURE_FRAGMENT_VERSION;
      const view = new DataView(frame.buffer);
      view.setUint32(5, id);
      view.setUint16(9, index);
      view.setUint16(11, total);
      view.setUint32(13, message.byteLength);
      frame.set(chunk, SECURE_FRAGMENT_HEADER_BYTES);
      frames.push(frame);
    }
    return frames;
  }

  decode(frame) {
    if (!isSecureFragment(frame)) return frame;
    if (frame.byteLength < SECURE_FRAGMENT_HEADER_BYTES || frame[4] !== SECURE_FRAGMENT_VERSION) {
      throw new Error('SECURE_FRAGMENT_HEADER_INVALID');
    }
    const view = new DataView(frame.buffer, frame.byteOffset, frame.byteLength);
    const id = view.getUint32(5);
    const index = view.getUint16(9);
    const total = view.getUint16(11);
    const totalBytes = view.getUint32(13);
    const expectedLen = Math.min(
      SECURE_FRAGMENT_CHUNK_BYTES,
      totalBytes - index * SECURE_FRAGMENT_CHUNK_BYTES,
    );
    const chunk = frame.subarray(SECURE_FRAGMENT_HEADER_BYTES);
    if (chunk.byteLength !== expectedLen) {
      throw new Error('SECURE_FRAGMENT_LENGTH_INVALID');
    }
    let entry = this.assemblies.get(id);
    if (!entry) {
      entry = { total, totalBytes, receivedBytes: 0, chunks: [] };
      this.assemblies.set(id, entry);
    }
    entry.chunks.push(new Uint8Array(chunk));
    entry.receivedBytes += chunk.byteLength;
    if (entry.chunks.length < total) return undefined;
    this.assemblies.delete(id);
    const merged = new Uint8Array(totalBytes);
    let offset = 0;
    for (const part of entry.chunks) {
      merged.set(part, offset);
      offset += part.byteLength;
    }
    return merged;
  }
}

/**
 * 优先使用固定上游实现，缺少可选依赖时继续使用原生仿真实现。
 */
export async function loadRuntimeDependencies() {
  const { WebSocket, upstreamCrypto, upstreamProtocol } = await discoverRuntimeDependencies();
  return {
    WebSocket,
    NoiseIkSession: upstreamCrypto?.NoiseIkSession || NativeNoiseIkSession,
    createNoisePrologue: upstreamCrypto?.createNoisePrologue || createNoisePrologue,
    generateKeyPair: upstreamCrypto?.generateKeyPair || (() => {
      const pair = nativeGenerateX25519Pair();
      return { publicKey: pair.publicKey, privateKey: pair.privateKey };
    }),
    SecureMessageCodec: upstreamProtocol?.SecureMessageCodec || NativeSecureMessageCodec,
    usingUpstreamCrypto: Boolean(upstreamCrypto),
    usingUpstreamProtocol: Boolean(upstreamProtocol),
  };
}
