// 查找仿真运行时的可选依赖，只读校验并装载固定上游源码。
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { createRequire, stripTypeScriptTypes } from 'node:module';
import { delimiter, dirname, join, posix, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), '../../..');
const moduleDirectories = [
  'tools/remote-server/node_modules',
  'tools/remote-interop/node_modules',
  'integrations/oai-android-mcp/node_modules',
  'node_modules',
];

function readCommonGitDirectory() {
  const result = spawnSync('git', ['-C', repoRoot, 'rev-parse', '--git-common-dir'], {
    encoding: 'utf8',
    timeout: 3000,
  });
  if (result.status === 0) return result.stdout.trim();
  // 源码归档或没有 Git 的环境可以直接使用本地依赖目录。
  const sourceArchive = result.status === 128 && !existsSync(join(repoRoot, '.git'));
  if (!sourceArchive && result.error?.code !== 'ENOENT') {
    console.warn('[sim_remote_crypto] Git 目录探测失败，继续使用本地依赖目录。');
  }
  return null;
}

/**
 * 按相对路径与主仓库通用目录收集候选 node_modules 路径（绝不硬编码本机路径）。
 */
export function collectNodeModulesDirs() {
  const commonGit = readCommonGitDirectory();
  const roots = commonGit ? [repoRoot, resolve(repoRoot, commonGit, '..')] : [repoRoot];
  const candidates = roots.flatMap(root => moduleDirectories.map(directory => join(root, directory)));
  const envExtra = (process.env.OAI_NODE_FALLBACK_MODULES || '').split(delimiter).filter(Boolean);
  candidates.push(...envExtra);
  return [...new Set(candidates.filter((dir) => existsSync(dir)))];
}

const requireFromHere = createRequire(import.meta.url);

function resolveOptionalPackage(specifier, options) {
  try {
    return requireFromHere.resolve(specifier, options);
  } catch (error) {
    if (error?.code !== 'MODULE_NOT_FOUND' && error?.code !== 'ERR_PACKAGE_PATH_NOT_EXPORTED') {
      console.warn(`[sim_remote_crypto] 解析可选依赖 ${specifier} 失败，继续尝试备选入口。`);
    }
    return null;
  }
}

function tryResolvePackageEntry(specifier) {
  for (const dir of collectNodeModulesDirs()) {
    const entry = resolveOptionalPackage(specifier, { paths: [dir] });
    if (entry) return entry;
  }
  return resolveOptionalPackage(specifier);
}

async function tryImportOptionalPackage(specifier) {
  const resolved = tryResolvePackageEntry(specifier);
  if (resolved) {
    return import(pathToFileURL(resolved).href);
  }
  try {
    return await import(specifier);
  } catch {
    console.warn(`[sim_remote_crypto] 可选依赖 ${specifier} 加载失败，继续使用仿真后备实现。`);
    return null;
  }
}

/**
 * 只读校验固定上游夹具目录的 source.json SHA-256，不修改锁定目录任何文件。
 */
export async function verifyFixtureCatalog(fixtureUrl) {
  const manifest = JSON.parse(await readFile(new URL('source.json', fixtureUrl), 'utf8'));
  const sources = new Map();
  for (const entry of manifest.files) {
    const relPath = entry.path ?? entry.fixture;
    if (!relPath) continue;
    const bytes = await readFile(new URL(relPath, fixtureUrl));
    const digest = createHash('sha256').update(bytes).digest('hex');
    if (digest !== entry.sha256) {
      throw new Error(`固定上游文件摘要不匹配: ${relPath}`);
    }
    if (relPath.endsWith('.ts')) {
      sources.set(relPath, bytes.toString('utf8'));
    }
  }
  return { manifest, sources };
}

const cryptoSpecifiers = [
  '@lukeburns/clatterjs',
  '@noble/ciphers/chacha',
  '@noble/ciphers/webcrypto',
  '@noble/curves/ed25519',
  '@noble/hashes/sha256',
  '@noble/hashes/hkdf',
];

// clatterjs 仅提供 ESM 导入入口，CommonJS 的 resolve 无法解析。
async function importClatter() {
  try {
    const interop = await import('../../remote-interop/upstream-modules.mjs');
    return await interop.loadClatter();
  } catch (error) {
    if (error?.code !== 'ERR_MODULE_NOT_FOUND') throw error;
    return tryImportOptionalPackage('@lukeburns/clatterjs');
  }
}

