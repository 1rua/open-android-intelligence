import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
import { readFile } from 'node:fs/promises';
import { randomUUID, randomBytes } from 'node:crypto';
import { test } from 'node:test';
import WebSocket from 'ws';

// 直接执行未改固定Server，以有序ping/pong作为处理屏障，不用延时猜测selected是否已转发。
class Wire {
  frames = [];
  changed = new Set();
  constructor(socket) {
    this.socket = socket;
    socket.on('message', bytes => { this.frames.push(JSON.parse(bytes.toString())); for (const notify of this.changed) notify(); });
  }
  send(type, payload) { this.socket.send(JSON.stringify({ v: 1, id: randomUUID(), type, timestamp: Date.now(), payload })); }
  async next(type) {
    const timeout = AbortSignal.timeout(3000);
    while (true) {
      const index = this.frames.findIndex(frame => frame.type === type);
      if (index >= 0) return this.frames.splice(index, 1)[0].payload;
      if (timeout.aborted) throw Error(`未收到${type}`);
      await new Promise((resolve, reject) => {
        const done = () => { this.changed.delete(done); timeout.removeEventListener('abort', abort); resolve(); };
        const abort = () => { this.changed.delete(done); reject(Error(`未收到${type}`)); };
        this.changed.add(done); timeout.addEventListener('abort', abort, { once: true });
      });
    }
  }
  close() { this.socket.terminate(); }
}
async function withServer(run) {
  const child = spawn(process.execPath, ['--experimental-vm-modules', new URL('./fixed-server.mjs', import.meta.url).pathname], { stdio: ['pipe', 'pipe', 'inherit'] });
  const lines = createInterface({ input: child.stdout });
  const [line] = await once(lines, 'line'); const server = JSON.parse(line); const wires = [];
  const source = JSON.parse(await readFile(new URL('./fixtures/source.json', import.meta.url), 'utf8'));
  const version = source.release.slice(1);
  assert.equal(version, '0.6.11');
  async function request(path, body, bearer) {
    const response = await fetch(server.origin + path, { method: 'POST', headers: { 'Content-Type': 'application/json', ...(bearer ? { Authorization: `Bearer ${bearer}` } : {}) }, body: JSON.stringify(body) });
    assert.equal(response.status, 200); return response.json();
  }
  try {
    const login = await request('/api/v1/auth/login', { email: server.account, password: server.password });
    async function device(role, clientVersion, capabilities = ['transport.relay']) {
      const descriptor = { deviceId: randomUUID(), identityKey: randomBytes(32).toString('base64url'), name: 'isolated-version-probe', role, platform: 'android', clientVersion };
      const tokens = await request('/api/v1/devices/register', { v: 1, device: descriptor }, login.token);
      const socket = new WebSocket(server.origin.replace('http:', 'ws:') + '/ws/v1/connect'); const wire = new Wire(socket); wires.push(wire);
      await once(socket, 'open'); wire.send('hello', { role, deviceId: descriptor.deviceId, accessToken: tokens.accessToken, protocols: [1], capabilities, clientVersion });
      const hello = await wire.next('hello.ack');
      async function revoke() {
        const response = await fetch(server.origin + '/api/v1/account/devices/' + descriptor.deviceId, {
          method: 'DELETE', headers: { Authorization: 'Bearer ' + login.token },
        });
        assert.equal(response.status, 200);
        assert.equal((await response.json()).status, 'revoked');
      }
      return { wire, descriptor, hello, revoke };
    }
    await run({ device, version });
  } finally {
    wires.forEach(wire => wire.close()); child.stdin.end(); await once(child, 'exit'); lines.close();
  }
}

