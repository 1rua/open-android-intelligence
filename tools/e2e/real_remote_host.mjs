// 本机专用验收环境。只接入用户显式选择的官方 Host 插件，服务端沿用仓库固定版本。
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { appendFileSync } from 'node:fs'
import { mkdir, mkdtemp, readFile, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { createInterface } from 'node:readline'
import { setTimeout as wait } from 'node:timers/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'

const repo = fileURLToPath(new URL('../../', import.meta.url))
const plugin = process.env.OAI_E2E_HOST_PLUGIN
const manifest = process.env.OAI_E2E_DSH_MANIFEST
if (!plugin || !manifest) throw new Error('需指定官方 Host 插件入口和 DSH 清单')
const { HostPluginRuntime, IdentityStore, resolveConfig } = await import(pathToFileURL(resolve(plugin)))
const version = JSON.parse(await readFile(resolve(manifest), 'utf8')).version
process.env.DSH_REMOTE_HARNESS_VERSION = version
const root = await mkdtemp(join(tmpdir(), 'oai-host-'))
const name = 'OAI' + root.slice(-6)
const events = join(root, 'events.jsonl')
const running = []

function logger(host) {
  // 仅保留操作名、时间和结果。不要将事件载荷、凭据或会话文本写入验收日志。
  const log = (event, data) => {
    const end = event === 'ACP prompt finished'
    if (!end && !data?.code && !data?.method) return
    const row = { at: Date.now(), host, method: data?.method, code: data?.code, stop: data?.stopReason }
    // 测试驱动在下一步按字节位置核对请求，回调返回时必须已经能读到完整记录。
    appendFileSync(events, JSON.stringify(row) + '\n', { mode: 0o600 })
  }
  return { debug: log, info: log, warn: log, error: log }
}

async function boot({ origin, account, password }, deviceName, agents) {
  const cwd = join(root, deviceName)
  await mkdir(cwd, { mode: 0o700 })
  const ids = ['pi', 'opencode', 'antigravity', 'hermes', 'codex', 'cursor', 'claude', 'kimi']
  const backends = ids.map(id => ({ id, enabled: agents.includes(id), cwd }))
  const config = resolveConfig({
    serverUrl: origin, deviceName, acp: { enabled: true, backends }, forceRelay: true,
    terminal: { enabled: false }, modelShare: { enabled: false },
  })
  const directory = await mkdtemp(join(root, 'identity-'))
  const host = new HostPluginRuntime(config, new IdentityStore({ directory, role: 'host' }), logger(deviceName))
  running.push(host)
  await host.start()
  await host.authorizeHostWithAccount(account, password)
  const deadline = Date.now() + 60_000
  while (!host.hostStatus().online || host.acpStatus().state !== 'ready') {
    if (Date.now() >= deadline) throw new Error('等待验收电脑上线超时')
    await wait(400)
  }
  for (const backend of host.acpStatus().availableBackends) {
    await host.acpCall({ method: 'dsh/workspaceCreate', params: { backend, path: cwd, title: deviceName } })
  }
  console.log(deviceName, '可用助手', host.acpStatus().availableBackends)
}

const server = spawn(process.execPath, ['--experimental-vm-modules', 'tools/remote-server/fixed-server.mjs'], {
  cwd: repo, stdio: ['pipe', 'pipe', 'inherit'],
})
const lines = createInterface({ input: server.stdout })
const input = createInterface({ input: process.stdin })
const stopped = once(server, 'close')
const finished = once(input, 'close')
input.on('line', key => { if (key === 'q') input.close() })
process.once('SIGTERM', () => input.close())
process.once('SIGINT', () => input.close())

async function stopServer() {
  server.stdin.end()
  // 先让服务自行保存并退出。超时只终止本次启动的子进程，并明确报告异常退出。
  const timeout = setTimeout(() => server.kill('SIGTERM'), 10_000)
  const force = setTimeout(() => server.kill('SIGKILL'), 15_000)
  try {
    const [code] = await stopped
    if (code !== 0) throw new Error('验收服务未正常退出')
  } finally {
    clearTimeout(timeout)
    clearTimeout(force)
  }
}

try {
  const [line] = await Promise.race([
    once(lines, 'line', { signal: AbortSignal.timeout(30000) }),
    stopped.then(() => { throw new Error('验收服务在准备就绪前退出') }),
  ])
  const { origin, account, password } = JSON.parse(line)
  const credentials = { origin, account, password }
  await boot(credentials, name, ['pi', 'opencode', 'antigravity', 'hermes'])
  await boot(credentials, name + 'B', ['pi'])
  const output = join(root, 'factory.json')
  await writeFile(output, JSON.stringify({ ...credentials, host: name, events }), { mode: 0o600 })
  console.log('OAI_E2E_REAL_CONFIG=' + output)
  console.log('输入 q 停止验收服务')
  await Promise.race([finished, stopped.then(() => { throw new Error('验收服务意外退出') })])
} finally {
  input.close()
  const results = await Promise.allSettled(running.map(async host => host.close()))
  await stopServer()
  if (results.some(result => result.status === 'rejected')) throw new Error('验收电脑未正常关闭')
}
