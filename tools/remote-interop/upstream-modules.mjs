// 两条探针共用正式版模块表。每个上游路径只能来自一份登记原文。
import assert from 'node:assert/strict';
import * as fs from 'node:fs/promises';
import { createTsVmLoader, loadVerifiedFixtures } from '../remote/shared-vm-loader.mjs';

export const releaseCommit = 'fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc';
export const remoteVersion = '0.6.11';

const aliases = {
  '@ds-harness-remote/client-core': 'packages/client-core/src/index.ts',
  '@ds-harness-remote/crypto': 'packages/crypto/src/index.ts',
  '@ds-harness-remote/protocol': 'packages/protocol/src/index.ts',
  '@ds-harness-remote/protocol/base64url': 'packages/protocol/src/base64url.ts',
  '@ds-harness-remote/webrtc': 'packages/webrtc/src/index.ts',
  'ds-harness-remote-p2p': 'packages/p2p/src/node.ts',
};

async function pinnedModules() {
  const sources = new Map();
  for (const path of ['./fixtures/', './release-fixtures/', '../remote-server/fixtures/',
    '../../integrations/oai-android-mcp/test/fixtures/dsh-remote/']) {
    const { index, sources: files } = await loadVerifiedFixtures(new URL(path, import.meta.url), {
      expectedCommit: releaseCommit, verifyGitBlob: true, pathKey: 'path', useFixture: true,
    });
    assert.equal(index.release, 'v' + remoteVersion);
    assert.equal(index.repository, 'liguobao/ds-harness-remote');
    for (const [id, code] of files) {
      if (!id.endsWith('.ts')) continue;
      assert.ok(!sources.has(id), '重复的固定上游路径 ' + id);
      sources.set(id, code);
    }
  }
  return sources;
}

// 官方下载工具清理临时目录时保留原始内容供人工复核。
async function moveToTrash(path) {
  const trash = new URL('../../.worktrees/trash/', import.meta.url);
  await fs.mkdir(trash, { recursive: true });
  await fs.rename(path, new URL('interop-' + crypto.randomUUID(), trash));
}

export async function upstreamModules(probeHome) {
  const doubles = { 'node:fs/promises': { ...fs, rm: moveToTrash } };
  if (probeHome) doubles['node:os'] = { homedir: () => probeHome };
  const packages = ['zod', '@lukeburns/clatterjs', '@noble/ciphers/chacha', '@noble/ciphers/webcrypto',
    '@noble/curves/ed25519', '@noble/hashes/hkdf', '@noble/hashes/sha256'];
  const virtualModules = Object.fromEntries(packages.map(name => [name, () => import(name)]));
  return createTsVmLoader({ sources: await pinnedModules(), aliases, doubles, virtualModules });
}

// 仿真客户端复用相同的 ESM 依赖解析目录。
export const loadClatter = () => import('@lukeburns/clatterjs');
