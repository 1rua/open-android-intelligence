import { randomUUID } from 'node:crypto';
import { readFileSync, realpathSync } from 'node:fs';
import { createServer } from 'node:http';
import { homedir, tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { Exchange, isId, isObject, port } from './exchange.mjs';
import { configure, mergePorts } from './profile.mjs';

const actions = new Set([
  'phone.status', 'notifications.query', 'sms.query', 'sms.send', 'call_log.query',
  'ui.dump_tree', 'ui.capture_som', 'ui.tap', 'ui.long_press', 'ui.swipe',
  'ui.drag', 'ui.scroll', 'ui.input_text', 'ui.global_action', 'ui.launch_app',
  'request.status', 'request.cancel',
]);

function checkArgs(op, args, { deviceId, rebind }) {
  if (!actions.has(op) || !isObject(args)) throw Error('INVALID_OPERATION');
  if (deviceId !== undefined && !isId(deviceId)) throw Error('INVALID_DEVICE_ID');
  if (rebind && (op !== 'phone.status' || !deviceId)) throw Error('REBIND_NEEDS_TARGET');
  if (op === 'phone.status' && Object.keys(args).length) throw Error('INVALID_OPERATION');
  checkTarget(op, args);
}

function isRequestId(value) {
  return typeof value === 'string' && /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value);
}

function checkTarget(op, args) {
  if (op.startsWith('request.')) {
    if (!isRequestId(args.targetRequestId) || Object.keys(args).length !== 1) throw Error('INVALID_TARGET');
  } else if ('targetRequestId' in args) throw Error('UNEXPECTED_TARGET');
}

function parseCommand() {
  const { values, positionals } = parseArgs({
    allowPositionals: true,
    options: { apply: { type: 'boolean' }, device: { type: 'string' }, rebind: { type: 'boolean' }, timeout: { type: 'string' } },
  });
  const [op, stdin, ...extra] = positionals;
  if (extra.length || (stdin && stdin !== '-')) throw Error('USE_STDIN');
  const args = stdin === '-' ? JSON.parse(readFileSync(0, 'utf8')) : {};
  const timeoutMs = Number(values.timeout ?? 90) * 1000;
  if (!Number.isSafeInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 2147483647) throw Error('INVALID_TIMEOUT');
  return { op, args, timeoutMs, apply: values.apply, rebind: values.rebind, deviceId: values.device };
}

function accepts(request, localPort) {
  const { method, headers, url } = request;
  if (method !== 'POST' || !['/oai/claim', '/oai/result'].includes(url)) return false;
  if (headers.host !== `127.0.0.1:${localPort}` || headers.origin || headers['sec-fetch-site']) return false;
  return headers['content-type']?.split(';')[0].trim().toLowerCase() === 'application/json';
}

async function readBody(request) {
  let bytes = 0;
  const parts = [];
  for await (const part of request) {
    bytes += part.length;
    if (bytes > 144 * 1024) throw Error('BODY_TOO_LARGE');
    parts.push(part);
  }
  const input = JSON.parse(Buffer.concat(parts).toString('utf8'));
  if (!isObject(input)) throw Error('INVALID_BODY');
  return input;
}

function reply(response, status, body = {}) {
  response.writeHead(status, {
    'Content-Type': 'application/json', 'Cache-Control': 'no-store', Connection: 'close',
  });
  response.end(status === 204 ? undefined : JSON.stringify(body));
}

async function handle(request, response, exchange, done) {
  if (!accepts(request, request.socket.localPort)) return reply(response, 403);
  let input;
  try {
    input = await readBody(request);
  } catch (error) {
    return reply(response, error.message === 'BODY_TOO_LARGE' ? 413 : 400);
  }
  if (response.destroyed || Date.now() >= exchange.job.expiresAtMs) return reply(response, 408);
  const output = request.url === '/oai/claim' ? exchange.claim(input) : exchange.result(input);
  // 最后一片先写完确认，避免本机关闭连接打断 Remote 对回执的读取。
  if (output.receipt || output.error) response.once('finish', () => done(output));
  reply(response, output.status, output.body);
}

function serve(exchange, options) {
  return new Promise((resolve, reject) => {
    const server = createServer((request, response) => {
      handle(request, response, exchange, resolve).catch(reject);
    });
    const stop = () => reject(Error('INTERRUPTED'));
    const timer = setTimeout(() => reject(Error('PHONE_TIMEOUT')), options.timeoutMs);
    process.once('SIGTERM', stop);
    process.once('SIGINT', stop);
    server.on('error', reject);
    server.listen(options.port, '127.0.0.1', () => options.onReady?.(server.address().port));
    options.close = () => {
      clearTimeout(timer);
      process.off('SIGTERM', stop);
      process.off('SIGINT', stop);
      server.close();
      server.closeAllConnections();
    };
  });
}

export async function runPhone(command, runtime = {}) {
  const { op, args, timeoutMs } = command;
  if (op === 'configure') return configure(command.apply);
  if (command.apply) throw Error('INVALID_OPERATION');
  if (op === 'ports') return mergePorts(args);
  checkArgs(op, args, command);
  const options = {
    directory: join(homedir(), '.oai-phone-control'), temp: tmpdir(), port, ...runtime, ...command,
  };
  const job = { op, args, requestId: randomUUID(), expiresAtMs: Date.now() + timeoutMs };
  const exchange = new Exchange(job, options);
  try {
    const acknowledged = await serve(exchange, options);
    return exchange.complete(acknowledged);
  } catch (error) {
    const code = error.code === 'EADDRINUSE' ? 'PORT_BUSY' : error.message;
    return {
      requestId: job.requestId, deviceId: exchange.deviceId, targetRequestId: args.targetRequestId,
      state: exchange.claimed ? 'outcome_unknown' : 'not_dispatched', error: safeError(code),
    };
  } finally {
    options.close?.();
  }
}

// JSON 解析和文件系统异常可能携带内容片段，只公开固定错误码。
function safeError(message) {
  return /^[A-Z][A-Z_]+$/.test(message) ? message : 'INVALID_INPUT_OR_RESPONSE';
}

async function main() {
  try {
    const result = await runPhone(parseCommand());
    process.stdout.write(JSON.stringify(result) + '\n');
    if (result.state && result.state !== 'completed') process.exitCode = 2;
  } catch (error) {
    process.stdout.write(JSON.stringify({ state: 'not_dispatched', error: safeError(error.message) }) + '\n');
    process.exitCode = 1;
  }
}

if (process.argv[1] && process.argv[1] !== '-' && realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await main();
}
