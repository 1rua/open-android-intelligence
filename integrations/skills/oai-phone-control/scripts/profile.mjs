import { randomUUID } from 'node:crypto';
import { lstatSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { homedir } from 'node:os';
import { join, resolve } from 'node:path';
import { port } from './exchange.mjs';

const remote = 'ds-harness-remote';
const filename = 'cordis.patch.yml';

export function mergePorts(ports) {
  const valid = value => Number.isInteger(value) && value >= 1024 && value <= 65535;
  if (!Array.isArray(ports) || !ports.every(valid)) throw Error('INVALID_PORTS');
  const merged = [...new Set([...ports, port])];
  if (merged.length > 16) throw Error('PORT_LIST_FULL');
  return { ports: merged };
}

// 权限、文件类型或配置层次不确定时回到 DSH 的本地设置入口。
function checkOwner(path, directory = false) {
  const info = lstatSync(path);
  if (info.uid !== process.getuid() || (info.mode & 0o022)) throw Error('PROFILE_PERMISSIONS');
  if (directory && !info.isDirectory()) throw Error('PROFILE_DIRECTORY');
  if (!directory && (!info.isFile() || info.nlink !== 1 || (info.mode & 0o7777) !== 0o600)) {
    throw Error('PROFILE_PERMISSIONS');
  }
}

function readPatch(path, optional = false) {
  if (optional && !lstatSync(path, { throwIfNoEntry: false })) return '';
  checkOwner(path);
  const raw = readFileSync(path);
  const text = raw.toString('utf8');
  if (!Buffer.from(text).equals(raw)) throw Error('INVALID_PROFILE_ENCODING');
  return text;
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
  yaml.visit(document, (_, node) => {
    if (typeof node?.value === 'string' && /ds-harness-remote|loopback/.test(node.value)) {
      throw Error('PROFILE_OVERRIDE');
    }
  });
}

function hostSettings(entry, yaml) {
  const config = entry.get('config');
  if (!yaml.isMap(config) || !yaml.isMap(config.get('loopback'))) throw Error('INVALID_PROFILE');
  const role = config.get('role');
  if (role !== undefined && role !== 'host') throw Error('HOST_REQUIRED');
  if (config.get('enabled') === false || entry.get('disabled') === true) throw Error('HOST_REQUIRED');
  return config;
}

function portNode(text, yaml) {
  const entries = readDocument(text, yaml).contents;
  if (!yaml.isSeq(entries)) throw Error('INVALID_PROFILE');
  const matches = entries.items.filter(item =>
    yaml.isMap(item) && (item.get('id') === remote || item.get('name') === remote));
  const entry = matches[0];
  if (matches.length !== 1 || entry.get('id') !== remote || entry.get('name') !== remote) {
    throw Error('AMBIGUOUS_PROFILE');
  }
  const config = hostSettings(entry, yaml);
  const ports = config.get('loopback').get('ports');
  if (!yaml.isSeq(ports)) throw Error('INVALID_PORTS');
  return ports;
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

function prepare(text, yaml) {
  const node = portNode(text, yaml);
  const values = node.items.map(item => item.value);
  const merged = mergePorts(values).ports;
  if (values.length !== new Set(values).size) throw Error('INVALID_PORTS');
  if (values.includes(port)) return text;
  const next = appendPort(text, node);
  const actual = portNode(next, yaml).items.map(item => item.value);
  if (JSON.stringify(actual) !== JSON.stringify(merged)) throw Error('PORT_MERGE_FAILED');
  return next;
}

function loadInstalled(profile) {
  const modules = join(profile, 'node_modules');
  checkOwner(modules, true);
  checkOwner(join(modules, remote), true);
  checkOwner(join(modules, 'yaml'), true);
  const local = createRequire(import.meta.url);
  const installed = local(join(modules, remote, 'package.json'));
  const parser = local(join(modules, 'yaml', 'package.json'));
  if (installed.name !== remote || installed.version !== '0.6.11') throw Error('INVALID_REMOTE_VERSION');
  if (parser.name !== 'yaml' || !parser.version.startsWith('2.')) throw Error('INVALID_PROFILE_PARSER');
  return local(join(modules, 'yaml'));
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
  for (const path of [home, join(home, 'profiles'), profile]) checkOwner(path, true);
  const yaml = parser ?? loadInstalled(profile);
  const base = join(home, filename);
  const file = join(profile, filename);
  const override = readPatch(base, true);
  checkHome(override, yaml);
  const text = readPatch(file);
  const next = prepare(text, yaml);
  if (text === next) return { port, status: 'already_configured' };
  if (!apply) return { port, status: 'ready' };
  const temporary = join(profile, '.' + randomUUID() + '.pending');
  writeFileSync(temporary, next, { mode: 0o600, flag: 'wx', flush: true });
  if (text !== readPatch(file) || override !== readPatch(base, true)) throw Error('PROFILE_CHANGED');
  renameSync(temporary, file);
  if (next !== readPatch(file)) throw Error('PROFILE_CHANGED');
  return { port, status: 'configured' };
}
