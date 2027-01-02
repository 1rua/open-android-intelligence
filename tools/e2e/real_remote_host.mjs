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

import { AcceptanceCleanup } from './acceptance_cleanup.mjs'
import { codexLogRow, prepareCodexHome, seedCodex } from './real_codex_host.mjs'

// 操作员取消与正常输入 q 分开。首次信号决定退出码，后续清理失败只补诊断。
const cancellation = new AbortController()
const { signal } = cancellation
const interrupted = once(signal, 'abort')
for (const [event, code] of [['SIGINT', 130], ['SIGTERM', 143]]) {
  process.on(event, () => {
    if (signal.aborted) return
    process.exitCode = code
    cancellation.abort()
  })
}

// 等待中的外部调用可能尚未返回。取消后由清理栈回收已登记资源，禁止再派发下一步。
async function interruptible(action) {
  signal.throwIfAborted()
  const result = await Promise.race([action(), interrupted])
  signal.throwIfAborted()
  return result
}

const repo = fileURLToPath(new URL('../../', import.meta.url))
const plugin = process.env.OAI_E2E_HOST_PLUGIN
const manifest = process.env.OAI_E2E_DSH_MANIFEST
if (!plugin || !manifest) throw new Error('需指定官方 Host 插件入口和 DSH 清单')
const codexCommands = process.argv[2] === '--codex-commands'
const root = await mkdtemp(join(tmpdir(), 'oai-host-'))
await using cleanup = new AcceptanceCleanup()
if (codexCommands) await prepareCodexHome(root, cleanup)
const { HostPluginRuntime, IdentityStore, resolveConfig } = await import(pathToFileURL(resolve(plugin)))
const version = JSON.parse(await readFile(resolve(manifest), 'utf8')).version
process.env.DSH_REMOTE_HARNESS_VERSION = version
const name = 'OAI' + root.slice(-6)
const events = join(root, 'events.jsonl')
await writeFile(events, '', { mode: 0o600 })

function legacyLogRow(event, { method, code, stopReason } = {}) {
  if (event === 'ACP prompt finished' || code || method) return { method, code, stop: stopReason }
}

function logger(host) {
  // 仅保留操作名、时间和结果。不要将事件载荷、凭据或会话文本写入验收日志。
  const select = codexCommands ? codexLogRow : legacyLogRow
  const log = (event, data) => {
    const row = select(event, data)
    if (!row) return
    // 测试驱动在下一步按字节位置核对请求，回调返回时必须已经能读到完整记录。
    appendFileSync(events, JSON.stringify({ at: Date.now(), host, ...row }) + '\n', { mode: 0o600 })
  }
  return { debug: log, info: log, warn: log, error: log }
}

async function hostReady(host) {
  const helperReady = codexCommands ? () => host.codexStatus().available : () => host.acpStatus().state === 'ready'
  const deadline = Date.now() + 60_000
  while (!host.hostStatus().online || !helperReady()) {
    if (codexCommands && host.codexStatus().state === 'unavailable') {
      throw new Error('原生 Codex 应用服务器不可用')
    }
    if (Date.now() >= deadline) {
      throw new Error(host.hostStatus().online ? '等待电脑上的验收助手就绪超时' : '等待验收电脑上线超时')
    }
    await interruptible(() => wait(400))
  }
}

async function boot({ origin, account, password }, deviceName, agents) {
  const cwd = join(root, deviceName)
  await mkdir(cwd, { mode: 0o700 })
  const ids = ['pi', 'opencode', 'antigravity', 'hermes', 'codex', 'cursor', 'claude', 'kimi']
  const backends = ids.map(id => ({ id, enabled: agents.includes(id), cwd }))
  const config = resolveConfig({
    serverUrl: origin, deviceName, acp: { enabled: true, backends }, forceRelay: true,
    ...(codexCommands ? { codex: { enabled: true } } : {}),
    terminal: { enabled: false }, modelShare: { enabled: false },
  })
  const directory = await mkdtemp(join(root, 'identity-'))
  signal.throwIfAborted()
  const host = new HostPluginRuntime(config, new IdentityStore({ directory, role: 'host' }), logger(deviceName))
  running.push(host)
  try {
    await interruptible(() => host.start())
    await interruptible(() => host.authorizeHostWithAccount(account, password))
  } catch (failure) {
    if (!codexCommands || failure === signal.reason) throw failure
    throw new Error('无法启动原生 Codex Host 或授权独立测试账号')
  }
  await hostReady(host)
  if (codexCommands) return seedCodex(host, cwd, deviceName, interruptible)
  for (const backend of host.acpStatus().availableBackends) {
    await interruptible(() => host.acpCall({ method: 'dsh/workspaceCreate', params: { backend, path: cwd, title: deviceName } }))
  }
  console.log(deviceName, '可用助手', host.acpStatus().availableBackends)
}

const server = spawn(process.execPath, ['--experimental-vm-modules', 'tools/remote-server/fixed-server.mjs'], {
  cwd: repo, stdio: ['pipe', 'pipe', 'inherit'],
})
const stopped = once(server, 'close')
cleanup.defer('验收服务未正常退出', stopServer)
const lines = createInterface({ input: server.stdout })
const input = createInterface({ input: process.stdin })
cleanup.defer('验收输入未正常关闭', () => input.close())
// 两台验收电脑独立关闭。等两边都结束后再退出共用服务。
const running = []
cleanup.defer('验收电脑未正常关闭', async () => {
  const results = await Promise.allSettled(running.map(async host => host.close()))
  const failure = results.find(result => result.status === 'rejected')
  if (failure) throw failure.reason
})
const finished = once(input, 'close')
input.on('line', key => { if (key === 'q') input.close() })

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
  const [line] = await interruptible(() => Promise.race([
    once(lines, 'line', { signal: AbortSignal.timeout(30000) }),
    stopped.then(() => { throw new Error('验收服务在准备就绪前退出') }),
  ]))
  const { origin, account, password } = JSON.parse(line)
  const credentials = { origin, account, password }
  let codexSeed = {}
  if (codexCommands) {
    codexSeed = await boot(credentials, name, ['codex'])
  } else {
    await boot(credentials, name, ['pi', 'opencode', 'antigravity', 'hermes'])
    await boot(credentials, name + 'B', ['pi'])
  }
  const output = join(root, 'factory.json')
  signal.throwIfAborted()
  await writeFile(output, JSON.stringify({ ...credentials, ...codexSeed, host: name, events }), { mode: 0o600 })
  signal.throwIfAborted()
  console.log('OAI_E2E_REAL_CONFIG=' + output)
  console.log('输入 q 停止验收服务')
  await Promise.race([finished, interrupted, stopped.then(() => { throw new Error('验收服务意外退出') })])
} catch (failure) {
  if (!signal.aborted || failure !== signal.reason) throw failure
}
