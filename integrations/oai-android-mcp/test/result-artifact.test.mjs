import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { PhoneMcpBridge } from '../src/bridge.mjs';
import { assistantRecord, authority, fixed, receiptRuntime } from './receipt-fixture.mjs';

test('超长回执直接在内存中分块读取并校验字节长度、SHA-256 与内层身份，不触发落盘下载；显式 read_artifact 保持下载交付', async () => {
  const { summary, raw, version, fullPayload, payloadLength } = oversizedReceipt();
  await checkDownload(summary, raw, version, payloadLength);
  await checkIntegrity(summary, raw, version);
  await checkIdentity(summary, raw, fullPayload);
});

function oversizedReceipt() {
  const payloadLength = 300_000;
  const fullPayload = {
    request_id: 'target-oversized-001',
    taskSessionId: 'task-1',
    state: 'completed',
    execution: { status: 'succeeded' },
    resultAvailable: true,
    result: { snapshotId: 'snap-long', payload: 'x'.repeat(payloadLength) },
  };
  const raw = Buffer.from(JSON.stringify(fullPayload), 'utf8');
  const version = `sha256:${createHash('sha256').update(raw).digest('hex')}`;

  const summary = {
    request_id: 'target-oversized-001',
    taskSessionId: 'task-1',
    state: 'completed',
    execution: { status: 'succeeded' },
    resultAvailable: true,
    resultArtifact: {
      artifactId: 'result-target-oversized-001',
      path: 'artifacts/result-target-oversized-001',
      mimeType: 'application/json',
      bytes: raw.length,
      version,
    },
  };
  return { summary, raw, version, fullPayload, payloadLength };
}

function memoryFileServer(bytes, reportedVersion, { mutateOnSecondStat = false } = {}) {
  let statCalls = 0;
  return (method, args) => {
    assert.equal(args.workspaceFileScopeId, 'task-1');
    assert.equal(args.path, 'artifacts/result-target-oversized-001');
    const absolutePath = `/phone-capabilities/${args.workspaceFileScopeId}/${args.path}`;
    if (method === 'stat') {
      statCalls += 1;
      return {
        absolutePath,
        version: mutateOnSecondStat && statCalls > 1 ? `sha256:${'0'.repeat(64)}` : reportedVersion,
        bytes: bytes.length,
      };
    }
    if (method === 'readBytes') {
      const { offset, length } = args.range;
      const end = Math.min(bytes.length, offset + length);
      return {
        absolutePath,
        version: reportedVersion,
        bytes: bytes.length,
        offset,
        data: new Uint8Array(bytes.subarray(offset, end)),
        eof: end === bytes.length,
      };
    }
    throw new Error(`UNEXPECTED_METHOD_${method}`);
  };
}

async function checkDownload(summary, raw, version, payloadLength) {
  let explicitDownloadCalls = 0;
  const validRuntime = receiptRuntime({
    taskHistory: [assistantRecord(summary)],
    scopedFiles: memoryFileServer(raw, version),
    downloadHandler: async (args) => {
      explicitDownloadCalls += 1;
      return { status: 'downloaded', localPath: `/tmp/explicit/${args.path}`, bytes: 18 };
    },
  });
  const validBridge = new PhoneMcpBridge(validRuntime, authority);
  const loaded = await validBridge.call('request_result', {
    ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-oversized-001',
  });
  assert.equal(loaded.result.snapshotId, 'snap-long');
  assert.equal(loaded.result.payload.length, payloadLength);
  assert.equal(loaded.resultArtifact.version, version);
  // 自动读取长回执绝不调用落盘到 Downloads 的 remote_download_file，且应完成分块读取
  assert.equal(explicitDownloadCalls, 0);
  assert.equal(validRuntime.calls.some(call => call.operation === 'remote_download_file'), false);
  assert.ok(validRuntime.calls.filter(call => call.operation === 'workspaceFiles/readBytes').length >= 2);
  assert.equal(validRuntime.calls.filter(call => call.operation === 'workspaceFiles/stat').length, 2);

  // 显式 android_read_artifact 仍保持既有 remote_download_file 下载交付语义
  const explicitArtifact = await validBridge.call('read_artifact', {
    ...fixed, taskSessionId: 'task-1', artifactId: 'som-shot-1',
  });
  assert.equal(explicitDownloadCalls, 1);
  assert.equal(explicitArtifact.status, 'downloaded');
}

async function checkIntegrity(summary, raw, version) {
  // 篡改一个字节（长度不变但 SHA-256 变化）必须拒绝
  const tampered = Buffer.from(raw);
  tampered[tampered.length - 4] = tampered[tampered.length - 4] === 0x78 ? 0x79 : 0x78;
  const tamperedRuntime = receiptRuntime({
    taskHistory: [assistantRecord(summary)],
    scopedFiles: memoryFileServer(tampered, version),
  });
  await assert.rejects(
    new PhoneMcpBridge(tamperedRuntime, authority).call('request_result', {
      ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-oversized-001',
    }),
    (error) => error.message === 'BRIDGE_ARTIFACT_INTEGRITY_FAILED' && error.state === 'outcome_unknown',
  );

  // 读取期间远端文件版本发生变更必须拒绝
  const changedDuringReadRuntime = receiptRuntime({
    taskHistory: [assistantRecord(summary)],
    scopedFiles: memoryFileServer(raw, version, { mutateOnSecondStat: true }),
  });
  await assert.rejects(
    new PhoneMcpBridge(changedDuringReadRuntime, authority).call('request_result', {
      ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-oversized-001',
    }),
    (error) => error.message === 'BRIDGE_ARTIFACT_INTEGRITY_FAILED' && error.state === 'outcome_unknown',
  );
}

