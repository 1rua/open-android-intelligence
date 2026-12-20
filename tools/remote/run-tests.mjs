import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

// 固定上游的 TypeScript 转换需要 Node 24。兼容的本机环境可直接运行，其他版本只尝试已安装的工具链。
function runtime() {
  const [major, minor] = process.versions.node.split('.').map(Number);
  if (major === 24 && minor >= 18) return [process.execPath];
  if (process.platform === 'linux' && process.arch === 'x64') {
    return ['bash', fileURLToPath(new URL('../run-node24', import.meta.url)), '--installed', 'node'];
  }
  throw Error('请切换到 Node 24.18.0 或更高的 24.x 版本后重新执行 npm run test:remote');
}

try {
  const [executable, ...prefix] = runtime();
  const result = spawnSync(executable, [...prefix, ...process.argv.slice(2)], { stdio: 'inherit' });
  if (result.error) throw result.error;
  process.exitCode = result.status ?? 1;
} catch (error) {
  console.error('无法启动 Remote 测试', error.message);
  process.exitCode = 1;
}
