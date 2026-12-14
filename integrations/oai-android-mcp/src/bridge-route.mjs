import { randomBytes, timingSafeEqual } from 'node:crypto';
import { z } from 'zod';
import { inputs } from './bridge-protocol.mjs';

export const BRIDGE_PREFIX = '/oai-android-mcp/v1';
const MAX_BODY_BYTES = 2 * 1024 * 1024;
const diagnosticOperations = new Set(['status', 'list_devices', 'capabilities', 'request_status', 'request_result', 'read_artifact']);
const loopbackAddresses = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1']);
const loopbackHosts = new Set(['127.0.0.1', '::1', '[::1]']);
const LOOPBACK_HTTP_ORIGIN_PATTERN = /^http:\/\/(127\.0\.0\.1|\[::1\])(?::([1-9]\d{0,4}))?\/?$/u;

/** 解析并严格校验本机回环 HTTP origin；http 默认端口 80 在 WHATWG URL 中规范化为空串。 */
export function parseLoopbackHttpOrigin(origin) {
  if (typeof origin !== 'string') return undefined;
  const match = LOOPBACK_HTTP_ORIGIN_PATTERN.exec(origin);
  if (!match || match[0] !== origin) return undefined;
  const [, urlHost, explicitPort] = match;
  const parsed = URL.parse(origin);
  if (!isBareHttpOrigin(parsed, urlHost)) return undefined;
  const port = parsed.port === '' ? 80 : Number(parsed.port);
  if (!isValidPort(port)) return undefined;
  if (explicitPort !== undefined && Number(explicitPort) !== port) return undefined;
  return {
    url: parsed,
    host: urlHost === '[::1]' ? '::1' : urlHost,
    urlHost,
    port,
  };
}

function isBareHttpOrigin(url, host) {
  return url !== null && url.protocol === 'http:' && url.hostname === host && url.pathname === '/'
    && !url.username && !url.password && !url.search && !url.hash;
}

function isValidPort(port) {
  return Number.isInteger(port) && port >= 1 && port <= 65535;
}

function headerValue(req, name) {
  const value = req.headers[name];
  return typeof value === 'string' ? value : Array.isArray(value) ? value[0] : undefined;
}

function writeJson(res, status, payload) {
  res.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
  res.end(JSON.stringify(payload));
}

function failureCode(error) {
  if (error instanceof z.ZodError) return 'BRIDGE_INPUT_INVALID';
  if (error instanceof Error) {
    const code = error.code ?? error.message;
    if (typeof code === 'string' && /^[A-Z0-9_]+$/u.test(code)) return code;
  }
  return 'BRIDGE_CALL_FAILED';
}

function bridgeFailure(res, status, error) {
  const code = failureCode(error);
  // 向调用方反馈固定文案和受控错误码。
  writeJson(res, status, { ok: false, error: { code, message: '手机工具调用失败，请核对授权与原请求状态。', ...(typeof error?.taskSessionId === 'string' ? { taskSessionId: error.taskSessionId } : {}) } });
}

function validateRouteOrigin(webServer, bearer) {
  validateWebServer(webServer);
  if (!validBearer(bearer)) throw new Error('BRIDGE_BEARER_INVALID');
  const origin = webServer.getOrigin();
  const parsed = parseLoopbackHttpOrigin(origin);
  const host = webServer.host === '[::1]' ? '::1' : webServer.host;
  if (!parsed || parsed.url.protocol !== webServer.protocol || parsed.host !== host || parsed.port !== webServer.port) {
    throw new Error('DSH_WEB_SERVER_ORIGIN_INVALID');
  }
  const urlHost = parsed.urlHost.toLowerCase();
  const allowedHosts = parsed.port === 80 ? new Set([urlHost, `${urlHost}:80`]) : new Set([`${urlHost}:${parsed.port}`]);
  return { origin, allowedHosts };
}

function validateWebServer(server) {
  if (typeof server.register !== 'function' || typeof server.getOrigin !== 'function') throw new Error('DSH_WEB_SERVER_REQUIRED');
  if (!isValidPort(server.port) || !loopbackHosts.has(server.host)) throw new Error('DSH_WEB_SERVER_LOOPBACK_REQUIRED');
}

function validBearer(bearer) {
  return typeof bearer === 'string' && /^[A-Za-z0-9._~-]{16,256}$/u.test(bearer);
}

function matchesBearer(req, token) {
  const supplied = headerValue(req, 'authorization');
  if (supplied === undefined || !/^Bearer [A-Za-z0-9._~-]+$/u.test(supplied)) return false;
  const actual = Buffer.from(supplied.slice(7), 'utf8');
  return actual.length === token.length && timingSafeEqual(actual, token);
}

