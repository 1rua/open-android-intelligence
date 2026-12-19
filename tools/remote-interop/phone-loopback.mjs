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

async function start(op, args = {}) {
  if (active || !['phone.status', 'ui.capture_som', 'request.status', 'request.cancel'].includes(op)) throw Error('INVALID_START');
  const ready = Promise.withResolvers();
  const result = runPhone({ op, args, timeoutMs: 15_000 }, {
    directory: join(temp, 'binding'), temp, port: 0, onReady: ready.resolve,
  });
  const port = await Promise.race([ready.promise, result]);
  if (typeof port !== 'number') throw Error('START_FAILED');
  active = { port, host: new LoopbackHost(() => [port]), result };
  return { ready: true, source: 'fixture' };
}

async function dispatch(request) {
  if (request.op === 'start') return start(request.action, request.args);
  if (!active) throw Error('NOT_STARTED');
  if (request.op === 'finish') {
    const result = await active.result;
    active.host.closeAll();
    active = undefined;
    return result;
  }
  if (request.op === 'http.open') {
    if (request.port !== 41783 || request.method !== 'POST') throw Error('INVALID_REQUEST');
    return active.host.call({ ...request, port: active.port });
  }
  if (!['http.read', 'close'].includes(request.op)) throw Error('INVALID_REQUEST');
  return active.host.call(request);
}

const input = createInterface({ input: process.stdin, crlfDelay: Infinity });
try {
  for await (const line of input) {
    const output = await dispatch(JSON.parse(line));
    process.stdout.write(JSON.stringify(output) + '\n');
  }
} finally {
  active?.host.closeAll();
  if (active) process.emit('SIGTERM');
}
