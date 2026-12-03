// 启动本地 E2E 仿真 Host，注册设备并管理控制连接与进程退出。
import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { loadRuntimeDependencies } from './sim_remote_crypto.mjs';
import { SimRemoteHarness } from './sim_remote_harness.mjs';
import { SimRemoteTunnel, createProtocolFrame } from './sim_remote_tunnel.mjs';

const scriptDir = dirname(fileURLToPath(import.meta.url));
const harnessVersion = '0.2.2-rc.1';
const argumentKeys = new Map([
  ['--origin', 'origin'],
  ['--account', 'account'],
  ['--password', 'password'],
  ['--host-name', 'hostName'],
  ['--reply-prefix', 'expectPrefix'],
]);

function readEnvironmentOptions() {
  return {
    origin: process.env.OAI_SIM_ORIGIN || '',
    account: process.env.OAI_SIM_ACCOUNT || 'fixture@example.test',
    password: process.env.OAI_SIM_PASSWORD || 'fixture-local-password',
    hostName: process.env.OAI_SIM_HOST_NAME || 'E2E Sim Host',
    expectPrefix: process.env.OAI_SIM_REPLY_PREFIX || 'E2E_PONG: ',
  };
}

/**
 * 解析命令行参数（同时兼容位置参数 origin 与环境变量回退）。
 */
function parseArgs(argv) {
  const opts = readEnvironmentOptions();
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    const key = argumentKeys.get(arg);
    if (key && i + 1 < argv.length) {
      opts[key] = argv[++i];
    } else if (!arg.startsWith('--') && !opts.origin) {
      opts.origin = arg;
    }
  }
  if (!opts.origin) {
    throw new Error('缺少 --origin 参数（需传入本地 fixed-server 地址，例如 http://127.0.0.1:<port>）');
  }
  return opts;
}

/**
 * 读取 apps/android/app/version.properties 中的客户端版本，确保满足 Gateway 现代版本校验。
 */
function readClientVersion() {
  try {
    const props = readFileSync(resolve(scriptDir, '../../../apps/android/app/version.properties'), 'utf8');
    const match = /^versionName=(.+)$/m.exec(props);
    if (match && match[1]) {
      return `${match[1].trim()}+oai.android`;
    }
  } catch {
    console.warn('[sim_remote_host] 无法读取 Android 客户端版本，使用仿真默认版本。');
  }
  return '0.6.5+oai.android';
}

async function apiPost(origin, path, body, bearer) {
  const res = await fetch(`${origin}${path}`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(bearer ? { Authorization: `Bearer ${bearer}` } : {}),
    },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const text = await res.text();
    throw new Error(`HTTP ${res.status} ${path}: ${text}`);
  }
  return res.json();
}

async function registerHost(opts, identity, clientVersion) {
  const login = await apiPost(opts.origin, '/api/v1/auth/login', {
    email: opts.account,
    password: opts.password,
  });
  return apiPost(opts.origin, '/api/v1/devices/register', {
    v: 1,
    device: {
      deviceId: identity.deviceId,
      name: identity.name,
      role: 'host',
      platform: 'linux',
      identityKey: identity.publicKey,
      clientVersion,
      harnessVersion,
    },
  }, login.token);
}

class SimRemoteHost {
  constructor({ opts, deps, identity, clientVersion, accessToken }) {
    this.deps = deps;
    this.identity = identity;
    this.clientVersion = clientVersion;
    this.accessToken = accessToken;
    this.harness = new SimRemoteHarness(opts.expectPrefix);
    const wsUrl = opts.origin.replace(/^http/i, 'ws') + '/ws/v1/connect';
    this.controlWs = new deps.WebSocket(wsUrl);
    this.tunnels = new Map();
    this.shuttingDown = false;
    this.readyEmitted = false;
  }

  sendControl(type, payload) {
    if (this.controlWs.readyState !== 1) return;
    this.controlWs.send(JSON.stringify(createProtocolFrame(type, payload)));
  }

  closeAll() {
    if (this.shuttingDown) return;
    this.shuttingDown = true;
    for (const tunnel of this.tunnels.values()) {
      try {
        tunnel.close();
      } catch {
        console.warn('[sim_remote_host] 关闭隧道失败，继续清理其他连接。');
      }
    }
    this.tunnels.clear();
    try {
      if (this.controlWs.readyState === 1 || this.controlWs.readyState === 0) {
        this.controlWs.close();
      }
    } catch {
      console.warn('[sim_remote_host] 关闭控制连接失败。');
    }
  }

