import assert from 'node:assert/strict';
import fs, { mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { syncBuiltinESMExports } from 'node:module';
import { basename, join } from 'node:path';
import { test } from 'node:test';
import { bind, challenge, claim, finish, fixture, start } from './phone-skill-fixtures.mjs';

async function failCapture(t, simulateFailure) {
  const runtime = fixture();
  const { key } = await bind(runtime);
  const session = await start(runtime, 'ui.capture_som');
  const { requestId } = await claim(session, await challenge(session, runtime.deviceId, key));
  const receipt = { requestId, state: 'completed', result: {}, imageBase64: 'iVBORw0KGgo=' };
  const createDirectory = fs.mkdtempSync;
  t.mock.method(fs, 'mkdtempSync', prefix => createDirectory(join(runtime.temp, basename(prefix))));
  t.after(() => {
    t.mock.restoreAll();
    syncBuiltinESMExports();
  });
  simulateFailure();
  syncBuiltinESMExports();
  const output = await finish(session, receipt, key);
  assert.equal(output.requestId, requestId);
  assert.equal(output.state, 'outcome_unknown');
  assert.equal(output.imagePath, undefined);
  return { output, temp: runtime.temp };
}

function recoveredImage(temp) {
  const trash = readdirSync(temp).find(name => name.startsWith('oai-phone-control-trash-'));
  assert.ok(trash);
  return join(temp, trash, 'uncommitted');
}

test('截图写入后同步失败，回收文件里没有未交付的截图字节', async t => {
  const sync = fs.fsyncSync;
  let syncFailed = false;
  const { output, temp } = await failCapture(t, () => {
    t.mock.method(fs, 'fsyncSync', file => {
      if (syncFailed) return sync(file);
      syncFailed = true;
      throw Error('EIO');
    });
  });
  assert.equal(output.error, 'EIO');
  assert.equal(statSync(recoveredImage(temp)).size, 0);
});

test('截图无法改名交付时回收空文件并保留原有内容', async t => {
  const rename = fs.renameSync;
  let original;
  const { output, temp } = await failCapture(t, () => {
    t.mock.method(fs, 'renameSync', (from, to) => {
      if (basename(to) === 'screen.png') {
        mkdirSync(to);
        original = join(to, '保留内容');
        writeFileSync(original, '已有文件');
      }
      return rename(from, to);
    });
  });
  assert.equal(output.error, 'INVALID_INPUT_OR_RESPONSE');
  assert.equal(statSync(recoveredImage(temp)).size, 0);
  assert.equal(readFileSync(original, 'utf8'), '已有文件');
});

test('暂存路径变更时仅清空本次截图并保留替换文件', async t => {
  const rename = fs.renameSync;
  let original, replacement;
  const { output } = await failCapture(t, () => {
    t.mock.method(fs, 'renameSync', (from, to) => {
      if (basename(to) !== 'screen.png') return rename(from, to);
      replacement = from;
      original = from + '.saved';
      rename(from, original);
      writeFileSync(replacement, '保留替换内容', { flag: 'wx' });
      throw Error('EIO');
    });
  });
  assert.equal(output.error, 'IMAGE_CLEANUP_FAILED');
  assert.equal(statSync(original).size, 0);
  assert.equal(readFileSync(replacement, 'utf8'), '保留替换内容');
});

test('文件系统拒绝清空截图时返回固定错误并停止回收', async t => {
  const { output, temp } = await failCapture(t, () => {
    t.mock.method(fs, 'fsyncSync', () => { throw Error('EIO'); });
    t.mock.method(fs, 'ftruncateSync', () => { throw Error('EIO'); });
  });
  assert.equal(output.error, 'IMAGE_CLEANUP_FAILED');
  assert.deepEqual(readdirSync(temp).filter(name => name.startsWith('oai-phone-control-trash-')), []);
});

function reportCloseError(t) {
  const close = fs.closeSync;
  let closed = false;
  t.mock.method(fs, 'closeSync', file => {
    const written = fs.fstatSync(file).size;
    close(file);
    if (closed || written !== 8) return;
    closed = true;
    throw Error('EIO');
  });
}

test('截图句柄实际关闭后报告错误时回收空文件', async t => {
  const { output, temp } = await failCapture(t, () => reportCloseError(t));
  const imageDirectory = readdirSync(temp).find(name => name.startsWith('oai-phone-') &&
    !name.startsWith('oai-phone-control-trash-'));
  assert.ok(imageDirectory);
  assert.deepEqual(readdirSync(join(temp, imageDirectory)), []);
  assert.equal(statSync(recoveredImage(temp)).size, 0);
  assert.equal(output.error, 'EIO');
});

test('关闭失败后重新打开截图时核对句柄身份，保留路径上的替换文件', async t => {
  const open = fs.openSync;
  const rename = fs.renameSync;
  let original, replacement;
  const { output } = await failCapture(t, () => {
    reportCloseError(t);
    t.mock.method(fs, 'openSync', (file, flags, mode) => {
      if (!replacement && typeof file === 'string' && basename(file) === 'screen.png') {
        replacement = file;
        original = file + '.saved';
        rename(file, original);
        writeFileSync(replacement, '保留替换内容', { flag: 'wx' });
      }
      return open(file, flags, mode);
    });
  });
  assert.equal(output.error, 'IMAGE_CLEANUP_FAILED');
  assert.equal(readFileSync(replacement, 'utf8'), '保留替换内容');
  assert.equal(statSync(original).size, 8);
});
