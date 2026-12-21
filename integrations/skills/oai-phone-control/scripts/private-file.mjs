import { randomUUID } from 'node:crypto';
import {
  closeSync, constants, fstatSync, fsyncSync, ftruncateSync, lstatSync, mkdtempSync, openSync, renameSync, writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';

// 独立安装的 Skill 没有项目工作区。仅回收本次独占创建的暂存文件，不能移动用户的原始配置。
function recover(temporary) {
  const prefix = 'oai-phone-control-trash-';
  try {
    renameSync(temporary, join(mkdtempSync(join(tmpdir(), prefix)), 'uncommitted'));
  } catch (error) {
    if (error.code !== 'EXDEV') throw error;
    // 系统临时目录跨分区时，移入源分区的私有回收目录，避免复制敏感文件。
    renameSync(temporary, join(mkdtempSync(join(dirname(temporary), '.' + prefix)), 'uncommitted'));
  }
}

function openTemporary(directory) {
  const temporary = join(directory, '.' + randomUUID() + '.pending');
  return { temporary, file: openSync(temporary, 'wx', 0o600) };
}

function writeSynced(file, data) {
  writeFileSync(file, data);
  fsyncSync(file);
}

export function stagePrivateFile(directory, data, commit) {
  const { temporary, file } = openTemporary(directory);
  try {
    try {
      writeSynced(file, data);
    } finally {
      closeSync(file);
    }
    commit(temporary);
  } catch (error) {
    recover(temporary);
    throw error;
  }
}

function requireSameImage(actual, original) {
  if (!actual?.isFile() || actual.ino === 0n || actual.dev !== original.dev || actual.ino !== original.ino ||
    actual.birthtimeNs !== original.birthtimeNs || actual.ctimeNs !== original.ctimeNs) throw Error('IMAGE_FILE_CHANGED');
}

function recoverImage(file, path, original) {
  try {
    try {
      // 原始句柄可直接清空，重新打开的句柄必须先核对文件身份。
      if (original) requireSameImage(fstatSync(file, { bigint: true }), original);
      ftruncateSync(file, 0);
      fsyncSync(file);
      const opened = fstatSync(file, { bigint: true });
      requireSameImage(lstatSync(path, { bigint: true, throwIfNoEntry: false }), opened);
      recover(path);
    } finally {
      closeSync(file);
    }
  } catch (error) {
    throw Error('IMAGE_CLEANUP_FAILED', { cause: error });
  }
}

function reopenImage(path, original) {
  try {
    requireSameImage(lstatSync(path, { bigint: true, throwIfNoEntry: false }), original);
    const flags = constants.O_RDWR | (constants.O_NOFOLLOW ?? 0) | (constants.O_NONBLOCK ?? 0);
    return openSync(path, flags);
  } catch (error) {
    throw Error('IMAGE_CLEANUP_FAILED', { cause: error });
  }
}

export function writePrivateImage(destination, data) {
  const { temporary, file } = openTemporary(dirname(destination));
  let path = temporary;
  let original;
  try {
    writeSynced(file, data);
    renameSync(temporary, destination);
    path = destination;
    original = fstatSync(file, { bigint: true });
  } catch (error) {
    recoverImage(file, path);
    throw error;
  }
  try {
    closeSync(file);
  } catch (error) {
    // 关闭出错也可能已释放句柄。按记录核验文件后重新打开，不能重用原句柄号码。
    recoverImage(reopenImage(path, original), path, original);
    throw error;
  }
}