  acceptConnection(payload) {
    const tunnel = new SimRemoteTunnel(this.deps, this.identity, payload, {
      sendControl: (type, data) => this.sendControl(type, data),
      onRpcRequest: (source, message) => this.harness.handleRpcRequest(source, message),
      isShuttingDown: () => this.shuttingDown,
    });
    this.tunnels.set(payload.connectionId, tunnel);
    this.sendControl('connect.accepted', { connectionId: payload.connectionId });
    if (typeof payload.relayEndpoint === 'string' && typeof payload.relayTicket === 'string') {
      tunnel.attachIndependentRelay(payload.relayEndpoint, payload.relayTicket);
    }
  }

  forgetFailedTunnel(connectionId) {
    if (!connectionId) return;
    const tunnel = this.tunnels.get(connectionId);
    if (!tunnel) return;
    this.tunnels.delete(connectionId);
    tunnel.destroyNoise();
  }

  emitReady() {
    if (this.readyEmitted) return;
    this.readyEmitted = true;
    const ready = { status: 'READY', hostId: this.identity.deviceId, hostName: this.identity.name };
    process.stdout.write(`${JSON.stringify(ready)}\n`);
  }

  onControlMessage(rawText) {
    const frame = JSON.parse(rawText);
    const payload = frame.payload || {};
    switch (frame.type) {
      case 'hello.ack':
        this.emitReady();
        break;
      case 'ping':
        this.sendControl('pong', payload);
        break;
      case 'connect.incoming':
        this.acceptConnection(payload);
        break;
      case 'secure.handshake':
        this.tunnels.get(payload.connectionId)?.handleSecureHandshake(payload);
        break;
      case 'relay':
        this.tunnels.get(payload.connectionId)?.handleRelayCiphertext(payload);
        break;
      case 'error':
        this.forgetFailedTunnel(payload.connectionId);
        break;
      default:
        // 传输选择等通知无需 Host 响应。
        break;
    }
  }

  sendHello() {
    this.sendControl('hello', {
      role: 'host',
      deviceId: this.identity.deviceId,
      accessToken: this.accessToken,
      protocols: [1],
      capabilities: [
        'transport.lan',
        'transport.p2p',
        'transport.turn',
        'transport.relay',
        'transport.relay.attach',
      ],
      clientVersion: this.clientVersion,
      harnessVersion,
    });
  }

  listen() {
    const exit = () => {
      this.closeAll();
      process.exit(0);
    };
    const stdinReader = createInterface({ input: process.stdin });
    stdinReader.once('close', exit);
    process.on('SIGINT', exit);
    process.on('SIGTERM', exit);

    const onOpen = () => this.sendHello();
    const onClose = () => {
      if (!this.shuttingDown) exit();
    };
    const onError = (err) => {
      if (!this.shuttingDown) {
        process.stderr.write(`[sim_remote_host] 控制连接错误: ${err?.message || err}\n`);
      }
    };
    const controlWs = this.controlWs;
    if (typeof controlWs.on === 'function') {
      controlWs.on('open', onOpen);
      controlWs.on('message', (bytes) => this.onControlMessage(bytes.toString('utf8')));
      controlWs.on('close', onClose);
      controlWs.on('error', onError);
    } else {
      controlWs.onopen = onOpen;
      controlWs.onmessage = (ev) => this.onControlMessage(String(ev.data));
      controlWs.onclose = onClose;
      controlWs.onerror = onError;
    }
  }
}

async function runSimHost(opts) {
  const deps = await loadRuntimeDependencies();
  const identity = {
    deviceId: randomUUID(),
    name: opts.hostName,
    ...deps.generateKeyPair(),
  };
  const clientVersion = readClientVersion();
  const tokens = await registerHost(opts, identity, clientVersion);
  const host = new SimRemoteHost({ opts, deps, identity, clientVersion, accessToken: tokens.accessToken });
  host.listen();
}

const isEntrypoint = process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href;
if (isEntrypoint) {
  runSimHost(parseArgs(process.argv.slice(2))).catch((err) => {
    process.stderr.write(`[sim_remote_host] 启动失败: ${err instanceof Error ? err.stack || err.message : err}\n`);
    process.exit(1);
  });
}
