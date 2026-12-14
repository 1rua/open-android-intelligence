import assert from 'node:assert/strict';
import { mkdtemp, symlink, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { pathToFileURL } from 'node:url';
import { createTsVmLoader, loadVerifiedFixtures } from './shared-vm-loader.mjs';

// 复用 MCP 集成已锁定的 zod 依赖，不在探针中维护第二份依赖版本。
const integrationRequire = createRequire(new URL('../../integrations/oai-android-mcp/package.json', import.meta.url));

import { upstreamModules } from '../remote-interop/upstream-modules.mjs';
const upstream = await upstreamModules();
const protocol = await upstream.load('packages/protocol/src/index.ts');
const fixtureRoot = new URL('./fixtures/media-upstream/', import.meta.url);
const { sources } = await loadVerifiedFixtures(fixtureRoot, {
  expectedCommit: 'fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc',
  pathKey: 'path',
  verifyGitBlob: true,
});

// 只替换未调用的终端与网络边界；文件 scope、路径、stat、分块、图片编码和客户端方法执行上游原文。
function originalModules() {
  class TerminalState {}
  class TerminalController { closeAll() {} }
  class GatewayError extends Error { constructor(code, message) { super(message); this.code = code; } }
  class Gateway {
    constructor(core) { this.core = core; }
    call(endpoint, payload, signal) { return this.core.call(endpoint, payload, signal); }
  }
  const doubles = new Map([
    ['packages/plugin/src/remote-terminal-controller.ts', { RemoteTerminalController: TerminalController, RemoteTerminalState: TerminalState }],
    ['packages/plugin/src/remote-terminal-provider.ts', { pipeTerminalSpawner: () => { throw new Error('媒体探针不得启动终端'); } }],
    ['packages/plugin/src/terminal-policy.ts', { TerminalPolicy: class {} }],
    ['packages/client-core/src/remote-gateway.ts', { RemoteGatewayError: GatewayError, RemoteTypertGateway: Gateway, createRemoteId: () => 'probe-request' }],
    ['packages/client-core/src/harness-questions.ts', { HarnessQuestions: class {} }],
    ['@ds-harness-remote/protocol', protocol],
  ]);
  const virtualModules = {
    zod: () => import(pathToFileURL(integrationRequire.resolve('zod')).href),
    '@ds-harness-remote/client-core': async ({ load }) => {
      const acp = await load('packages/client-core/src/acp-client.ts');
      return { AgentAcpClient: acp.AgentAcpClient, RemoteTypertGateway: Gateway };
    },
  };
  return createTsVmLoader({ sources, doubles, virtualModules });
}
const original = originalModules();

async function workspaceFiles() {
  // 测试现场留在临时目录供复核，不调用永久删除命令。
  const root = await mkdtemp(join(tmpdir(), 'oai-media-original-'));
  const outside = await mkdtemp(join(tmpdir(), 'oai-media-outside-'));
  const bytes = Buffer.alloc(600003);
  for (let i = 0; i < bytes.length; i++) bytes[i] = i % 251;
  await writeFile(join(root, 'report.bin'), bytes);
  await writeFile(join(outside, 'private.bin'), '不能跨工作区读取');
  await symlink(join(outside, 'private.bin'), join(root, 'escape.bin'));
  return { root, outside, bytes };
}
function identity(value, root, bytes) {
  assert.equal(value.absolutePath, join(root, 'report.bin'));
  assert.equal(typeof value.version, 'string');
  assert.notEqual(value.version, '');
  assert.equal(value.bytes, bytes.length);
}

// Codex 的文件面实际由公开 Harness Gateway 转到 CodexWorkspaceBridge，不能虚构 codex.app 文件方法。
test('固定Codex工作区实现真实stat分块形状且每次重新核对Session工作区', async () => {
  const { CodexWorkspaceBridge } = await original.load('packages/plugin/src/codex-workspace-bridge.ts');
  const fixture = await workspaceFiles();
  let cwd = fixture.root;
  const seen = [];
  const bridge = new CodexWorkspaceBridge(async native => { seen.push(native); return cwd; }, () => false, undefined, () => { throw new Error('不应启动终端'); });
  const call = async (method, extra = {}) => {
    const result = await bridge.call(`workspaceFiles/${method}`, { args: { workspaceFileScopeId: 'codex:thread-one', path: 'report.bin', ...extra } }, new AbortController().signal);
    assert.equal(result.ok, true);
    return result.value;
  };
  const before = await call('stat');
  identity(before, fixture.root, fixture.bytes);
  const chunks = [];
  for (let offset = 0; offset < before.bytes;) {
    const length = Math.min(256 * 1024, before.bytes - offset);
    const chunk = await call('readBytes', { range: { offset, length } });
    identity(chunk, fixture.root, fixture.bytes);
    assert.equal(chunk.version, before.version);
    assert.equal(chunk.offset, offset);
    const bytes = Buffer.from(chunk.data, 'base64');
    assert.equal(bytes.toString('base64'), chunk.data);
    assert.equal(bytes.length, length);
    offset += bytes.length;
    assert.equal(chunk.eof, offset === before.bytes);
    chunks.push(bytes);
  }
  assert.deepEqual(Buffer.concat(chunks), fixture.bytes);
  assert.deepEqual(await call('stat'), before);
  assert.ok(seen.every(value => value === 'thread-one'));
  assert.equal(seen.length, 5);
  await assert.rejects(() => bridge.call('workspaceFiles/readBytes', { args: { workspaceFileScopeId: 'codex:thread-one', path: '../private.bin', range: { offset: 0, length: 1 } } }, new AbortController().signal), error => error.code === 'CODEX_WORKSPACE_PATH_DENIED');
  await assert.rejects(() => bridge.call('workspaceFiles/readBytes', { args: { workspaceFileScopeId: 'codex:thread-one', path: 'escape.bin', range: { offset: 0, length: 1 } } }, new AbortController().signal), error => error.code === 'CODEX_WORKSPACE_PATH_DENIED');
  cwd = fixture.outside;
  await assert.rejects(call('stat'), error => error.code === 'CODEX_WORKSPACE_PATH_DENIED');
  await bridge.closeAll();
});

test('原始ACP客户端工具链通过dsh/toolCall绑定backend及公开Session scope', async () => {
  const { WorkspaceBridge } = await original.load('packages/plugin/src/workspace-bridge.ts');
  const { AcpWorkspaceTools } = await original.load('packages/plugin/src/acp/workspace-tools.ts');
  const { AgentAcpClient } = await original.load('packages/client-core/src/acp-client.ts');
  const { AcpSessionTools } = await original.load('packages/app-core/src/services/session-tools.ts');
  const fixture = await workspaceFiles();
  for (const backend of ['hermes', 'antigravity']) {
    const prefix = backend === 'antigravity' ? 'acp' : backend;
    const bridge = new WorkspaceBridge(async native => { assert.equal(native, 'session-one'); return fixture.root; }, () => false, undefined,
      () => { throw new Error('不应启动终端'); }, { parse: value => typeof value === 'string' && value.startsWith(`${prefix}:`)
        ? { sessionId: value, nativeId: value.slice(prefix.length + 1) } : undefined, domain: 'ACP', owns: value => typeof value === 'string' && value.startsWith(`${prefix}:`) });
    const host = new AcpWorkspaceTools(bridge, undefined);
    const requests = [];
    const client = new AgentAcpClient({ async rpc(method, envelope) {
      requests.push({ method, envelope });
      assert.equal(method, 'agent.acp.call');
      assert.equal(envelope.method, 'dsh/toolCall');
      const params = envelope.params;
      assert.equal(params.backend, backend);
      assert.equal(params.sessionId, 'session-one');
      assert.equal(params.args.workspaceFileScopeId, `${prefix}:session-one`);
      return host.call(params.sessionId, params.backend, params.endpoint, params.args);
    } });
    const tools = new AcpSessionTools(client, backend);
    // 应用入口传后端前缀，原工具把 Antigravity 的文件作用域转换为 acp。
    const sessionId = `${backend}:session-one`;
    const stat = await tools.statFile(sessionId, 'report.bin');
    identity(stat, fixture.root, fixture.bytes);
    const chunk = await tools.readBytes(sessionId, 'report.bin', 0, 262144);
    identity(chunk, fixture.root, fixture.bytes);
    assert.equal(chunk.offset, 0); assert.equal(chunk.eof, false);
    assert.deepEqual(Buffer.from(chunk.data, 'base64'), fixture.bytes.subarray(0, 262144));
    assert.equal(requests.length, 2);
    await assert.rejects(host.call('session-one', backend, 'workspaceFiles/stat', { workspaceFileScopeId: `${prefix}:other`, path: 'report.bin' }), error => error.code === 'PERMISSION_DENIED');
    await assert.rejects(tools.statFile(sessionId, 'escape.bin'), error => error.code === 'ACP_WORKSPACE_PATH_DENIED');
    await host.close();
  }
});

test('原始Harness客户端历史附件方法保留真实attachment目录引用和会话request', async () => {
  const { HarnessAlphaClient } = await original.load('packages/client-core/src/harness-alpha-client.ts');
  const calls = [];
  const attachment = { attachmentId: 'image-original', mediaType: 'image/png', bytes: 3, directory: 'authoritative-directory' };
  const client = new HarnessAlphaClient({ async call(endpoint, payload) {
    calls.push({ endpoint, payload });
    return { attachment, data: 'AQID' };
  } });
  assert.deepEqual(await client.sessionAttachment('session-one', attachment), { attachment, data: 'AQID' });
  assert.deepEqual(calls, [{ endpoint: 'session/attachment', payload: { args: { request: { sessionId: 'session-one', attachmentId: 'image-original', attachment } } } }]);
});

test('原始Codex图片编码器给出稳定attachment身份及metadata而不假造文件路径', async () => {
  const { contentBlocks } = await original.load('packages/plugin/src/codex/codex-image-codec.ts');
  const png = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO7ZdhkAAAAASUVORK5CYII=';
  const block = contentBlocks([{ type: 'image', mediaType: 'image/png', data: png, name: '原图.png' }], 'thread:message').at(0);
  assert.equal(block.type, 'image');
  assert.match(block.attachment.attachmentId, /^codex-image:/u);
  assert.equal(block.attachment.mediaType, 'image/png');
  assert.equal(block.attachment.bytes, Buffer.from(png, 'base64').length);
  assert.equal(block.data, png);
  assert.equal(block.path, undefined);
  assert.deepEqual(contentBlocks([{ type: 'image', mediaType: 'image/png', data: png, name: '原图.png' }], 'thread:message').at(0).attachment, block.attachment);
});
