import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { findBuildTools, measure } from './measure-installed-apk.mjs';

const artifact = {
  packageName: 'com.openandroidintelligence.mobile', versionName: '1.2.3', versionCode: 123,
  debuggable: false, sha256: 'a'.repeat(64), abis: ['arm64-v8a'], apkBytes: 30_000_000,
};
const stats = {
  packageName: 'com.openandroidintelligence.mobile', versionName: '1.2.3', versionCode: 123,
  debuggable: false, sha256: 'a'.repeat(64), supportedAbis: ['arm64-v8a', 'armeabi-v7a'],
  appBytes: 72_000_000, dataBytes: 8_000_000, cacheBytes: 1_000_000,
  firstInstallTime: 12345, lastUpdateTime: 12345, stopped: false,
};
const verified = { physical: true, 'clean-install': true, initialized: true };

test('构建工具优先采用指定版本，默认选取最新完整正式版并跳过残缺安装', () => {
  const sdk = mkdtempSync(join(tmpdir(), 'oai-build-tools-'));
  const root = join(sdk, 'build-tools');
  for (const version of ['35.0.0', '36.0.0', '36.0.10', '36.0.9', '37.0.0', '38.0.0.pending']) {
    const path = join(root, version);
    mkdirSync(path, { recursive: true });
    for (const tool of ['aapt2', 'apksigner', 'd8']) {
      if (version !== '37.0.0' || tool !== 'd8') writeFileSync(join(path, tool), '');
    }
  }
  assert.equal(findBuildTools(sdk), join(root, '36.0.10'));
  assert.equal(findBuildTools(sdk, '36.0.0'), join(root, '36.0.0'));
  assert.throws(() => findBuildTools(sdk, '37.0.0'), /构建工具/);
});

test('缓存包含在数据内，两项预算恰好达标时可通过验收', () => {
  const result = measure(artifact, { stats, emulator: false }, verified);
  assert.equal(result.installedBytes, 80_000_000);
  assert.equal(result.result, 'VERIFIED');
});

test('应用占用、安装包体积各多一个字节都不能通过', () => {
  const device = { emulator: false, stats: { ...stats, dataBytes: 8_000_001 } };
  assert.equal(measure(artifact, device, verified).result, 'FAILED');
  const large = { ...artifact, apkBytes: 30_000_001 };
  assert.equal(measure(large, { stats, emulator: false }, verified).result, 'FAILED');
});

test('模拟器和多架构本地包仅能演练，不能冒充真机分发成品', () => {
  const local = { ...artifact, abis: ['x86_64', 'arm64-v8a'] };
  assert.equal(measure(local, { stats, emulator: true }, {}).result, 'REHEARSAL');
  assert.throws(() => measure(local, { stats, emulator: false }, verified), /ARM64/);
  assert.throws(() => measure(artifact, { stats, emulator: true }, verified), /模拟器/);
});

test('独立副本即使满足所有前提也不算作生产包验收', () => {
  const packageName = 'com.openandroidintelligence.mobile.verification356';
  const device = { stats: { ...stats, packageName }, emulator: false };
  assert.equal(measure({ ...artifact, packageName }, device, verified).result, 'REPLICA');
  assert.throws(() => measure(artifact, device, verified), /不一致/);
});

test('缺少首次安装与首次启动确认，或安装被覆盖、应用未启动时不能通过', () => {
  const device = { stats, emulator: false };
  assert.equal(measure(artifact, device, {}).result, 'REHEARSAL');
  for (const key of ['clean-install', 'initialized']) {
    assert.throws(() => measure(artifact, device, { ...verified, [key]: false }), /确认/);
  }
  for (const change of [{ lastUpdateTime: 56789 }, { stopped: true }]) {
    assert.throws(() => measure(artifact, { emulator: false, stats: { ...stats, ...change } }, verified), /确认/);
  }
});

test('系统返回零数据时保留原始统计，不报告已达标或推断初始化失败', () => {
  const device = { emulator: false, stats: { ...stats, dataBytes: 0, cacheBytes: 0 } };
  const report = measure(artifact, device, verified);
  assert.equal(report.result, 'INCOMPLETE_DATA_STATS');
  assert.equal(report.initializationConfirmed, true);
  assert.equal(report.appBytes, 72_000_000);
  assert.equal(report.installedBytes, null);
  assert.equal(report.withinBudget, null);
});

test('拒绝其他包、错误签名成品摘要、错误版本、空统计及不兼容设备', () => {
  const mismatches = [
    { packageName: 'other.package' }, { sha256: 'b'.repeat(64) }, { versionName: '2' }, { versionCode: 124 },
    { debuggable: true }, { supportedAbis: ['x86_64'] }, { appBytes: 0 }, { dataBytes: -1 },
    { cacheBytes: 9_000_000 }, { appBytes: undefined },
  ];
  for (const change of mismatches) {
    const device = { stats: { ...stats, ...change }, emulator: false };
    assert.throws(() => measure(artifact, device, verified), /不一致|不支持|统计/);
  }
});
