// JVM 测试经标准输入调用固定上游原文。仅将专用端口换成本次测试的随机回环端口。
import { mkdtemp } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { runPhone } from '../../integrations/skills/oai-phone-control/scripts/phone.mjs';
import { upstreamModules } from './upstream-modules.mjs';

const modules = await upstreamModules();
const { LoopbackHost } = await modules.load('packages/plugin/src/loopback-host.ts');
const temp = await mkdtemp(join(tmpdir(), 'oai-jvm-loopback-'));
let active;

async function start({ action: op, args = {}, deviceId }) {
  if (active || !['devices', 'phone.status', 'ui.capture_som', 'request.status', 'request.cancel'].includes(op)) throw Error('INVALID_START');
  const ready = Promise.withResolvers();
  const result = runPhone({ op, args, deviceId, timeoutMs: op === 'devices' ? 5_000 : 15_000 }, {
    directory: join(temp, 'binding'), temp, port: 0, onReady: ready.resolve,
  });
  const port = await Promise.race([ready.promise, result]);
  if (typeof port !== 'number') throw Error('START_FAILED');
  active = { port, hosts: new Map(), result };
  return { ready: true, source: 'fixture' };
}

// 每条已认证连接各自持有原版回环代理，但同一条脚本命令只监听一个端口。
function hostFor(peer) {
  if (typeof peer !== 'string' || !peer) throw Error('INVALID_PEER');
  const { hosts, port } = active;
  if (!hosts.has(peer)) hosts.set(peer, new LoopbackHost(() => [port]));
  return hosts.get(peer);
}

function closeHosts() {
  for (const host of active.hosts.values()) host.closeAll();
}

async function dispatch(request) {
  if (request.op === 'start') return start(request);
  if (!active) throw Error('NOT_STARTED');
  if (request.op === 'finish') {
    const result = await active.result;
    closeHosts();
    active = undefined;
    return result;
  }
  const { peer, ...params } = request;
  const host = hostFor(peer);
  if (request.op === 'http.open') {
    if (request.port !== 41783 || request.method !== 'POST') throw Error('INVALID_REQUEST');
    return host.call({ ...params, port: active.port });
  }
  if (!['http.read', 'close'].includes(request.op)) throw Error('INVALID_REQUEST');
  return host.call(params);
}

const input = createInterface({ input: process.stdin, crlfDelay: Infinity });
try {
  for await (const line of input) {
    const output = await dispatch(JSON.parse(line));
    process.stdout.write(JSON.stringify(output) + '\n');
  }
} finally {
  if (active) {
    closeHosts();
    process.emit('SIGTERM');
  }
}
