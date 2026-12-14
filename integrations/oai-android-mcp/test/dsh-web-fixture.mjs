import assert from 'node:assert/strict';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

function installed(name) {
  const path = join(process.env.OAI_DSH_FIXTURES_NODE_MODULES, '@deepseek-ai', name, 'lib/index.js');
  return import(pathToFileURL(path));
}

// 仅替换凭据存储，签发、验证和路由准入均交给隔离上下文里的真实 DSH 组件。
function memoryCredentials() {
  const records = new Map();
  return {
    async readRecord(key) { return records.get(key); },
    async modifyRecord(key, mutate) {
      const next = await mutate(records.get(key));
      if (next !== undefined) records.set(key, next);
      return records.get(key);
    },
  };
}

async function login(ctx, connection, webServer) {
  const origin = webServer.getOrigin();
  const entries = [];
  // 旧版由 Connection 自行签发入口，新版由独立的 Token 插件提供。
  if (typeof connection.authenticatedUrl === 'function') {
    entries.push({ url: connection.authenticatedUrl(origin) });
  } else {
    await ctx.plugin(await installed('dsh-host-authentication-token'), {});
    ctx.emit(webServer, 'webserver/entry-url', origin, entries);
  }
  assert.equal(entries.length, 1);
  const url = new URL(entries[0].url);
  assert.equal(url.origin, origin);
  url.pathname = '/connect';
  const response = await fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(5000) });
  assert.equal(response.status, 302);
  const cookie = response.headers.get('set-cookie')?.split(';', 1)[0];
  assert.ok(cookie);
  return cookie;
}

export async function startDshWeb(t) {
  const { Context } = await installed('cordis');
  const { WebServer } = await installed('dsh-host-webserver');
  const ctx = new Context();
  t.after(() => ctx.fiber.dispose());
  await ctx.provide('credentials', memoryCredentials());
  await ctx.plugin(WebServer, { host: '127.0.0.1', port: 0, compression: 'none' });
  await ctx.plugin(await installed('dsh-client-connection'));
  const connection = ctx.get('connection');
  const webServer = ctx.get('webServer');
  const cookie = await login(ctx, connection, webServer);
  return { ctx, connection, webServer, cookie };
}
