import { randomUUID } from 'node:crypto';
import { closeSync, fsyncSync, mkdtempSync, openSync, renameSync, writeFileSync } from 'node:fs';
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

export function stagePrivateFile(directory, data, commit) {
  const temporary = join(directory, '.' + randomUUID() + '.pending');
  const file = openSync(temporary, 'wx', 0o600);
  try {
    try {
      writeFileSync(file, data);
      fsyncSync(file);
    } finally {
      closeSync(file);
    }
    commit(temporary);
  } catch (error) {
    recover(temporary);
    throw error;
  }
}
