// 只读测量分发成品。--initialized 表示测试人已确认首次启动完成。
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { parseArgs } from 'node:util';

const project = resolve(import.meta.dirname, '../../..');
const sdk = process.env.ANDROID_SDK_ROOT || process.env.ANDROID_HOME || join(project, '.toolchains/android-sdk');
const packageName = 'com.openandroidintelligence.mobile';
const abi = 'arm64-v8a';
const installedLimit = 80_000_000;
const apkLimit = 30_000_000;

// 默认选择已安装的最新完整正式版。显式指定时不得静默切换到另一版工具。
export function findBuildTools(sdkRoot, version) {
  const root = join(sdkRoot, 'build-tools');
  const versions = version ? [version] : readdirSync(root)
    .filter(name => /^\d+\.\d+\.\d+$/.test(name))
    .sort((a, b) => b.localeCompare(a, 'en', { numeric: true }));
  for (const name of versions) {
    const directory = join(root, name);
    const present = tool => statSync(join(directory, tool), { throwIfNoEntry: false })?.isFile();
    if (['aapt2', 'apksigner', 'd8'].every(present)) return directory;
  }
  throw new Error('未找到可用的 Android 构建工具，请检查 SDK 和 ANDROID_BUILD_TOOLS_VERSION');
}

function run(command, args, input) {
  return execFileSync(command, args, {
    input, encoding: 'utf8', timeout: 60_000, stdio: ['pipe', 'pipe', 'pipe'],
  }).trim();
}

function sha256(bytes) {
  return createHash('sha256').update(bytes).digest('hex');
}

export function inspectApk(path, replica = false) {
  const buildTools = findBuildTools(sdk, process.env.ANDROID_BUILD_TOOLS_VERSION);
  const apk = resolve(path);
  const bytes = readFileSync(apk);
  const badging = run(join(buildTools, 'aapt2'), ['dump', 'badging', apk]);
  const pkg = /^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'/m.exec(badging);
  if (pkg?.[1] !== (replica ? packageName + '.verification356' : packageName)) throw new Error('APK 应用标识不匹配');
  const abis = /^native-code: (.+)$/m.exec(badging)?.[1].replaceAll("'", '').split(' ');
  if (!abis?.includes(abi)) throw new Error('需要含 ARM64 的 APK');
  run(join(buildTools, 'apksigner'), ['verify', apk]);
  return {
    packageName: pkg[1], versionCode: Number(pkg[2]), versionName: pkg[3], abis,
    debuggable: /^application-debuggable$/m.test(badging), sha256: sha256(bytes), apkBytes: bytes.length,
  };
}

function compileProbe() {
  const buildTools = findBuildTools(sdk, process.env.ANDROID_BUILD_TOOLS_VERSION);
  const scratch = join(project, 'tmp');
  mkdirSync(scratch, { recursive: true });
  const directory = mkdtempSync(join(scratch, 'storage-probe-'));
  const platform = join(sdk, 'platforms/android-37.1/android.jar');
  run('javac', [
    '--release', '17', '-cp', platform, '-d', directory, join(import.meta.dirname, 'InstalledApkStorageProbe.java'),
  ]);
  run(join(buildTools, 'd8'), [
    '--min-api', '31', '--lib', platform, '--output', directory, join(directory, 'InstalledApkStorageProbe.class'),
  ]);
  return readFileSync(join(directory, 'classes.dex'));
}

// 设备只保留按内容寻址的只读探针，可复用。执行前核对摘要，不覆盖现有文件。
function probeCommand(digest, replica) {
  return [
    'set -eu',
    'cd data/local/tmp',
    'dex=oai-storage-' + digest + '.dex',
    'if [ ! -f "$dex" ]; then umask 077; set -C; cat > "$dex"; chmod 400 "$dex"; fi',
    'actual=$(sha256sum "$dex" | cut -d" " -f1)',
    '[ "$actual" = "' + digest + '" ] || exit 3',
    'CLASSPATH="$PWD/$dex" app_process . InstalledApkStorageProbe' + (replica ? ' replica' : ''),
  ].join('\n');
}

