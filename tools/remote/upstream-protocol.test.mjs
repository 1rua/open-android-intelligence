// 固定上游的额外套件只验证原文行为。Android 不发布模型共享、二进制工作区或在线传输升级能力。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { upstreamModules } from '../remote-interop/upstream-modules.mjs';

const root = new URL('../../apps/android/gateway-client/src/test/resources/dsh-remote/fixtures/protocol/v1/', import.meta.url);
const read = async path => JSON.parse(await readFile(new URL(path, root), 'utf8'));
const { load } = await upstreamModules();
const protocol = await load('packages/protocol/src/index.ts');

const requests = {
  list: protocol.listRequestSchema, open: protocol.openRequestSchema, attach: protocol.attachRequestSchema,
  chunk: protocol.chunkRequestSchema, close: protocol.closeRequestSchema,
};
const responses = {
  list: protocol.modelShareListResponseSchema, open: protocol.modelShareOpenResponseSchema,
  attach: protocol.attachResponseSchema, chunk: protocol.modelShareChunkResponseSchema, close: protocol.modelShareCloseResponseSchema,
};

function binaryFrame({ prefixHex, headerJson, bodyHex }) {
  // 保留上游 JSON 中的重复键和转义键，长度按原始 UTF-8 字节计算。
  const header = Buffer.from(headerJson, 'utf8');
  const length = Buffer.alloc(4);
  length.writeUInt32BE(header.length);
  return Buffer.concat([Buffer.from(prefixHex, 'hex'), length, header, Buffer.from(bodyHex, 'hex')]);
}

const operations = {
  parseModelShareRequest: input => requests[input.method].parse(input.params),
  parseModelShareResponse: input => responses[input.method].parse(input.result),
  parseRpcRequestPayload: input => protocol.rpcRequestPayloadSchema.parse(input),
  decodeBinaryWorkspaceFrame: input => protocol.decodeMessage(binaryFrame(input)),
};
const upstreamOnly = new Map([
  ['model-share', 19], ['transport-upgrade-rpc', 6], ['workspace-binary-headers', 6],
]);

const manifest = await read('manifest.json');
for (const [name, count] of upstreamOnly) {
  const suite = await read(manifest.suites.find(item => item.name === name).path);
  assert.equal(suite.name, name);
  assert.equal(suite.cases.length, count);
  for (const row of suite.cases) {
    test('上游专属向量 ' + row.name, () => {
      const run = operations[row.operation];
      assert.equal(typeof run, 'function', '上游向量操作未登记');
      if (!row.expect.accepted) {
        assert.throws(() => run(row.input), error => !(error instanceof TypeError));
        return;
      }
      const result = run(row.input);
      if (Object.hasOwn(row.expect, 'value')) assert.deepEqual(result, row.expect.value);
    });
  }
}

test('原协议对照网关路由的服务源与控制端点', async () => {
  for (const { name, server, route, origin } of await read('account/gateway-discovery.json')) {
    const expected = origin === null ? undefined : { lane: route.lane, origin };
    assert.deepEqual(protocol.parseGatewayRoute(server, route), expected, name);
  }
});

test('原协议使用默认信封协商大消息并验证二进制工作区帧', async () => {
  const { request, accepted } = await read('negotiation/secure-message-limit.json');
  assert.equal(request.payload.params.maxMessageBytes, protocol.NEGOTIATED_SECURE_MESSAGE_BYTES);
  assert.equal(accepted.payload.result.maxMessageBytes, protocol.NEGOTIATED_SECURE_MESSAGE_BYTES);
  for (const input of [request, accepted]) assert.deepEqual(protocol.decodeMessage(protocol.encodeMessage(input)), input);
  const { message, frameHex, officeOpen, officeDescriptor } = await read('workspace/binary-read.json');
  message.payload.result.data = Uint8Array.from(message.payload.result.data);
  const frame = Uint8Array.from(Buffer.from(frameHex, 'hex'));
  assert.deepEqual(protocol.encodeMessage(message), frame);
  assert.deepEqual(protocol.decodeMessage(frame), message);
  assert.deepEqual(protocol.workspaceDownloadOpenSchema.parse(officeOpen), officeOpen);
  assert.deepEqual(protocol.workspaceDownloadDescriptorSchema.parse(officeDescriptor), officeDescriptor);
});

test('原协议按 ACP 数据面重组图片且保留重放标记', async () => {
  const parts = await read('acp/image-fragments.json');
  const replayed = await read('acp/replayed-frame.json');
  assert.deepEqual(parts.map(protocol.imageFrameReceiver('codex')), [undefined, undefined]);
  const receive = protocol.imageFrameReceiver('acp');
  const [partial, complete] = parts.map(receive);
  assert.equal(partial, undefined);
  assert.equal(complete.streamId, 'session:external');
  assert.equal(complete.frame.method, 'session/update');
  assert.equal(complete.frame.params.update.content.data, 'R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7');
  assert.deepEqual(receive(replayed), replayed);
  assert.equal(replayed.replayed, true);
});