function routeRejection(req, allowedHosts, token, state) {
  // 鉴权仅接受本机 Stdio 发出的带令牌请求。
  if (!loopbackAddresses.has(req.socket?.remoteAddress)) return [403, 'BRIDGE_LOOPBACK_REQUIRED'];
  const host = headerValue(req, 'host');
  if (host === undefined || !allowedHosts.has(host.toLowerCase())) return [403, 'BRIDGE_HOST_REJECTED'];
  if (headerValue(req, 'origin') !== undefined || headerValue(req, 'sec-fetch-site') !== undefined) {
    return [403, 'BRIDGE_WEB_ORIGIN_REJECTED'];
  }
  if (state.closed) return [410, 'BRIDGE_CLOSED'];
  if (state.revoked) return [409, 'BRIDGE_AUTHORITY_CHANGED'];
  return matchesBearer(req, token) ? undefined : [401, 'BRIDGE_AUTHORIZATION_REJECTED'];
}

function resolveOperation(req) {
  const prefix = `${BRIDGE_PREFIX}/`;
  if (req.method !== 'POST' || typeof req.url !== 'string' || !req.url.startsWith(prefix)) return undefined;
  const operation = req.url.slice(prefix.length);
  return Object.hasOwn(inputs, operation) ? operation : undefined;
}

function contentType(req) {
  return headerValue(req, 'content-type')?.split(';', 1)[0]?.trim().toLowerCase();
}

async function readJsonRequest(req, res, abort) {
  const parts = [];
  let size = 0;
  for await (const part of req) {
    const chunk = Buffer.from(part);
    size += chunk.length;
    if (size > MAX_BODY_BYTES) {
      bridgeFailure(res, 413, new Error('BRIDGE_MESSAGE_TOO_LARGE'));
      abort.abort();
      return { valid: false };
    }
    parts.push(chunk);
  }
  try {
    return { valid: true, value: JSON.parse(Buffer.concat(parts).toString('utf8')) };
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error;
    bridgeFailure(res, 400, new Error('BRIDGE_BODY_INVALID'));
    return { valid: false };
  }
}

const diagnosticStatus = new Map([
  ['BRIDGE_AUTHORIZATION_REJECTED', 401],
  ['BRIDGE_HOST_REJECTED', 403], ['BRIDGE_WEB_ORIGIN_REJECTED', 403], ['BRIDGE_LOOPBACK_REQUIRED', 403],
  ['BRIDGE_RUNTIME_UNAVAILABLE', 409], ['BRIDGE_AUTHORITY_UNAVAILABLE', 409], ['BRIDGE_AUTHORITY_CHANGED', 409],
  ['BRIDGE_CLOSED', 410],
]);

async function invokeOperation(req, res, bridge, operation, state) {
  const abort = new AbortController();
  req.on('close', () => { if (!req.complete) abort.abort(); });
  try {
    const input = await readJsonRequest(req, res, abort);
    if (!input.valid) return;
    const value = await bridge.call(operation, input.value, abort.signal);
    if (state.revoked) throw new Error('BRIDGE_AUTHORITY_CHANGED');
    if (state.closed) throw new Error('BRIDGE_CLOSED');
    writeJson(res, 200, { ok: true, value });
  } catch (error) {
    if (abort.signal.aborted && !res.headersSent) return;
    // 诊断保留原 HTTP 状态，工具调用保留结果信封。
    const status = diagnosticOperations.has(operation) ? diagnosticStatus.get(failureCode(error)) ?? 200 : 200;
    bridgeFailure(res, status, error);
  }
}

function routeHandler({ bridge, allowedHosts, token, state }) {
  return async (req, res) => {
    const rejected = routeRejection(req, allowedHosts, token, state);
    if (rejected) {
      const [status, code] = rejected;
      bridgeFailure(res, status, new Error(code));
      return;
    }
    const operation = resolveOperation(req);
    if (!operation) {
      bridgeFailure(res, 404, new Error('BRIDGE_ROUTE_NOT_FOUND'));
      return;
    }
    if (contentType(req) !== 'application/json') {
      bridgeFailure(res, 415, new Error('BRIDGE_CONTENT_TYPE_REQUIRED'));
      return;
    }
    await invokeOperation(req, res, bridge, operation, state);
  };
}

/** 将本机手机桥注册到 DSH 提供的 WebServer。 */
export function registerPhoneMcpRoute({ webServer, connection, bridge, bearer = randomBytes(32).toString('base64url') }) {
  // 新旧版 Connection 都缺少准入接口时，拒绝注册桥路由。
  if (typeof connection?.admit !== 'function' && typeof connection?.requestRejection !== 'function') {
    throw new Error('DSH_LOCAL_REQUEST_VALIDATOR_REQUIRED');
  }
  const { origin, allowedHosts } = validateRouteOrigin(webServer, bearer);
  const token = Buffer.from(bearer, 'utf8');
  const state = { closed: false, revoked: false };
  const dispose = webServer.register({
    // DSH 仍检查请求来源。仅此前缀由桥验证本机令牌，无需 DSH 登录 Cookie。
    kind: 'prefix', path: BRIDGE_PREFIX, auth: 'anonymous',
    handler: routeHandler({ bridge, allowedHosts, token, state }),
  });
  let disposed = false;
  async function shutdown(reason) {
    state[reason] = true;
    bridge.close();
    token.fill(0);
    if (disposed) return;
    disposed = true;
    await dispose();
  }
  return { bearer, origin, close: () => shutdown('closed'), revoke: () => shutdown('revoked') };
}
