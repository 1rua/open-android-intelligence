import { randomUUID } from 'node:crypto';
import { mkdir, writeFile, rename, chmod } from 'node:fs/promises';
import { dirname, isAbsolute, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { PhoneMcpBridge, registerPhoneMcpRoute } from './src/bridge.mjs';
import { installPhoneToolConnectionGuard, invalidatePhoneToolAuthority } from './src/phone-tool-connection.mjs';
import { createRuntimeAuthority } from './src/runtime-authority.mjs';

export { createRuntimeAuthority };
export const name = 'oai-android-mcp';
export const inject = ['dsHarnessRemoteClient', 'connection', 'webServer'];

/** Cordis 安装入口；所有服务均由现有 DSH 注入，插件不创建监听器或读取 Remote 密钥。 */
export async function apply(ctx, config) {
  if (!config || typeof config.privateConfigPath !== 'string' || !config.privateConfigPath) throw new Error('PRIVATE_MCP_CONFIG_PATH_REQUIRED');
  if (!isAbsolute(config.privateConfigPath)) throw new Error('PRIVATE_MCP_CONFIG_PATH_ABSOLUTE_REQUIRED');
  const webServer = ctx.get('webServer');
  const connection = ctx.get('connection');
  if (!webServer || !connection) throw new Error('DSH_WEB_SERVICES_REQUIRED');
  if (!Number.isInteger(webServer.port) || webServer.port < 1 || webServer.port > 65535) throw new Error('DSH_WEB_SERVER_PORT_UNAVAILABLE');
  // Cordis effect 返回可等待的释放函数，显式等待初始化才会报告真实启用状态。
  await ctx.effect(async () => {
    let registration;
    let releasePhoneToolGuard;
    let guardedRuntime;
    const authority = createRuntimeAuthority(() => {
      if (guardedRuntime) invalidatePhoneToolAuthority(guardedRuntime);
      void registration?.revoke().catch(() => console.warn('[oai-android-mcp] BRIDGE_ROUTE_DISPOSE_FAILED：旧授权已吊销，移除本机路由失败。'));
    });
    const bridge = new PhoneMcpBridge(() => ctx.get('dsHarnessRemoteClient'), authority);
    try {
      await bridge.bind();
      guardedRuntime = ctx.get('dsHarnessRemoteClient');
      releasePhoneToolGuard = installPhoneToolConnectionGuard(guardedRuntime);
      registration = registerPhoneMcpRoute({ webServer, connection, bridge });
      const directory = dirname(config.privateConfigPath);
      await mkdir(directory, { recursive: true, mode: 0o700 });
      await chmod(directory, 0o700);
      const temporary = join(directory, `.oai-mcp-${process.pid}-${randomUUID()}.tmp`);
      const bridgeScript = fileURLToPath(new URL('./src/stdio.mjs', import.meta.url));
      await writeFile(temporary, JSON.stringify({ mcpServers: { 'oai-android': { command: process.execPath,
        args: [bridgeScript], env: {
          OAI_ANDROID_BRIDGE_URL: registration.origin, OAI_ANDROID_BRIDGE_BEARER: registration.bearer,
        } } } }, null, 2), { mode: 0o600, flag: 'wx' });
      await chmod(temporary, 0o600);
      // 发布前后复核同一登录代次。注销回调也会同步关闭路由，使任何迟到文件中的凭据失效。
      await bridge.bind();
      await rename(temporary, config.privateConfigPath);
      await bridge.bind();
    } catch (error) {
      releasePhoneToolGuard?.();
      authority.dispose();
      if (registration) await registration.close();
      throw error;
    }
    return async () => {
      releasePhoneToolGuard();
      authority.dispose();
      await registration.close();
    };
  });
}
