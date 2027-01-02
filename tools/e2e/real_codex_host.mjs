// 用真实 Codex 应用服务器提供隔离会话和本地技能，模型端点始终留在回环。
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { mkdir, writeFile } from 'node:fs/promises'
import { createServer } from 'node:http'
import { join } from 'node:path'
import { setTimeout as wait } from 'node:timers/promises'
import { promisify } from 'node:util'

const testSkill = 'oai-e2e-command-check'
const methods = new Set(['dsh/skills', 'thread/start', 'thread/fork', 'turn/start', 'thread/compact/start', 'review/start'])
const otherMethods = new Set(['agent.acp.call', 'agent.acp.transfer.commit', 'codex.app.transfer.commit'])
const failedCalls = new Set(['Codex call failed', 'Codex transfer call failed'])
const rpcResults = new Map([['host rpc ok', 'ok'], ['host rpc failed', 'failed']])

export function codexLogRow(event, { method, subMethod } = {}) {
  // 只保留已知方法和结果。插件携带的参数、错误消息、名称和路径不落盘。
  if (failedCalls.has(event)) return methods.has(method) ? { method, result: 'failed' } : undefined
  const result = rpcResults.get(event)
  if (!result) return undefined
  if (otherMethods.has(method)) return { method, result }
  if (method !== 'codex.app.call') return undefined
  if (result === 'failed') return { method, result }
  return methods.has(subMethod) ? { method: subMethod, result } : undefined
}

function offlineModel() {
  return createServer((request, response) => {
    // 首发只为让会话进入历史列表。丢弃请求内容并固定返回一次终止响应。
    request.resume()
    response.writeHead(400, { 'content-type': 'application/json' })
    response.end(JSON.stringify({ error: { message: 'OAI E2E', type: 'invalid_request_error' } }))
  })
}

export async function prepareCodexHome(root, cleanup) {
  // 测试使用新建的 Codex、DSH 配置与身份，且无需登录外部模型。
  const codexHome = join(root, 'codex-home')
  process.env.CODEX_HOME = codexHome
  process.env.DSH_HOME = join(root, 'dsh-home')
  process.env.DSH_REMOTE_STORAGE_HOME = join(root, 'remote-storage')
  for (const directory of [codexHome, process.env.DSH_HOME, process.env.DSH_REMOTE_STORAGE_HOME]) {
    await mkdir(directory, { mode: 0o700 })
  }
  const model = offlineModel()
  model.listen(0, '127.0.0.1')
  await once(model, 'listening')
  // 等待监听器真正关闭，配置写入或后续插件加载失败也能执行回收。
  cleanup.defer('验收模型未正常关闭', promisify(model.close.bind(model)))
  await writeFile(join(codexHome, 'config.toml'), `model_provider = "oai-e2e"
[model_providers.oai-e2e]
name = "OAI E2E"
base_url = "http://127.0.0.1:${model.address().port}/v1"
wire_api = "responses"
request_max_retries = 0
stream_max_retries = 0
`, { mode: 0o600 })
}

async function seedCall(host, method, params) {
  try {
    return await host.codexCall({ method, params })
  } catch {
    throw new Error(`隔离的原生 Codex 调用 ${method} 失败`)
  }
}

async function waitForListedThread(call, cwd, threadId) {
  const deadline = Date.now() + 20_000
  let listed
  do {
    const { data } = await call('thread/list', { cwd, limit: 10 })
    listed = data.find(item => item.id === threadId)
    if (listed && listed.status?.type !== 'active') return
    await wait(400)
  } while (Date.now() < deadline)
  throw new Error(listed ? '隔离测试会话仍有未结束的轮次' : '隔离测试会话未出现在目录中')
}

export async function seedCodex(host, cwd, deviceName, interruptible) {
  const call = (method, params) => interruptible(() => seedCall(host, method, params))
  const folder = join(cwd, '.agents', 'skills', testSkill)
  await mkdir(folder, { recursive: true, mode: 0o700 })
  await writeFile(join(folder, 'SKILL.md'), `---
name: ${testSkill}
description: 验收命令菜单的只读测试技能
---

仅用于确认 Codex 能列出本目录的技能。
`, { mode: 0o600 })
  const { project } = await call('project/create', {
    name: deviceName, roots: [{ path: cwd }], idempotencyKey: randomUUID(),
  })
  if (!project?.id) throw new Error('原生 Codex 未确认验收项目')
  const { thread } = await call('thread/start', { cwd })
  if (!thread?.id) throw new Error('原生 Codex 未确认验收会话')
  // 用闭环首发让这条专用会话进入历史，等它结束后再运行手机场景。
  await call('turn/start', {
    threadId: thread.id, input: [{ type: 'text', text: 'OAI 菜单验收' }],
  })
  await call('thread/name/set', { threadId: thread.id, name: deviceName })
  const { names } = await call('dsh/skills', { threadId: thread.id })
  if (!names.includes(testSkill)) throw new Error('原生 Codex 未加载隔离测试技能')
  await waitForListedThread(call, cwd, thread.id)
  return { codex_thread: thread.id, codex_skill: testSkill }
}