test('固定服务端对正式版与历史客户端正确转发 Relay 选择并保留并存连接', () =>
  withServer(async ({ device, version }) => {
    const versionFile = await readFile(new URL('../../apps/android/app/version.properties', import.meta.url), 'utf8');
    const legacyVersion = `${/^versionName=(.+)$/m.exec(versionFile)[1]}+oai.android`;
    for (const [clientVersion, modern] of [['oai-android', false], [legacyVersion, true], [version, true]]) {
      const host = await device('host', clientVersion); const first = await device('client', version);
      first.wire.send('connect.request', { hostDeviceId: host.descriptor.deviceId, preferredTransports: ['relay'] });
      const incoming = await host.wire.next('connect.incoming'); host.wire.send('connect.accepted', { connectionId: incoming.connectionId }); const accepted = await first.wire.next('connect.accepted');
      // 原生工具的连接池通过该字段判断是否允许同一网关并发连接。
      assert.equal(accepted.parallelConnections, modern ? true : undefined, clientVersion);
      first.wire.send('transport.selected', { connectionId: incoming.connectionId, targetDeviceId: host.descriptor.deviceId, transport: 'relay' });
      first.wire.send('ping', { nonce: 'selection-barrier' }); await first.wire.next('pong');
      host.wire.send('ping', { nonce: 'host-barrier' }); await host.wire.next('pong');
      assert.equal(host.wire.frames.some(frame => frame.type === 'transport.selected'), modern, clientVersion);
      const second = await device('client', version); second.wire.send('connect.request', { hostDeviceId: host.descriptor.deviceId, preferredTransports: ['relay'] });
      const next = await host.wire.next('connect.incoming'); host.wire.send('connect.accepted', { connectionId: next.connectionId }); await second.wire.next('connect.accepted');
      first.wire.send('ping', { nonce: 'replacement-barrier' }); await first.wire.next('pong');
      assert.equal(first.wire.frames.some(frame => frame.type === 'error' && frame.payload.code === 'CONNECTION_REPLACED'), !modern, clientVersion);
    }
  }));

async function connectLanPair(device, version) {
  const offer = ['transport.lan', 'transport.relay', 'transport.webrtc.resume.v1'];
  const host = await device('host', version, offer);
  const client = await device('client', version, offer);
  assert.deepEqual(host.hello.capabilities, ['transport.lan', 'transport.relay']);
  assert.deepEqual(client.hello.capabilities, ['transport.lan', 'transport.relay']);
  const targetDeviceId = host.descriptor.deviceId;
  client.wire.send('connect.request', { hostDeviceId: targetDeviceId, preferredTransports: ['lan', 'relay'] });
  const incoming = await host.wire.next('connect.incoming');
  assert.equal('recoveryTicket' in incoming, false);
  const { connectionId } = incoming;
  host.wire.send('connect.accepted', { connectionId });
  const accepted = await client.wire.next('connect.accepted');
  assert.equal(accepted.connectionId, connectionId);
  assert.equal('recoveryTicket' in accepted, false);
  client.wire.send('transport.selected', { connectionId, targetDeviceId, transport: 'lan' });
  assert.equal((await host.wire.next('transport.selected')).transport, 'lan');
  // 这里仅检测服务端对信令的处理。握手载荷对它不透明，真正的 Noise 由上游客户端回归覆盖。
  for (const [from, to, step] of [[client, host, 1], [host, client, 2]]) {
    from.wire.send('secure.handshake', {
      connectionId, targetDeviceId: to.descriptor.deviceId, step, data: randomBytes(48).toString('base64url'),
    });
    assert.equal((await to.wire.next('secure.handshake')).step, step);
  }
  return { host: host.wire, client: client.wire, connectionId, revokeClient: client.revoke };
}

for (const side of ['client', 'host']) {
  test(`固定服务端未协商恢复，LAN 选路后断开 ${side} 的控制 WS 会通知对端原链路失效`, () =>
    withServer(async ({ device, version }) => {
      const pair = await connectLanPair(device, version);
      const peer = side === 'client' ? pair.host : pair.client;
      pair[side].close();
      const failure = await peer.next('error');
      assert.equal(failure.code, 'CONNECTION_FAILED');
      assert.equal(failure.connectionId, pair.connectionId);
      peer.send('ping', { nonce: 'peer-alive' });
      assert.equal((await peer.next('pong')).nonce, 'peer-alive');
    }));
}

test('固定服务端撤销一台新注册的测试客户端，立即结束该控制连接并同步失效给 Host', () =>
  withServer(async ({ device, version }) => {
    const pair = await connectLanPair(device, version);
    const close = once(pair.client.socket, 'close', { signal: AbortSignal.timeout(3_000) });
    await pair.revokeClient();
    const [code] = await close;
    assert.equal(code, 4001);
    const error = await pair.host.next('error');
    assert.equal(error.code, 'AUTH_INVALID');
    assert.equal(error.connectionId, pair.connectionId);
  }));
