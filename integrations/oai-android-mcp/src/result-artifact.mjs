import { createHash } from 'node:crypto';
import { MAX_RESULT_ARTIFACT_BYTES, scopedFileChunk, scopedFileIdentity } from './bridge-protocol.mjs';

const RESULT_ARTIFACT_CHUNK_BYTES = 256 * 1024;

export function artifactError(taskSessionId) {
  return Object.assign(new Error('BRIDGE_ARTIFACT_INTEGRITY_FAILED'), { taskSessionId, state: 'outcome_unknown' });
}

export function validateReference({ path, bytes, version, artifactId }, taskSessionId) {
  const validPath = typeof path === 'string' && /^artifacts\/[A-Za-z0-9_-]+$/u.test(path)
    && (artifactId === undefined || path === 'artifacts/' + artifactId);
  const validBytes = Number.isSafeInteger(bytes) && bytes >= 0 && bytes <= MAX_RESULT_ARTIFACT_BYTES;
  const validVersion = typeof version === 'string' && /^sha256:[0-9a-f]{64}$/u.test(version);
  if (!validPath || !validBytes || !validVersion) throw artifactError(taskSessionId);
}

function sameFile(before, after) {
  return after.absolutePath === before.absolutePath && after.version === before.version && after.bytes === before.bytes;
}

function checkRange(chunk, offset, length, before, taskSessionId) {
  const end = offset + chunk.data.length;
  if (!sameFile(before, chunk) || chunk.offset !== offset || chunk.data.length > length || end > before.bytes
    || (chunk.eof ? end !== before.bytes : chunk.data.length === 0)) throw artifactError(taskSessionId);
}

async function readChunks(call, ref, taskSessionId) {
  const before = scopedFileIdentity.parse(await call('stat'));
  if (before.bytes !== ref.bytes || before.version !== ref.version) throw artifactError(taskSessionId);
  const chunks = [];
  let offset = 0;
  for (;;) {
    const length = Math.min(RESULT_ARTIFACT_CHUNK_BYTES, Math.max(1, before.bytes - offset));
    const chunk = scopedFileChunk.parse(await call('readBytes', { range: { offset, length } }));
    checkRange(chunk, offset, length, before, taskSessionId);
    chunks.push(Buffer.from(chunk.data.buffer, chunk.data.byteOffset, chunk.data.byteLength));
    offset += chunk.data.length;
    if (chunk.eof) break;
  }
  const after = scopedFileIdentity.parse(await call('stat'));
  if (!sameFile(before, after)) throw artifactError(taskSessionId);
  return { chunks, bytes: before.bytes };
}

// 自动取长回执仅用受限文件接口，避免在用户下载目录留下副本。
export async function readResultBytes(runtime, fixed, taskSessionId, ref, signal, current) {
  return runtime.withToolRemote(fixed.hostId, signal, async (remote, active) => {
    active.throwIfAborted();
    await current();
    if (!remote?.features?.remoteGateway) throw artifactError(taskSessionId);
    const gateway = runtime.remoteTypertGateway(remote);
    if (!gateway || typeof gateway.invoke !== 'function') throw artifactError(taskSessionId);
    await runtime.sessionTools.requireSession(gateway, { ...fixed, sessionId: taskSessionId }, active);
    const call = async (method, extra = {}) => {
      active.throwIfAborted();
      await current();
      const value = await gateway.invoke({
        namespace: 'workspaceFiles', method,
        args: { workspaceFileScopeId: taskSessionId, path: ref.path, ...extra },
        signal: active,
      });
      active.throwIfAborted();
      await current();
      return value;
    };
    const { chunks, bytes } = await readChunks(call, ref, taskSessionId);
    active.throwIfAborted();
    await current();
    return Buffer.concat(chunks, bytes);
  });
}

export function parseResultArtifact(rawBytes, ref, taskSessionId, requestId) {
  if (rawBytes.length !== ref.bytes) throw artifactError(taskSessionId);
  const actualVersion = 'sha256:' + createHash('sha256').update(rawBytes).digest('hex');
  if (actualVersion !== ref.version) throw artifactError(taskSessionId);
  let full;
  try { full = JSON.parse(rawBytes.toString('utf8')); }
  catch { throw artifactError(taskSessionId); }
  if (!full || typeof full !== 'object' || Array.isArray(full) || full.request_id !== requestId
    || (full.taskSessionId !== undefined && full.taskSessionId !== taskSessionId)) {
    throw Object.assign(new Error('BRIDGE_RECEIPT_IDENTITY_MISMATCH'), { taskSessionId, state: 'outcome_unknown' });
  }
  return full;
}