async function importCryptoPackages() {
  const packages = new Map();
  for (const specifier of cryptoSpecifiers) {
    packages.set(specifier, specifier === '@lukeburns/clatterjs' ? await importClatter() : await tryImportOptionalPackage(specifier));
  }
  return packages;
}

function compileFixtureModules(SourceTextModule, sources, prefix) {
  const compiled = new Map();
  for (const [id, code] of sources) {
    if (!id.startsWith(prefix)) continue;
    compiled.set(id, new SourceTextModule(stripTypeScriptTypes(code, { mode: 'transform' }), {
      identifier: id,
    }));
  }
  return compiled;
}

function resolveFixtureImport(compiled, specifier, referencing) {
  const target = posix.normalize(
    posix.join(posix.dirname(referencing.identifier), specifier.replace(/\.js$/, '.ts')),
  );
  return compiled.get(target);
}

async function loadUpstreamCrypto({ SourceTextModule, SyntheticModule }, sources, packages) {
  if ([...packages.values()].some(module => !module)) return null;
  const compiled = compileFixtureModules(SourceTextModule, sources, 'packages/crypto/src/');
  const base64 = 'packages/protocol/src/base64url.ts';
  const base64Module = new SourceTextModule(stripTypeScriptTypes(sources.get(base64), { mode: 'transform' }), { identifier: base64 });
  const synths = new Map();
  const entry = compiled.get('packages/crypto/src/index.ts');
  await entry.link((specifier, referencing) => {
    if (specifier.startsWith('.')) return resolveFixtureImport(compiled, specifier, referencing);
    if (specifier === '@ds-harness-remote/protocol/base64url') return base64Module;
    if (!synths.has(specifier)) {
      const values = packages.get(specifier);
      synths.set(specifier, new SyntheticModule(
        Object.keys(values),
        function () {
          for (const [key, value] of Object.entries(values)) this.setExport(key, value);
        },
        { identifier: specifier },
      ));
    }
    return synths.get(specifier);
  });
  await entry.evaluate();
  return entry.namespace;
}

async function loadUpstreamProtocol({ SourceTextModule, SyntheticModule }, sources, zodMod) {
  if (!zodMod?.z) return null;
  const compiled = compileFixtureModules(SourceTextModule, sources, 'packages/protocol/src/');
  const zodSynth = new SyntheticModule(
    ['z'],
    function () {
      this.setExport('z', zodMod.z);
    },
    { identifier: 'zod' },
  );
  const entry = compiled.get('packages/protocol/src/index.ts');
  await entry.link((specifier, referencing) => {
    if (specifier === 'zod') return zodSynth;
    if (specifier.startsWith('.')) return resolveFixtureImport(compiled, specifier, referencing);
    throw new Error(`protocol 未登记依赖: ${specifier}`);
  });
  await entry.evaluate();
  return entry.namespace;
}

export async function discoverRuntimeDependencies() {
  const serverFixtureUrl = new URL('../../remote-server/fixtures/', import.meta.url);
  const interopFixtureUrl = new URL('../../remote-interop/fixtures/', import.meta.url);
  const [{ sources: serverSources }, { sources: interopSources }] = await Promise.all([
    verifyFixtureCatalog(serverFixtureUrl),
    verifyFixtureCatalog(interopFixtureUrl),
  ]);

  const wsMod = await tryImportOptionalPackage('ws');
  const WebSocket = wsMod?.WebSocket || wsMod?.default || globalThis.WebSocket;
  if (!WebSocket) throw new Error('未找到可用的 WebSocket 客户端实现');

  const zodMod = await tryImportOptionalPackage('zod');
  const cryptoPackages = await importCryptoPackages();
  const vm = await import('node:vm');
  const hasVmModules = typeof vm.SourceTextModule === 'function' && typeof vm.SyntheticModule === 'function';
  return {
    WebSocket,
    upstreamCrypto: hasVmModules ? await loadUpstreamCrypto(vm, new Map([...serverSources, ...interopSources]), cryptoPackages) : null,
    upstreamProtocol: hasVmModules ? await loadUpstreamProtocol(vm, serverSources, zodMod) : null,
  };
}
