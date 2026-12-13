import { createHash } from 'node:crypto';
import { readFile, readdir } from 'node:fs/promises';
import { dirname, isAbsolute, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

type SourceEntry = {
  path?: string;
  fixture?: string;
  asset?: string;
  sha256: string;
  bytes?: number;
  gitBlob?: string;
};
type ReadBytes = (path: string) => Promise<Buffer>;

const repository = 'liguobao/ds-harness-remote';
const commit = 'fe8a6017e4cc4ce6c44ed4c0dd57485d17490cbc';
const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

/** 只接受清单目录内的相对路径，错误、缺失与重复条目均阻止门禁通过。 */
function member(base: string, path: string | undefined): string {
  if (typeof path !== 'string' || !path || isAbsolute(path) || path.split(/[\\/]/).includes('..')) {
    throw Error('固定来源路径无效');
  }
  const target = resolve(base, path);
  if (relative(base, target).startsWith('..')) throw Error('固定来源路径越界');
  return target;
}

export async function verifyEntries(base: string, entries: SourceEntry[], read: ReadBytes = path => readFile(path)): Promise<number> {
  if (!Array.isArray(entries) || !entries.length) throw Error('固定来源清单为空');
  const seen = new Set<string>();
  for (const entry of entries) {
    const path = entry.fixture ?? entry.asset ?? entry.path;
    const target = member(base, path);
    if (seen.has(target)) throw Error(`固定来源重复：${path}`);
    seen.add(target);
    verifySourceBytes(entry, path, await read(target));
  }
  return entries.length;
}

function verifySourceBytes(entry: SourceEntry, path: string | undefined, bytes: Buffer): void {
  if (!/^[a-f0-9]{64}$/.test(entry.sha256 ?? '')) throw Error(`来源摘要无效：${path}`);
  if (entry.bytes !== undefined && bytes.length !== entry.bytes) throw Error(`来源长度不匹配：${path}`);
  if (createHash('sha256').update(bytes).digest('hex') !== entry.sha256) throw Error(`来源摘要不匹配：${path}`);
  if (entry.gitBlob !== undefined && (!/^[a-f0-9]{40}$/.test(entry.gitBlob) ||
    createHash('sha1').update(`blob ${bytes.length}\0`).update(bytes).digest('hex') !== entry.gitBlob)) {
    throw Error(`来源 Git blob 不匹配：${path}`);
  }
}

const release = 'v0.6.11';
const checkedMain = '980e126f935d21ec1b5c456c24bbe0c40ddbd5a6';
const npmIntegrity = 'sha512-WBwP+SpYZGESsQrFNYSvRJKViGHhOIuFwTWY1pVaiep0DOFncc1zW/wLqsJ4K6OW9al6vsloY6IHXD2pFFpdqA==';
const licenseSha256 = '6e41a78bbbe0c3ed54d085b661eb5af5a7836f4d40460d54f1469f43b386285d';

type Snapshot = {
  repository: string;
  commit: string;
  release: string;
  checkedMain?: string;
  npmIntegrity?: string;
  files: SourceEntry[];
};

function verifyIdentity(source: Snapshot, transport: boolean): void {
  if (source.repository !== repository || source.commit !== commit || source.release !== release || !Array.isArray(source.files)) {
    throw Error('Remote 固定上游身份或清单不匹配');
  }
  if (transport && (source.checkedMain !== checkedMain || source.npmIntegrity !== npmIntegrity || source.files.length !== 18)) {
    throw Error('Remote 正式包与主线来源身份不匹配');
  }
}

function verifySourcePath(entry: SourceEntry, plugin: boolean): void {
  const expected = plugin ? entry.path?.replace(/^packages\/plugin\/src\//u, '') : undefined;
  if (!entry.path || entry.fixture !== expected || entry.asset !== undefined || !/^[a-f0-9]{40}$/.test(entry.gitBlob ?? '')) {
    throw Error('来源路径或 Git blob 元数据无效');
  }
}

/** 全部 Remote 原文以同一发布提交登记，跨目录引用也须核对原始 Git 对象。 */
async function verifySnapshot(base: string, plugin = false, transport = false): Promise<number> {
  const source: Snapshot = JSON.parse(await readFile(resolve(base, 'source.json'), 'utf8'));
  verifyIdentity(source, transport);
  const entries = source.files;
  if (entries.find(entry => entry.path === 'LICENSE')?.sha256 !== licenseSha256) {
    throw Error('固定来源缺少原始 MIT 许可');
  }
  for (const entry of entries) verifySourcePath(entry, plugin);
  const count = await verifyEntries(base, entries);
  await verifyInventory(base, ['source.json', ...entries.map(entry => entry.fixture ?? entry.path!)]);
  return count;
}

export function verifyMediaSources(base: string): Promise<number> {
  return verifySnapshot(base);
}

export function verifyInteropReleaseSources(base: string): Promise<number> {
  return verifySnapshot(base, false, true);
}

export async function verifyRemoteSources(projectRoot: string = root): Promise<number> {
  let count = 0;
  for (const file of [
    'tools/remote/fixtures/dsh-remote/source.json',
    'tools/remote-server/fixtures/source.json',
    'tools/remote-interop/fixtures/source.json',
    'integrations/oai-android-mcp/test/fixtures/dsh-remote/source.json',
  ]) {
    const target = member(projectRoot, file);
    count += await verifySnapshot(dirname(target), file.endsWith('dsh-remote/source.json'));
  }
  count += await verifyInteropReleaseSources(member(projectRoot, 'tools/remote-interop/release-fixtures'));
  count += await verifyHarnessConsumerSources(member(projectRoot, 'tools/remote-interop/harness-fixtures'));
  count += await verifyMediaSources(member(projectRoot, 'tools/remote/fixtures/media-upstream'));
  count += await verifyProtocolVectors(member(projectRoot, 'apps/android/gateway-client/src/test/resources/dsh-remote'));
  count += await verifyAndroidLicenses(member(projectRoot, 'apps/android/gateway-client/src/main/assets/licenses/remote'));
  return count;
}

export async function verifyProtocolVectors(vectorRoot: string): Promise<number> {
  // 对整个摘要表固定发布版指纹，防止删掉某行或用另一版本的向量和摘要一起替换。
  const text = await readFile(resolve(vectorRoot, 'SHA256SUMS'), 'utf8');
  if (createHash('sha256').update(text).digest('hex') !== 'baeda0ccbe2fe769e5cdf71f9f0bd2233009637b664db0f166b0dfa3a99e1287') {
    throw Error('Remote 0.6.11 向量清单与发布版不匹配');
  }
  const sums = text.split(/\r?\n/).filter(Boolean);
  const vectors = sums.map((line): SourceEntry => {
    const match = /^([a-f0-9]{64})  (.+)$/.exec(line);
    if (!match) throw Error('Remote 向量摘要清单格式无效');
    return { sha256: match[1]!, path: match[2]! };
  });
  await verifyInventory(vectorRoot, ['README.md', 'SHA256SUMS', ...vectors.map(entry => entry.path!)]);
  return verifyEntries(vectorRoot, vectors);
}

export async function verifyAndroidLicenses(licensesRoot: string): Promise<number> {
  const licenses = JSON.parse(await readFile(resolve(licensesRoot, 'sources.json'), 'utf8'));
  if (!Array.isArray(licenses.licenseAssets) || licenses.licenseAssets.some((row: SourceEntry & { commit?: string }) =>
    !/^[a-f0-9]{40}$/.test(row.commit ?? '') || !Number.isSafeInteger(row.bytes) || (row.bytes ?? 0) <= 0)) {
    throw Error('Remote 许可来源元数据无效');
  }
  verifyRemoteLicense(licenses.licenseAssets);
  // WebRTC 上游 notices 保留原始空白；只允许这一精确资产作为 diff 空白例外。
  const notice = licenses.licenseAssets.find((row: SourceEntry) => row.asset === 'webrtc-native-and-third-party.txt');
  if (!notice || notice.bytes !== 788358 || notice.sha256 !== 'd1f9382c6878ac024155fd6d44a5977329108bb8b0a01cea40e4a2f1d7de252e') {
    throw Error('上游 WebRTC 原文例外的固定摘要不匹配');
  }
  const files = licenses.licenseAssets.map((row: SourceEntry) => row.asset!);
  await verifyInventory(licensesRoot, ['sources.json', '说明.txt', ...files]);
  return verifyEntries(licensesRoot, licenses.licenseAssets);
}

function verifyRemoteLicense(entries: (SourceEntry & { commit?: string; repository?: string; sourcePath?: string })[]): void {
  const license = entries.find(row => row.asset === 'dsh-remote-MIT.txt');
  if (!license || license.repository !== repository || license.commit !== commit ||
      license.sourcePath !== 'LICENSE' || license.sha256 !== licenseSha256) {
    throw Error('Android 分发的 Remote 许可身份与发布版不匹配');
  }
}

async function verifyInventory(base: string, paths: string[]): Promise<void> {
  const expected = new Set(paths);
  const observed: string[] = [];
  async function visit(directory: string): Promise<void> {
    for (const entry of await readdir(directory, { withFileTypes: true })) {
      const path = resolve(directory, entry.name);
      if (entry.isDirectory()) await visit(path);
      else if (entry.isFile()) observed.push(relative(base, path));
      else throw Error('互通来源不允许符号链接或特殊文件');
    }
  }
  await visit(base);
  if (observed.length !== expected.size || observed.some(path => !expected.has(path))) throw Error('互通来源目录与清单不完整');
}

export async function verifyHarnessConsumerSources(base: string): Promise<number> {
  const source = JSON.parse(await readFile(resolve(base, 'source.json'), 'utf8'));
  const packages: Record<string, string> = {
    '@deepseek-ai/dsh-client-connection': 'sha512-GuUgWVWP3+ngXcZhU9ctzVxD78owjP1JVIbXNIGJm2RW9avhBg3590x95EJNPD4YIFuOISg72q8pbXT4Nd1UMw==',
    '@deepseek-ai/dsh-api-gateway': 'sha512-pVBKLnxB9D3VrN3OfmpTLZir3UI2sTydbOjsHe6Ae6o0Zi3TBBAyMmz1BsLygUn11jDWYKwKywftOgskWm8zxg==',
    '@deepseek-ai/dsh-api-session-controller': 'sha512-BtAWPuxMzaEKTQWR2D4vNbZf+3eJ9Zi9Y2XFx843SJF/nECakC+QVXeT3WB+YguU0i+9RqEf4Fy/R7nXNfJOyw==',
  };
  if (source.repository !== 'deepseek-ai/deepseek-harness' || source.licenseCommit !== '39163dd30f703a79079e2d2446545cff3c453738' ||
      source.licenseSha256 !== 'ebb4f09972aee8608be255debaf78451a68e95c290f55c240dec2ecfa16ea6be' ||
      !Array.isArray(source.files) || source.files.length !== 4 || source.files.some((entry: { package: string; version: string; tarballIntegrity: string }) =>
        entry.version !== '0.2.2-rc.1' || !packages[entry.package] || packages[entry.package] !== entry.tarballIntegrity)) {
    throw Error('Harness 0.2.2-rc.1 官方消费者来源身份不匹配');
  }
  const entries: SourceEntry[] = [...source.files, { path: 'LICENSE', sha256: source.licenseSha256 }];
  const count = await verifyEntries(base, entries);
  await verifyInventory(base, ['source.json', ...entries.map(entry => entry.path!)]);
  return count;
}
