import assert from 'node:assert/strict';
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, statSync, writeFileSync } from 'node:fs';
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
  const home = mkdtempSync(join(tmpdir(), 'oai-web-profile-'));
  const profile = join(home, 'profiles', 'web');
  mkdirSync(profile, { recursive: true, mode: 0o700 });
  const file = join(profile, 'cordis.patch.yml');
  const root = join(home, 'cordis.patch.yml');
  writeFileSync(file, text, { mode: 0o600 });
  writeFileSync(root, override, { mode: 0o600 });
  return { home, file, root };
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
    assert.deepEqual(configure(true, home, yaml), { port: 41783, status: 'configured' });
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

test('目录缺少 DSH 依赖或配置文件权限不明确时不读写其他位置', () => {
  const { home, file } = fixture(remote);
  assert.throws(() => configure(true, home), /ENOENT/);
  chmodSync(file, 0o644);
  assert.throws(() => configure(true, home, yaml), /PROFILE_PERMISSIONS/);
  assert.equal(readFileSync(file, 'utf8'), remote);
});