async function checkIdentity(summary, raw, fullPayload) {
  // 内层 JSON 的 request_id 不匹配时必须拒绝伪造
  const forgedRaw = Buffer.from(JSON.stringify({ ...fullPayload, request_id: 'other-request-99999' }), 'utf8');
  const forgedVersion = `sha256:${createHash('sha256').update(forgedRaw).digest('hex')}`;
  const forgedSummary = { ...summary, resultArtifact: { ...summary.resultArtifact, bytes: forgedRaw.length, version: forgedVersion } };
  const forgedRuntime = receiptRuntime({
    taskHistory: [assistantRecord(forgedSummary)],
    scopedFiles: memoryFileServer(forgedRaw, forgedVersion),
  });
  await assert.rejects(
    new PhoneMcpBridge(forgedRuntime, authority).call('request_result', {
      ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-oversized-001',
    }),
    (error) => error.message === 'BRIDGE_RECEIPT_IDENTITY_MISMATCH' && error.state === 'outcome_unknown',
  );

  // 缺少内存受限文件通道时绝不回退调用 remote_download_file
  let fallbackDownloadCalled = false;
  const noMemoryRuntime = receiptRuntime({
    taskHistory: [assistantRecord(summary)],
    downloadHandler: async () => { fallbackDownloadCalled = true; return { status: 'downloaded', localPath: '/tmp/should-not-run', bytes: raw.length }; },
  });
  await assert.rejects(
    new PhoneMcpBridge(noMemoryRuntime, authority).call('request_result', {
      ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-oversized-001',
    }),
    (error) => error.message === 'BRIDGE_ARTIFACT_INTEGRITY_FAILED' && error.state === 'outcome_unknown',
  );
  assert.equal(fallbackDownloadCalled, false);
}

function screenActionReceipt() {
  const requestId = 'target-screen-action-0001';
  const taskSessionId = 'task-1';
  const facts = { request_id: requestId, taskSessionId, state: 'completed', execution: { status: 'succeeded' } };
  const raw = Buffer.from(JSON.stringify({
    ...facts, resultAvailable: true, result: { performed: true },
    ui: { snapshotId: 'snapshot-old', nodes: ['旧屏幕正文'.repeat(60_000)] },
    artifacts: [{ artifactId: 'old-screenshot' }],
  }));
  const version = `sha256:${createHash('sha256').update(raw).digest('hex')}`;
  const artifactId = `result-${requestId}`;
  const path = `artifacts/${artifactId}`;
  const summary = { ...facts, resultAvailable: true, resultArtifact: { artifactId, path, bytes: raw.length, version } };
  const redacted = {
    ...facts, resultAvailable: true, result: { performed: true },
    ui: { snapshotId: null, nodes: [], packageName: null, foregroundPackage: null, observationError: 'LOCAL_AUTHORIZATION_CHANGED' },
    artifacts: [],
  };
  return { taskSessionId, requestId, raw, version, path, summary, redacted };
}

test('长屏幕动作回执在文件读取期间失去读屏许可时，交付同一请求裁剪后的观察结果', async (t) => {
  const { taskSessionId, requestId, raw, version, path, summary, redacted } = screenActionReceipt();
  for (const [label, failMethod, failCall] of [
    ['首次 stat', 'stat', 1],
    ['第二块 readBytes', 'readBytes', 2],
    ['末次 stat', 'stat', 2],
  ]) {
    await t.test(label, async () => {
      const taskHistory = [assistantRecord(summary)];
      let callsBeforeRevocation = 0;
      const runtime = receiptRuntime({
        taskHistory,
        scopedFiles(method, args) {
          assert.equal(args.workspaceFileScopeId, taskSessionId);
          assert.equal(args.path, path);
          if (method === failMethod && ++callsBeforeRevocation === failCall) {
            taskHistory[0] = assistantRecord(redacted);
            throw Object.assign(new Error('手机产物不可用'), { code: 'CONTROL_ARTIFACT_UNAVAILABLE' });
          }
          const file = { absolutePath: `/phone-capabilities/${taskSessionId}/${path}`, version, bytes: raw.length };
          if (method === 'stat') return file;
          assert.equal(method, 'readBytes');
          const { offset, length } = args.range;
          const end = Math.min(raw.length, offset + length);
          return { ...file, offset, data: new Uint8Array(raw.subarray(offset, end)), eof: end === raw.length };
        },
      });
      const result = await new PhoneMcpBridge(runtime, authority).call('request_result', {
        ...fixed, taskSessionId, targetRequestId: requestId,
      });
      assert.deepEqual(result, { ...fixed, ...redacted });
      assert.deepEqual(runtime.calls.filter(call => call.operation === 'remote_read_session').map(call => call.args), [
        { ...fixed, sessionId: taskSessionId },
        { ...fixed, sessionId: taskSessionId },
      ]);
      assert.equal(runtime.calls.some(call => ['remote_send_message', 'remote_download_file'].includes(call.operation)), false);
    });
  }
});
