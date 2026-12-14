import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { resolve } from 'node:path';
import { cp, mkdtemp, readFile, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { test } from 'node:test';
import { verifyProtocolVectors, verifyAndroidLicenses, verifyEntries, verifyMediaSources, verifyRemoteSources, verifyHarnessConsumerSources, verifyInteropReleaseSources } from './remote-source-integrity.ts';

const bytes = Buffer.from('固定上游原文\n');
const sha256 = createHash('sha256').update(bytes).digest('hex');
const entry = { path: 'fixture.txt', bytes: bytes.length, sha256 };

test('相同原文逐字节通过长度与摘要验证', async () => {
  assert.equal(await verifyEntries(resolve('fixture'), [entry], async () => bytes), 1);
});

test('内容与长度篡改、缺失和重复清单均阻止通过', async () => {
  await assert.rejects(verifyEntries(resolve('fixture'), [entry], async () => Buffer.from('变更原文')));
  await assert.rejects(verifyEntries(resolve('fixture'), [{ ...entry, bytes: bytes.length + 1 }], async () => bytes));
  await assert.rejects(verifyEntries(resolve('fixture'), [entry], async () => { throw Error('缺少固定原文'); }));
  await assert.rejects(verifyEntries(resolve('fixture'), [entry, entry], async () => bytes));
  await assert.rejects(verifyEntries(resolve('fixture'), [], async () => bytes));
});

test('越界路径与无效摘要不能冒充合法来源', async () => {
  for (const path of ['../escape', '/absolute', 'nested/../../escape']) {
    await assert.rejects(verifyEntries(resolve('fixture'), [{ ...entry, path }], async () => bytes));
  }
  await assert.rejects(verifyEntries(resolve('fixture'), [{ ...entry, sha256: '0' }], async () => bytes));
});

test('当前 Remote 原文、协议向量和 Android 分发许可完整', async () => {
  assert.ok(await verifyRemoteSources() > 20);
});

test('Git blob 按完整原文字节校验，错误或无效对象摘要阻止通过', async () => {
  const gitBlob = createHash('sha1').update(`blob ${bytes.length}\0`).update(bytes).digest('hex');
  assert.equal(await verifyEntries(resolve('fixture'), [{ ...entry, gitBlob }], async () => bytes), 1);
  for (const invalid of ['0', '0'.repeat(40)]) {
    await assert.rejects(verifyEntries(resolve('fixture'), [{ ...entry, gitBlob: invalid }], async () => bytes), /Git blob/u);
  }
});

test('媒体来源拒绝身份篡改、漏登原文、缺许可与缺少 Git blob', async () => {
  const base = await mkdtemp(resolve(tmpdir(), 'oai-media-integrity-'));
  await cp(new URL('./remote/fixtures/media-upstream/', import.meta.url), base, { recursive: true });
  const path = resolve(base, 'source.json');
  const source = JSON.parse(await readFile(path, 'utf8'));
  assert.equal(await verifyMediaSources(base), source.files.length);
  for (const changed of [
    { ...source, repository: 'other/repository' },
    { ...source, commit: '0'.repeat(40) },
    { ...source, files: source.files.filter(entry => entry.path !== 'LICENSE') },
    { ...source, files: source.files.slice(1) },
    { ...source, files: source.files.map((entry, index) => index ? entry : { ...entry, gitBlob: undefined }) },
  ]) {
    await writeFile(path, JSON.stringify(changed));
    await assert.rejects(verifyMediaSources(base));
  }
  await writeFile(path, JSON.stringify(source));
  await writeFile(resolve(base, 'unregistered.ts'), '// 未登记原文\n');
  await assert.rejects(verifyMediaSources(base), /清单不完整/u);
});

test('媒体原文被篡改时即使文件仍在清单内也阻止通过', async () => {
  const base = await mkdtemp(resolve(tmpdir(), 'oai-media-integrity-'));
  await cp(new URL('./remote/fixtures/media-upstream/', import.meta.url), base, { recursive: true });
  await writeFile(resolve(base, 'LICENSE'), '篡改的许可原文');
  await assert.rejects(verifyMediaSources(base), /摘要不匹配/u);
});

test('官方桌面消费者拒绝包版本或npm发行完整性篡改', async () => {
  const base = await mkdtemp(resolve(tmpdir(), 'oai-harness-consumer-integrity-'));
  await cp(new URL('./remote-interop/harness-fixtures/', import.meta.url), base, { recursive: true });
  const path = resolve(base, 'source.json');
  const source = JSON.parse(await readFile(path, 'utf8'));
  assert.equal(await verifyHarnessConsumerSources(base), 5);
  source.files[0].version = '0.2.1';
  await writeFile(path, JSON.stringify(source));
  await assert.rejects(verifyHarnessConsumerSources(base), /来源身份不匹配/u);
});

test('Remote 0.6.11 原生传输拒绝混入其他版本或未登记文件', async () => {
  const base = await mkdtemp(resolve(tmpdir(), 'oai-release-consumer-integrity-'));
  await cp(new URL('./remote-interop/release-fixtures/', import.meta.url), base, { recursive: true });
  const path = resolve(base, 'source.json');
  const source = JSON.parse(await readFile(path, 'utf8'));
  assert.equal(await verifyInteropReleaseSources(base), 18);
  for (const changed of [
    { ...source, release: 'v0.6.5' },
    // 旧主线曾与正式包原文一致，仍须阻止回退或混用两个提交的身份。
    { ...source, checkedMain: '980e126f935d21ec1b5c456c24bbe0c40ddbd5a6' },
    { ...source, checkedMain: source.commit },
    { ...source, commit: source.checkedMain },
    { ...source, checkedMain: '0'.repeat(40) },
    { ...source, npmIntegrity: 'sha512-invalid' },
    { ...source, files: source.files.slice(1) },
  ]) {
    await writeFile(path, JSON.stringify(changed));
    await assert.rejects(verifyInteropReleaseSources(base));
  }
  await writeFile(path, JSON.stringify(source));
  await writeFile(resolve(base, 'unregistered.ts'), '// 未登记\n');
  await assert.rejects(verifyInteropReleaseSources(base), /清单不完整/u);
});

test('向量来源拒绝替换整个摘要表、缺失或额外原文', async () => {
  const base = await mkdtemp(resolve(tmpdir(), 'oai-protocol-integrity-'));
  await cp(resolve('apps/android/gateway-client/src/test/resources/dsh-remote'), base, { recursive: true });
  const path = resolve(base, 'SHA256SUMS');
  const sums = await readFile(path, 'utf8');
  assert.equal(await verifyProtocolVectors(base), 26);
  await writeFile(path, sums.slice(sums.indexOf('\n') + 1));
  await assert.rejects(verifyProtocolVectors(base), /向量清单/u);
  await writeFile(path, sums);
  await writeFile(resolve(base, 'fixtures/extra.json'), '{}');
  await assert.rejects(verifyProtocolVectors(base), /清单不完整/u);
});

test('Android 分发的 Remote 许可不能错用其他提交或仓库', async () => {
  const base = await mkdtemp(resolve(tmpdir(), 'oai-license-integrity-'));
  await cp(resolve('apps/android/gateway-client/src/main/assets/licenses/remote'), base, { recursive: true });
  assert.equal(await verifyAndroidLicenses(base), 7);
  const path = resolve(base, 'sources.json');
  const sources = JSON.parse(await readFile(path, 'utf8'));
  const license = sources.licenseAssets.find(item => item.asset === 'dsh-remote-MIT.txt');
  for (const changed of [{ commit: '0'.repeat(40) }, { repository: 'other/repo' }, { sourcePath: 'COPYING' }]) {
    const licenseAssets = sources.licenseAssets.map(item => item === license ? { ...license, ...changed } : item);
    await writeFile(path, JSON.stringify({ licenseAssets }));
    await assert.rejects(verifyAndroidLicenses(base), /Remote 许可身份/u);
  }
});