function queryDevice(serial, replica) {
  const adb = process.env.OAI_ADB || join(sdk, 'platform-tools/adb');
  const port = process.env.OAI_ADB_SERVER_PORT;
  const args = [...(port ? ['-P', port] : []), '-s', serial, 'shell', '-T'];
  const shell = (command, input) => run(adb, [...args, command], input);
  if (shell('cmd activity get-current-user') !== '0') throw new Error('探针只能测量当前主用户的应用占用');
  const target = replica ? packageName + '.verification356' : packageName;
  if (!shell('cmd package path ' + target).startsWith('package:')) throw new Error('未安装被测应用');
  const dex = compileProbe();
  const qemu = shell('getprop ro.boot.qemu; getprop ro.kernel.qemu');
  return {
    emulator: serial.startsWith('emulator-') || qemu.split('\n').includes('1'),
    stats: JSON.parse(shell(probeCommand(sha256(dex), replica), dex)),
  };
}

function checkIdentity(artifact, stats) {
  for (const field of ['packageName', 'versionCode', 'versionName', 'debuggable', 'sha256']) {
    if (stats[field] !== artifact[field]) throw new Error('安装包与本地成品不一致，检查 ' + field);
  }
  if (!artifact.abis.some(item => stats.supportedAbis.includes(item))) throw new Error('设备不支持成品的架构');
  for (const field of ['appBytes', 'dataBytes', 'cacheBytes', 'firstInstallTime', 'lastUpdateTime']) {
    if (!Number.isSafeInteger(stats[field]) || stats[field] < 0) throw new Error('系统统计异常，检查 ' + field);
  }
  if (stats.appBytes === 0 || stats.cacheBytes > stats.dataBytes) throw new Error('系统统计不完整');
}

function checkAcceptance(artifact, stats, emulator, options) {
  if (!options.physical) return;
  if (emulator) throw new Error('模拟器只能演练，不能用于真机验收');
  if (artifact.abis.join() !== abi) throw new Error('仅限单一 ARM64 架构分发包');
  if (!options['clean-install'] || stats.firstInstallTime <= 0 || stats.firstInstallTime !== stats.lastUpdateTime) {
    throw new Error('需要确认全新安装，覆盖安装不能用于验收');
  }
  if (!options.initialized || stats.stopped !== false) {
    throw new Error('需要确认首次启动完成');
  }
}

export function measure(artifact, { stats, emulator }, options) {
  checkIdentity(artifact, stats);
  checkAcceptance(artifact, stats, emulator, options);
  // 系统 dataBytes 已经含有 cacheBytes。保留缓存分项方便复核。
  // 部分设备即使已有私有数据也可能报告零。保留原始统计，禁止把下界当成已达标。
  const installedBytes = stats.dataBytes === 0 ? null : stats.appBytes + stats.dataBytes;
  const withinBudget = installedBytes === null ? null : installedBytes <= installedLimit && artifact.apkBytes <= apkLimit;
  const acceptance = artifact.packageName === packageName ? 'VERIFIED' : 'REPLICA';
  const result = options.physical ? (withinBudget ? acceptance : 'FAILED') : 'REHEARSAL';
  return {
    ...artifact, ...stats, emulator, installedBytes, installedLimit, apkLimit, withinBudget,
    cleanInstallConfirmed: Boolean(options['clean-install']),
    initializationConfirmed: Boolean(options.initialized),
    result: installedBytes === null ? 'INCOMPLETE_DATA_STATS' : result,
  };
}

function main() {
  const { values } = parseArgs({
    options: {
      serial: { type: 'string' }, apk: { type: 'string' }, physical: { type: 'boolean' },
      replica: { type: 'boolean' },
      'clean-install': { type: 'boolean' }, initialized: { type: 'boolean' },
    },
  });
  if (!values.serial || !values.apk) throw new Error('请指定 --serial 设备序列号 和 --apk 本地签名成品');
  const report = measure(inspectApk(values.apk, values.replica), queryDevice(values.serial, values.replica), values);
  console.log(JSON.stringify(report, null, 2));
  if (report.result === 'FAILED') process.exitCode = 1;
  if (report.result === 'INCOMPLETE_DATA_STATS') {
    console.error('系统数据占用为零，无法确认完整安装占用。请补查设备存储统计。');
    process.exitCode = 2;
  }
}

if (import.meta.main) {
  try {
    main();
  } catch (error) {
    console.error('无法核验安装占用', error.message);
    process.exitCode = 2;
  }
}
