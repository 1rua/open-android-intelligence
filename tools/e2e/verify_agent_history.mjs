// 以第二个真实 Host 从原生会话库只读回查同一编号，不借用手机缓存内容。
import { mkdtemp, readFile, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { setTimeout as wait } from 'node:timers/promises'
import { pathToFileURL } from 'node:url'

const plugin = process.env.OAI_E2E_HOST_PLUGIN
if (!plugin) throw new Error('需指定已安装的官方 Host 插件入口')
const { HostPluginRuntime, IdentityStore, resolveConfig } = await import(pathToFileURL(resolve(plugin)))
const [backend, folder] = process.argv.slice(2)
const names = ['pi', 'opencode', 'antigravity', 'hermes', 'codex', 'cursor', 'claude', 'kimi']
if (!names.includes(backend) || !folder) throw new Error('请提供助手标识和本轮报告目录')
const report = JSON.parse(await readFile(join(folder, 'report.json'), 'utf8'))
const steps = report.steps
const open = steps.filter(step => step.name === '从历史列表重新打开本轮会话')
const sessions = new Set(open.map(step => step.target_desc.match(/:remote_([\w-]+)'\)/)?.[1]))
if (!sessions.size || sessions.size !== 1 || sessions.has(undefined)) throw new Error('测试未能打开同一份历史')
const sessionId = Buffer.from([...sessions][0], 'base64url').toString()
const tests = steps.flatMap(step => step.name.match(/Reply only OK\d+\. No tools\./g) ?? [])
if (!tests.length || new Set(tests).size !== tests.length) throw new Error('缺少可独立核对的测试消息')
const directory = await mkdtemp(join(tmpdir(), 'oai-archive-'))
const backends = names.map(id => ({ id, enabled: id === backend, cwd: directory }))
const settings = resolveConfig({
  deviceName: 'archive-check', acp: { enabled: true, backends },
  terminal: { enabled: false }, modelShare: { enabled: false },
})
const ignore = () => {}
const host = new HostPluginRuntime(settings, new IdentityStore({ directory, role: 'host' }),
  { info: ignore, warn: ignore, error: ignore, debug: ignore })

function countTurns(events) {
  const messages = events.map(frame => frame.event?.data).map(data => data?.message ?? data)
  const turns = messages.filter(m => ['user', 'assistant'].includes(m?.role)).map(m => ({
    role: m.role, text: m.content.filter(item => item.type === 'text').map(item => item.text).join('').trim(),
  }))
  const matches = tests.map((prompt, index) => {
    const answer = prompt.match(/OK\d+/)[0]
    const users = turns.filter(row => row.role === 'user' && row.text.endsWith(prompt)).length
    const replies = turns.filter(row => row.role === 'assistant' && row.text === answer).length
    const question = turns[index * 2]
    const reply = turns[index * 2 + 1]
    const inOrder = question?.role === 'user' && question.text.endsWith(prompt) &&
      reply?.role === 'assistant' && reply.text === answer
    return { users, replies, inOrder }
  })
  return { backend, expected: tests.length, observed: turns.length, matches }
}

try {
  await host.start()
  const deadline = Date.now() + 45_000
  while (host.acpStatus().state !== 'ready') {
    if (Date.now() > deadline) throw new Error('真实 Host 未能就绪')
    await wait(400)
  }
  const history = await host.acpCall({ method: 'dsh/sessionHistory', params: { backend, sessionId } })
  const result = countTurns(history.events)
  result.passed = result.matches.every(m => m.users === 1 && m.replies === 1 && m.inOrder) && result.observed === 2 * tests.length
  await writeFile(join(folder, 'archive.json'), JSON.stringify(result, null, 2))
  console.log(backend, '真实记录数', result.observed, '预期轮数', result.expected, '是否逐条一致', result.passed)
  if (!result.passed) process.exitCode = 1
} catch (failure) {
  console.error('只读复核未完成', failure.name, failure.code)
  process.exitCode = 1
} finally {
  await host.close()
}
