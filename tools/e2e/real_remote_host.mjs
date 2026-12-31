// 本机专用验收环境。只接入用户显式选择的官方 Host 插件，服务端沿用仓库固定版本。
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { appendFile, mkdir, mkdtemp, readFile, writeFile } from 'node:fs/promises'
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
    void appendFile(events, JSON.stringify(row) + '\n', { mode: 0o600 })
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
process.once('SIGTERM', () => input.close())
process.once('SIGINT', () => input.close())
try {
  const [line] = await once(lines, 'line', { signal: AbortSignal.timeout(30000) })
  const { origin, account, password } = JSON.parse(line)
  const credentials = { origin, account, password }
  await boot(credentials, name, ['pi', 'opencode', 'antigravity', 'hermes'])
  await boot(credentials, name + 'B', ['pi'])
  const output = join(root, 'factory.json')
  await writeFile(output, JSON.stringify({ ...credentials, host: name, events }), { mode: 0o600 })
  console.log('OAI_E2E_REAL_CONFIG=' + output)
  console.log('输入 q 停止验收服务')
  for await (const key of input) {
    if (key === 'q') break
  }
} finally {
  input.close()
  await Promise.allSettled(running.map(host => host.close()))
  server.stdin.end()
}
