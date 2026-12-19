import { randomUUID } from 'node:crypto';
import { chmodSync, lstatSync, readFileSync, realpathSync, renameSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { homedir } from 'node:os';
import { delimiter, dirname, isAbsolute, join, resolve } from 'node:path';
import { isDeepStrictEqual } from 'node:util';
import { port } from './exchange.mjs';

const remote = 'ds-harness-remote';
const filename = 'cordis.patch.yml';
// 仅在清单和随包声明都匹配 0.6.11 原版 Web Host 时，才允许为新安装添加覆盖项。
const defaultBundles = ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app', remote];
const defaultHost = {
  id: remote, name: remote,
  config: { enabled: true, role: 'host', serverUrl: 'https://dsh.r2049.cn', codex: { enabled: true, binary: 'codex' } },
};
const firstOverride = { ...defaultHost, config: { ...defaultHost.config, loopback: { ports: [port] } } };

export function mergePorts(ports) {
  const valid = value => Number.isInteger(value) && value >= 1024 && value <= 65535;
  if (!Array.isArray(ports) || !ports.every(valid)) throw Error('INVALID_PORTS');
  const merged = [...new Set([...ports, port])];
  if (merged.length > 16) throw Error('PORT_LIST_FULL');
  return { ports: merged };
}

// 权限、文件类型或配置层次不确定时回到 DSH 的本地设置入口。
function checkOwner(path, kind = 'profile') {
  const info = lstatSync(path);
  if (info.uid !== process.getuid() || (info.mode & 0o022)) throw Error('PROFILE_PERMISSIONS');
  if (kind === 'directory' && !info.isDirectory()) throw Error('PROFILE_DIRECTORY');
  if (kind !== 'directory' && !info.isFile()) throw Error('PROFILE_PERMISSIONS');
  if (kind === 'profile' && info.nlink !== 1) throw Error('PROFILE_PERMISSIONS');
  return info.mode & 0o7777;
}

function readText(path) {
  const raw = readFileSync(path);
  const text = raw.toString('utf8');
  if (!Buffer.from(text).equals(raw)) throw Error('INVALID_PROFILE_ENCODING');
  return text;
}

function readPatch(path, optional = false, mode = 0o600) {
  if (optional && !lstatSync(path, { throwIfNoEntry: false })) return '';
  if (checkOwner(path) !== mode) throw Error('PROFILE_PERMISSIONS');
  return readText(path);
}

function readDocument(text, yaml) {
  const document = yaml.parseDocument(text, { prettyErrors: false, logLevel: 'error' });
  if (document.errors.length || document.warnings.length) throw Error('INVALID_PROFILE');
  yaml.visit(document, (_, node) => {
    if (yaml.isAlias(node) || node?.anchor || node?.tag) throw Error('AMBIGUOUS_PROFILE');
  });
  return document;
}

function checkHome(text, yaml) {
  if (!text) return;
  const document = readDocument(text, yaml);
  if (!yaml.isSeq(document.contents)) throw Error('INVALID_PROFILE');
  yaml.visit(document, (_, node) => {
    if (typeof node?.value === 'string' && /ds-harness-remote|loopback/.test(node.value)) {
      throw Error('PROFILE_OVERRIDE');
    }
  });
}

function hostSettings(entry, yaml) {
  const config = entry.get('config');
  if (!yaml.isMap(config) || entry.has('insert') || entry.has('group')) throw Error('INVALID_PROFILE');
  if (config.has('role') && config.get('role') !== 'host') throw Error('HOST_REQUIRED');
  if (config.has('enabled') && config.get('enabled') !== true) throw Error('HOST_REQUIRED');
  if (entry.has('disabled') && entry.get('disabled') !== false) throw Error('HOST_REQUIRED');
  return config;
}

function findHost(entries, yaml) {
  // insert 或分组内的同名声明也会影响最终绑定，不能仅按顶层名称挑一个。
  const matches = [];
  yaml.visit(entries, (_, node) => {
    if (yaml.isMap(node) && (node.get('id') === remote || node.get('name') === remote)) matches.push(node);
  });
  if (!matches.length) return undefined;
  const [entry] = matches;
  const index = entries.items.indexOf(entry);
  if (matches.length !== 1 || index < 0 || entry.get('id') !== remote || entry.get('name') !== remote) {
    throw Error('AMBIGUOUS_PROFILE');
  }
  return index;
}

function profileTarget(text, yaml) {
  const entries = readDocument(text, yaml).contents;
  if (!yaml.isSeq(entries) || !entries.items.every(item => yaml.isMap(item))) throw Error('INVALID_PROFILE');
  const index = findHost(entries, yaml);
  if (index === undefined) return { entries };
  const config = hostSettings(entries.items[index], yaml);
  const loopback = config.get('loopback');
  if (loopback !== undefined && !yaml.isMap(loopback)) throw Error('INVALID_PROFILE');
  const ports = loopback?.get('ports');
  if (ports !== undefined && !yaml.isSeq(ports)) throw Error('INVALID_PORTS');
  return { entries, index, config, loopback, ports };
}

// 按原始字符位置插入一个元素，其他字段、引号、注释和换行均保持原样。
function appendPort(text, node) {
  const last = node.items.at(-1);
  if (node.flow) {
    const at = last ? last.range[1] : node.range[0] + 1;
    return text.slice(0, at) + (last ? ', ' : '') + port + text.slice(at);
  }
  const start = text.lastIndexOf('\n', last.range[0]) + 1;
  const indent = /^( *)- +$/.exec(text.slice(start, last.range[0]));
  if (!indent) throw Error('INVALID_PORTS');
  const end = text.indexOf('\n', last.range[1]);
  const newline = text.includes('\r\n') ? '\r\n' : '\n';
  const line = indent[1] + '- ' + port;
  if (end < 0) return text + newline + line;
  return text.slice(0, end + 1) + line + newline + text.slice(end + 1);
}

// 原文只插入缺少的字段，兼容块式、行内和空映射，不重新序列化用户其他设置。
function insertFirst(text, node, value, sequence = false) {
  const start = node.range[0];
  if (node.flow) {
    return text.slice(0, start + 1) + value + (node.items.length ? ', ' : '') + text.slice(start + 1);
  }
  const indent = text.slice(text.lastIndexOf('\n', start) + 1, start);
  if (!/^ *$/.test(indent)) throw Error('INVALID_PROFILE');
  const newline = text.includes('\r\n') ? '\r\n' : '\n';
  return text.slice(0, start) + (sequence ? '- ' : '') + value + newline + indent + text.slice(start);
}

function addPort(text, { config, loopback, ports }, expected) {
  const values = ports?.items.map(item => item?.value) ?? [];
  const merged = mergePorts(values).ports;
  if (values.length !== new Set(values).size) throw Error('INVALID_PORTS');
  if (values.includes(port)) return text;
  expected.loopback ??= {};
  expected.loopback.ports = merged;
  if (ports) return appendPort(text, ports);
  if (loopback) return insertFirst(text, loopback, `ports: [${port}]`);
  return insertFirst(text, config, `loopback: { ports: [${port}] }`);
}

function manifest(directory) {
  const path = join(directory, 'package.json');
  checkOwner(path, 'package');
  return JSON.parse(readText(path));
}

function remotePackage(profile) {
  const modules = join(profile, 'node_modules');
  const directory = join(modules, remote);
  checkOwner(modules, 'directory');
  checkOwner(directory, 'directory');
  const installed = manifest(directory);
  if (installed.name !== remote || installed.version !== '0.6.11' ||
      installed.dsh?.bundle?.patch !== './' + filename) throw Error('INVALID_REMOTE_VERSION');
  return directory;
}

function activeBundles(profile) {
  const app = manifest(profile);
  const bundles = app.dsh?.profile?.bundles;
  if (app.name !== 'dsh-profile-web' || app.private !== true || !Array.isArray(bundles) ||
      bundles.filter(name => name === remote).length !== 1) throw Error('AMBIGUOUS_PROFILE');
  return bundles;
}

// DSH 的覆盖项会替换整个 config。仅允许复制已核对的官方默认值，绝不覆盖自定义套件。
function checkDefaultHost(profile, yaml) {
  if (!isDeepStrictEqual(activeBundles(profile), defaultBundles)) throw Error('AMBIGUOUS_PROFILE');
  const path = join(remotePackage(profile), filename);
  checkOwner(path, 'package');
  const bundle = readDocument(readText(path), yaml).toJSON();
  const expected = [{ insert: [{ ...defaultHost, inject: ['webServer'] }] }];
  if (!isDeepStrictEqual(bundle, expected)) throw Error('AMBIGUOUS_PROFILE');
}

function prepare(text, yaml, profile, mode) {
  const target = profileTarget(text, yaml);
  const expected = target.entries.toJSON();
  // DSH 初建空文件时使用系统默认权限。仅无私有配置的原版空表或它的首次输出可沿用该权限。
  if (mode !== 0o600 && expected.length && !isDeepStrictEqual(expected, [firstOverride])) {
    throw Error('PROFILE_PERMISSIONS');
  }
  if (!target.config || mode !== 0o600) checkDefaultHost(profile, yaml);
  let next;
  if (target.config) {
    next = addPort(text, target, expected[target.index].config);
  } else {
    expected.unshift(firstOverride);
    next = insertFirst(text, target.entries, JSON.stringify(firstOverride), true);
  }
  if (!isDeepStrictEqual(profileTarget(next, yaml).entries.toJSON(), expected)) throw Error('PORT_MERGE_FAILED');
  return next;
}

// 某些新装环境只在 DSH 本体中带有 YAML 库。核对程序入口与包名，不执行 dsh 命令。
function cliModules() {
  for (const dir of (process.env.PATH ?? '').split(delimiter)) {
    const executable = join(dir, 'dsh');
    if (!isAbsolute(dir) || !lstatSync(executable, { throwIfNoEntry: false })) continue;
    const actual = realpathSync(executable);
    const root = dirname(dirname(actual));
    if (actual !== join(root, 'lib', 'bin.js')) throw Error('INVALID_PROFILE_PARSER');
    checkOwner(root, 'directory');
    const cli = manifest(root);
    if (cli.name !== '@deepseek-ai/dsh' || cli.bin?.dsh !== 'lib/bin.js') throw Error('INVALID_PROFILE_PARSER');
    return join(root, 'node_modules');
  }
  throw Error('INVALID_PROFILE_PARSER');
}

function loadInstalled(profile) {
  const modules = dirname(remotePackage(profile));
  activeBundles(profile);
  const hasLocal = lstatSync(join(modules, 'yaml'), { throwIfNoEntry: false });
  const root = hasLocal ? modules : cliModules();
  checkOwner(root, 'directory');
  const directory = join(root, 'yaml');
  checkOwner(directory, 'directory');
  const parser = manifest(directory);
  if (parser.name !== 'yaml' || !parser.version.startsWith('2.')) throw Error('INVALID_PROFILE_PARSER');
  return createRequire(import.meta.url)(directory);
}

function webHome() {
  const home = join(homedir(), '.dsh');
  const { DSH_HOME: root, DSH_PROFILE: name, DSH_PROFILE_DIR: directory } = process.env;
  if (root && resolve(root) !== home) throw Error('OTHER_PROFILE');
  if (name && name !== 'web') throw Error('OTHER_PROFILE');
  if (directory && resolve(directory) !== join(home, 'profiles', 'web')) throw Error('OTHER_PROFILE');
  return home;
}

export function configure(apply, home = webHome(), parser) {
  if (!process.getuid) throw Error('PROFILE_PERMISSIONS');
  const profile = join(home, 'profiles', 'web');
  for (const path of [home, join(home, 'profiles'), profile]) checkOwner(path, 'directory');
  const yaml = parser ?? loadInstalled(profile);
  const base = join(home, filename);
  const file = join(profile, filename);
  const override = readPatch(base, true);
  checkHome(override, yaml);
  const mode = checkOwner(file);
  if (![0o600, 0o640, 0o644].includes(mode)) throw Error('PROFILE_PERMISSIONS');
  const text = readPatch(file, false, mode);
  const next = prepare(text, yaml, profile, mode);
  if (text === next) return { port, status: 'already_configured' };
  if (!apply) return { port, status: 'ready' };
  writePatch({ profile, base, file, override, text, next, mode, yaml });
  return { port, status: 'configured' };
}

function writePatch({ profile, base, file, override, text, next, mode, yaml }) {
  const temporary = join(profile, '.' + randomUUID() + '.pending');
  // 临时文件先保持私有。仅在原件核对通过后沿用原权限，避免受当前进程的 umask 影响。
  writeFileSync(temporary, next, { mode: 0o600, flag: 'wx', flush: true });
  if (next !== prepare(text, yaml, profile, mode)) throw Error('PROFILE_CHANGED');
  if (text !== readPatch(file, false, mode) || override !== readPatch(base, true)) throw Error('PROFILE_CHANGED');
  if (checkOwner(temporary) !== mode) chmodSync(temporary, mode);
  if (next !== readPatch(temporary, false, mode)) throw Error('PROFILE_CHANGED');
  renameSync(temporary, file);
  if (next !== readPatch(file, false, mode)) throw Error('PROFILE_CHANGED');
}
