// 仿真后备实现使用的 Base64URL 编码与 X25519 密钥格式转换。
import { createPrivateKey, createPublicKey, diffieHellman, generateKeyPairSync } from 'node:crypto';

export function toBase64Url(bytes) {
  return Buffer.from(bytes).toString('base64url');
}

export function fromBase64Url(value) {
  return new Uint8Array(Buffer.from(value, 'base64url'));
}

// X25519 PKCS8 / SPKI DER 固定头部（RFC 8410）
const X25519_PKCS8_PREFIX = Buffer.from('302e020100300506032b656e04220420', 'hex');
const X25519_SPKI_PREFIX = Buffer.from('302a300506032b656e032100', 'hex');

function createX25519KeyObjectPrivate(rawPriv) {
  return createPrivateKey({
    key: Buffer.concat([X25519_PKCS8_PREFIX, Buffer.from(rawPriv)]),
    format: 'der',
    type: 'pkcs8',
  });
}

function createX25519KeyObjectPublic(rawPub) {
  return createPublicKey({
    key: Buffer.concat([X25519_SPKI_PREFIX, Buffer.from(rawPub)]),
    format: 'der',
    type: 'spki',
  });
}

export function nativeGenerateX25519Pair(fixedPrivBytes) {
  if (fixedPrivBytes) {
    const privKeyObj = createX25519KeyObjectPrivate(fixedPrivBytes);
    const pubDer = createPublicKey(privKeyObj).export({ format: 'der', type: 'spki' });
    const pubRaw = pubDer.subarray(X25519_SPKI_PREFIX.length);
    return {
      privateBytes: new Uint8Array(fixedPrivBytes),
      publicBytes: new Uint8Array(pubRaw),
      privateKey: toBase64Url(fixedPrivBytes),
      publicKey: toBase64Url(pubRaw),
    };
  }
  const { publicKey, privateKey } = generateKeyPairSync('x25519');
  const privDer = privateKey.export({ format: 'der', type: 'pkcs8' });
  const pubDer = publicKey.export({ format: 'der', type: 'spki' });
  const privRaw = new Uint8Array(privDer.subarray(X25519_PKCS8_PREFIX.length));
  const pubRaw = new Uint8Array(pubDer.subarray(X25519_SPKI_PREFIX.length));
  return {
    privateBytes: privRaw,
    publicBytes: pubRaw,
    privateKey: toBase64Url(privRaw),
    publicKey: toBase64Url(pubRaw),
  };
}

export function x25519Dh(privRaw, pubRaw) {
  const privObj = createX25519KeyObjectPrivate(privRaw);
  const pubObj = createX25519KeyObjectPublic(pubRaw);
  return new Uint8Array(diffieHellman({ privateKey: privObj, publicKey: pubObj }));
}
