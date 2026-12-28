import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { chmodSync, cpSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, statSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import * as yaml from 'yaml';
import { configure } from '../../integrations/skills/oai-phone-control/scripts/profile.mjs';

const remote = `- id: ds-harness-remote
  name: ds-harness-remote
  config:
    enabled: true
    role: host
    loopback:
      ports: [] # 原注释
    terminal:
      enabled: false
`;
const other = `- id: another-plugin
  config:
    ports: [10001]
    testValue: "保留引号和 # 符号"
`;

function fixture(text, override = other) {
  const temp = mkdtempSync(join(tmpdir(), 'oai-web-profile-'));
  const home = join(temp, '.dsh');
  const profile = join(home, 'profiles', 'web');
  mkdirSync(profile, { recursive: true, mode: 0o700 });
  const file = join(profile, 'cordis.patch.yml');
  const root = join(home, 'cordis.patch.yml');
  writeFileSync(file, text, { mode: 0o600 });
  writeFileSync(root, override, { mode: 0o600 });
  return { temp, home, file, root, profile };
}

// 对应 DSH Web 的默认套件顺序与原版 Remote 0.6.11 插件安装声明。
const plugin = 'ds-harness-remote';
const bundles = ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app', plugin];
const bundle = `- insert:
    - id: ds-harness-remote
      name: 'ds-harness-remote'
      inject:
        - webServer
      config:
        enabled: true
        role: host
        serverUrl: https://dsh.r2049.cn
        codex:
          enabled: true
          binary: codex
`;

function install(profile, active = bundles, patch = bundle, version = '0.6.11') {
  const directory = join(profile, 'node_modules', plugin);
  mkdirSync(directory, { recursive: true });
  writeFileSync(join(profile, 'package.json'), JSON.stringify({
    name: 'dsh-profile-web', private: true, dsh: { profile: { bundles: active } },
  }));
  writeFileSync(join(directory, 'package.json'), JSON.stringify({
    name: plugin, version, dsh: { bundle: { patch: './cordis.patch.yml' } },
  }));
  writeFileSync(join(directory, 'cordis.patch.yml'), patch);
  return directory;
}

test('首次配置仅插入一个数字，预览不写入，重复调用不重写，原注释与权限完整保留', () => {
  for (const [before, after] of [
    ['[]', '[41783]'],
    ['[3000, 9090]', '[3000, 9090, 41783]'],
    ['[3000,]', '[3000, 41783,]'],
    ['\n        - 3000 # 旧项\n        - 9090', '\n        - 3000 # 旧项\n        - 9090 # 原注释\n        - 41783'],
  ]) {
    const text = (other + remote.replace('[]', before)).replaceAll('\n', '\r\n');
    const expected = (other + remote.replace('[] # 原注释', after + (after.startsWith('[') ? ' # 原注释' : '')))
      .replaceAll('\n', '\r\n');
    const { home, file, root } = fixture(text);
    assert.deepEqual(configure(false, home, yaml), { port: 41783, status: 'ready' });
    assert.equal(readFileSync(file, 'utf8'), text);
    assert.deepEqual(configure(true, home, yaml), { port: 41783, status: 'configured', activation: 'reload_required' });
    assert.equal(readFileSync(file, 'utf8'), expected);
    assert.equal(readFileSync(root, 'utf8'), other);
    const info = statSync(file);
    assert.equal(info.mode & 0o777, 0o600);
    assert.equal(configure(true, home, yaml).status, 'already_configured');
    assert.equal(statSync(file).ino, info.ino);
  }
});

test('覆盖层冲突、别名、无授权目标及格式异常均保留原文', () => {
  for (const sample of [
    [remote, remote], [remote, '- id: other\n  config: {loopback: {ports: []}}\n'],
    [other], [remote + remote], [remote + '---\n' + other], [remote, other + '---\n' + remote], [remote.replace('role: host', 'role: client')],
    [remote.replace('[]', '[1023]')], [remote.replace('[]', '["3000"]')],
    [remote.replace('[]', '&ports []')], [remote.replace('[]', '[3000,3000]')],
    [remote.replace('[]', '[')], [remote.replace('ports: []', 'ports: []\n      ports: [8080]')],
  ]) {
    const { home, file } = fixture(...sample);
    assert.throws(() => configure(true, home, yaml));
    assert.equal(readFileSync(file, 'utf8'), sample[0]);
  }
});

test('授权 Host 缺少回环设置或仅有空映射时补全端口，保留原配置、注释与换行', () => {
  for (const config of [
    '\n    role: host # 原注释\n    terminal: { enabled: false }',
    ' {role: host, terminal: {enabled: false}}',
    ' {enabled: true, loopback: {}} # 原注释',
    '\n    enabled: true\n    loopback: {} # 原注释',
    ' {}',
  ]) {
    const text = (other + remote.slice(0, remote.indexOf('config:') + 7) + config).replaceAll('\n', '\r\n');
    const { home, file, root } = fixture(text);
    assert.equal(configure(false, home, yaml).status, 'ready');
    assert.equal(readFileSync(file, 'utf8'), text);
    assert.equal(configure(true, home, yaml).status, 'configured');
    const after = readFileSync(file, 'utf8');
    const expected = yaml.parse(text);
    expected[1].config.loopback = { ports: [41783] };
    assert.deepEqual(yaml.parse(after), expected);
    assert.equal(after.replace(/(?:loopback: \{ )?ports: \[41783\](?: \})?(?:, |\r\n    )?/, ''), text);
    assert.equal(readFileSync(root, 'utf8'), other);
    assert.equal(configure(true, home, yaml).status, 'already_configured');
  }
});

test('原版新装 Web 的空配置或无关条目只新增一条完整覆盖，保留默认服务和 Codex', () => {
  for (const [text, mode] of [
    ['# 初始化\r\n[] # 旧注释\r\n', 0o644], ['[]', 0o640], [other, 0o600],
  ]) {
    const { home, profile, file } = fixture(text);
    const pluginDir = install(profile);
    chmodSync(file, mode);
    assert.equal(configure(false, home, yaml).status, 'ready');
    assert.equal(readFileSync(file, 'utf8'), text);
    assert.equal(configure(true, home, yaml).status, 'configured');
    const next = readFileSync(file, 'utf8');
    const expected = yaml.parse(bundle)[0].insert[0].config;
    expected.loopback = { ports: [41783] };
    assert.deepEqual(yaml.parse(next), [{ id: plugin, name: plugin, config: expected }, ...yaml.parse(text)]);
    assert.equal(next.replace(/(?:- )?\{"id":.*\}(?:\n)?/, ''), text);
    assert.equal(readFileSync(join(pluginDir, 'cordis.patch.yml'), 'utf8'), bundle);
    assert.equal(statSync(file).mode & 0o777, mode);
    assert.equal(configure(true, home, yaml).status, 'already_configured');
  }
});

test('新装缺少授权依据、插件禁用、重复套件及嵌套同名声明时均拒绝写入', () => {
  for (const [text, ...args] of [
    ['[]', bundles.slice(0, 2)], ['[]', [...bundles, plugin]], ['[]', [...bundles, 'custom']],
    ['[]', bundles, bundle.replace('role: host', 'role: client')], ['[]', bundles, bundle + bundle],
    ['[]', bundles, bundle.replace('enabled: true', 'enabled: false')], ['[]', bundles, bundle, '0.6.10'],
    [remote + bundle], [bundle], [remote.replace('enabled: true', 'enabled: false')],
    [remote.replace('  config:', '  disabled: true\n  config:')], [remote.replace('role: host', 'role: null')],
    [remote.replace('ports: []', 'ports: null')], [remote.replace('loopback:\n      ports: []', 'loopback: null')],
  ]) {
    const { home, profile, file } = fixture(text);
    install(profile, ...args);
    assert.throws(() => configure(false, home, yaml));
    assert.throws(() => configure(true, home, yaml));
    assert.equal(readFileSync(file, 'utf8'), text);
  }
});

test('命令行从本机 DSH 安装包复用 YAML，无需启动 DSH 或手动安装依赖', () => {
  const { temp, profile, file } = fixture('# 初始化\n[]\n');
  install(profile);
  const cli = join(temp, 'cli');
  mkdirSync(join(cli, 'lib'), { recursive: true });
  writeFileSync(join(cli, 'package.json'), JSON.stringify({ name: '@deepseek-ai/dsh', bin: { dsh: 'lib/bin.js' } }));
  writeFileSync(join(cli, 'lib', 'bin.js'), "throw Error('禁止重启')");
  symlinkSync(join('cli', 'lib', 'bin.js'), join(temp, 'dsh'));
  const parser = join(cli, 'node_modules', 'yaml');
  cpSync(join('node_modules', 'yaml'), parser, { recursive: true });
  // 模拟独立安装的私有解析器，避免副本继承共享挂载盘的可写权限。
  chmodSync(parser, 0o700);
  chmodSync(join(parser, 'package.json'), 0o600);
  const command = (...flags) => {
    const script = 'integrations/skills/oai-phone-control/scripts/phone.mjs';
    const result = spawnSync(process.execPath, [script, 'configure', ...flags], {
      encoding: 'utf8', env: { HOME: temp, PATH: temp }, timeout: 4000,
    });
    assert.equal(result.stderr, '');
    assert.equal(result.status, 0, result.stdout);
    return JSON.parse(result.stdout);
  };
  assert.deepEqual(command(), { status: 'ready', port: 41783 });
  assert.equal(readFileSync(file, 'utf8'), '# 初始化\n[]\n');
  assert.deepEqual(command('--apply'), { status: 'configured', port: 41783, activation: 'reload_required' });
  assert.deepEqual(command('--apply'), { status: 'already_configured', port: 41783, activation: 'unverified' });
});

test('目录缺少 DSH 依赖或配置文件权限不明确时不读写其他位置', () => {
  const { home, file } = fixture(remote);
  assert.throws(() => configure(true, home), /ENOENT/);
  chmodSync(file, 0o644);
  assert.throws(() => configure(true, home, yaml), /PROFILE_PERMISSIONS/);
  assert.equal(readFileSync(file, 'utf8'), remote);
});

test('保存时配置已改变就保留外部更新并回收本次暂存文件', () => {
  const { home, profile, file } = fixture(remote);
  const changed = remote.replace('[]', '[9090]');
  const parser = {
    ...yaml,
    parseDocument(text, options) {
      if (text === remote) writeFileSync(file, changed);
      return yaml.parseDocument(text, options);
    },
  };
  assert.throws(() => configure(true, home, parser), /PROFILE_CHANGED/);
  assert.equal(readFileSync(file, 'utf8'), changed);
  assert.deepEqual(readdirSync(profile), ['cordis.patch.yml']);
});
