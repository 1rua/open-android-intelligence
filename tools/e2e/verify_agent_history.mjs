// 以第二个真实 Host 从原生会话库只读回查同一编号，不借用手机缓存内容。
import { lstat, mkdir, mkdtemp, readFile, rename, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { basename, join, resolve } from 'node:path'
import { setTimeout as wait } from 'node:timers/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'

const names = ['pi', 'opencode', 'antigravity', 'hermes', 'codex', 'cursor', 'claude', 'kimi']
const [backend, folder] = process.argv.slice(2)
let stage = '检查验收配置'

// 只有脚本自己生成的诊断可以直接输出，外部异常可能含凭据和会话正文。
class CheckFailure extends Error {}

// 回收失败同样使验收失败，但不能覆盖正在传播的原始错误或输出外部异常正文。
async function finishCheck(cleanup, message) {
  try {
    await cleanup()
  } catch {
    console.error(message)
    process.exitCode = 1
  }
}

async function isPrivateDirectory(path) {
  const info = await lstat(path)
  return info.isDirectory() && info.uid === process.getuid() && (info.mode & 0o777) === 0o700
}

async function privateArchiveDirectory() {
  // 部分共享挂载忽略目录权限。必须在写入 Host 身份前确认回收区仅当前用户可访问。
  const local = fileURLToPath(new URL('../../.worktrees/trash', import.meta.url))
  const unavailable = new Set(['EACCES', 'EPERM', 'EROFS', 'ENOENT', 'ENOTDIR', 'EEXIST', 'ELOOP', 'ENOSPC', 'EDQUOT'])
  for (const trash of [local, join(tmpdir(), 'open-android-intelligence-trash')]) {
    try {
      await mkdir(trash, { recursive: true, mode: 0o700 })
      if (!await isPrivateDirectory(trash)) continue
      const directory = await mkdtemp(join(trash, 'oai-archive-'))
      if (await isPrivateDirectory(directory)) return { directory, trash }
    } catch (failure) {
      // 目录因路径、权限或存储空间不可用时，尝试下一个受保护的回收位置。
      if (!unavailable.has(failure?.code)) throw failure
    }
  }
  throw new CheckFailure('找不到仅当前用户可读写的验收回收目录')
}

async function readScenario() {
  if (!names.includes(backend) || !folder) throw new CheckFailure('请提供助手标识和本轮报告目录')
  const { steps } = JSON.parse(await readFile(join(folder, 'report.json'), 'utf8'))
  const open = steps.filter(step => step.name === '从历史列表重新打开本轮会话')
  const sessions = new Set(open.map(step => step.target_desc?.match(/:remote_([\w-]+)'\)/)?.[1]))
  if (sessions.size !== 1 || sessions.has(undefined)) throw new CheckFailure('测试未能打开同一份历史')
  const sessionId = Buffer.from([...sessions][0], 'base64url').toString()
  const tests = steps.flatMap(step => step.name.match(/Reply only OK\d+\. No tools\./g) ?? [])
  if (!tests.length || new Set(tests).size !== tests.length) throw new CheckFailure('缺少可独立核对的测试消息')
  return { sessionId, tests }
}

function countTurns(events, tests) {
  if (!Array.isArray(events)) throw new CheckFailure('电脑没有返回历史事件列表')
  const messages = events.map(frame => frame?.event?.data).map(data => data?.message ?? data)
  // 只核对可见问答，纯工具、思考和空帧不占用一个回答的位置。
  const turns = messages.filter(m => ['user', 'assistant'].includes(m?.role) && Array.isArray(m.content))
    .map(m => ({
      role: m.role,
      text: m.content.filter(item => item?.type === 'text' && typeof item.text === 'string')
        .map(item => item.text).join('').trim(),
    })).filter(row => row.text)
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
  const passed = matches.every(m => m.users === 1 && m.replies === 1 && m.inOrder) && turns.length === 2 * tests.length
  return { backend, expected: tests.length, observed: turns.length, matches, passed }
}

async function readHistory(plugin, directory, sessionId) {
  const { HostPluginRuntime, IdentityStore, resolveConfig } = await import(pathToFileURL(resolve(plugin)))
  const backends = names.map(id => ({ id, enabled: id === backend, cwd: directory }))
  const settings = resolveConfig({
    deviceName: 'archive-check', acp: { enabled: true, backends },
    terminal: { enabled: false }, modelShare: { enabled: false },
  })
  const ignore = () => {}
  const host = new HostPluginRuntime(settings, new IdentityStore({ directory, role: 'host' }),
    { info: ignore, warn: ignore, error: ignore, debug: ignore })
  try {
    await host.start()
    const deadline = Date.now() + 45_000
    while (host.acpStatus().state !== 'ready') {
      if (Date.now() > deadline) throw new CheckFailure('真实 Host 未能就绪')
      await wait(400)
    }
    stage = '读取原生历史'
    const history = await host.acpCall({ method: 'dsh/sessionHistory', params: { backend, sessionId } })
    return history?.events
  } finally {
    await finishCheck(() => host.close(), '关闭验收电脑失败')
  }
}

async function verify() {
  const plugin = process.env.OAI_E2E_HOST_PLUGIN
  if (!plugin) throw new CheckFailure('需指定已安装的官方 Host 插件入口')
  stage = '读取测试报告'
  const { sessionId, tests } = await readScenario()
  stage = '启动只读验收电脑'
  const { directory, trash } = await privateArchiveDirectory()
  try {
    const events = await readHistory(plugin, directory, sessionId)
    stage = '核对并保存问答顺序'
    const result = countTurns(events, tests)
    await writeFile(join(folder, 'archive.json'), JSON.stringify(result, null, 2))
    console.log(backend, '真实记录数', result.observed, '预期轮数', result.expected, '是否逐条一致', result.passed)
    if (!result.passed) process.exitCode = 1
  } finally {
    // 保留隔离的临时身份供人工复核，退出后不再作为活动工作区。
    await finishCheck(() => rename(directory, join(trash, 'closed-' + basename(directory))), '移交验收身份目录失败')
  }
}

try {
  await verify()
} catch (failure) {
  const reason = failure instanceof CheckFailure ? failure.message : '外部操作未完成'
  console.error('只读复核失败', stage, reason)
  process.exitCode = 1
}
