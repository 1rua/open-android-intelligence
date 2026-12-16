// 固定上游客户端、协议与 Noise 都经摘要校验。只替换本地控制对端和原生 RTC 端口。
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { test } from 'node:test';
import { WebSocket, WebSocketServer } from 'ws';
import { upstreamModules } from './upstream-modules.mjs';

const { load } = await upstreamModules();
const { ControlLease } = await load('packages/webrtc/src/control-lease.ts');
const { AdaptiveTransport } = await load('packages/webrtc/src/index.ts');
const { ClientSecureTransport } = await load('packages/plugin/src/client-secure-transport.ts');
const { generateKeyPair, createNoisePrologue, NoiseIkSession } = await load('packages/crypto/src/index.ts');
const { RemoteClientCore } = await load('packages/client-core/src/index.ts');
const { CodexRemoteClient } = await load('packages/client-core/src/codex-client.ts');
const protocol = await load('packages/protocol/src/index.ts');
const resume = 'transport.webrtc.resume.v1';

function clock(t) {
  const start = Date.now();
  t.mock.timers.enable({ apis: ['Date', 'setInterval', 'setTimeout'], now: start });
  t.mock.method(performance, 'now', () => Date.now() - start);
  // 将上游随机退避固定在 500 毫秒，便于对齐第一个重连尝试。
  t.mock.method(Math, 'random', () => 1 / 30);
  return t.mock.timers;
}

function lanFactory(peer) {
  const channel = {
    readyState: 'connecting', bufferedAmount: 0, ordered: true,
    send(bytes) {
      const request = protocol.decodeMessage(peer.noise.decrypt(new Uint8Array(bytes)));
      assert.equal(request.type, 'rpc.request');
      if (request.payload.method === 'codex.app.call') {
        assert.equal(request.payload.params.method, 'turn/start');
        peer.writeCount++;
        peer.writeReceived.resolve();
        return;
      }
      assert.equal(request.payload.method, 'loopback.call');
      const reply = protocol.createRpcResponse(request.id, request.payload.params);
      this.onmessage({ data: peer.noise.encrypt(protocol.encodeMessage(reply)) });
    },
    close() { this.readyState = 'closed'; },
  };
  return {
    disconnect() {
      channel.readyState = 'closed';
      channel.onclose();
    },
    create: () => ({
      connectionState: 'connected', iceConnectionState: 'connected', iceGatheringState: 'complete',
      createDataChannel: label => Object.assign(channel, { label }),
      createOffer: async () => ({ type: 'offer', sdp: 'local-offer' }),
      async setLocalDescription(value) { assert.equal(value.type, 'offer'); },
      async setRemoteDescription(value) {
        assert.equal(value.type, 'answer');
        channel.readyState = 'open';
        channel.onopen();
      },
      async getStats() {
        return [
          ['local', { id: 'local', type: 'local-candidate', candidateType: 'host', address: '192.168.1.10' }],
          ['remote', { id: 'remote', type: 'remote-candidate', candidateType: 'host', address: '192.168.1.11' }],
          ['pair', { type: 'candidate-pair', selected: true, localCandidateId: 'local', remoteCandidateId: 'remote' }],
        ];
      },
      close: () => channel.close(),
    }),
  };
}

class LeasePeer {
  connectionId = randomUUID();
  ticket = randomUUID();
  client = { deviceId: randomUUID(), ...generateKeyPair() };
  host = { deviceId: randomUUID(), ...generateKeyPair() };
  noise = new NoiseIkSession({
    role: 'responder', localPrivateKey: this.host.privateKey, localPublicKey: this.host.publicKey,
    remotePublicKey: this.client.publicKey, prologue: createNoisePrologue(this.connectionId, this.host.deviceId, this.client.deviceId),
  });
  barrier = Promise.withResolvers();
  recovery = Promise.withResolvers();
  ended = Promise.withResolvers();
  rtc = lanFactory(this);
  writeCount = 0;
  writeReceived = Promise.withResolvers();
  offers = [];
  requests = 0;
  handshakes = 0;
  renewals = new Set();
  delivered = 0;
  closed = [];
  constructor(options) { this.options = options; }

  handle(socket, { type, payload }) {
    const connectionId = this.connectionId;
    const targetDeviceId = this.client.deviceId;
    const reply = (kind, data) => socket.send(protocol.encodeControlFrame(protocol.createControlFrame(kind, data)));
    switch (type) {
      case 'hello':
        this.socket = socket;
        return this.hello(payload, reply);
      case 'connect.request':
        this.requests++;
        return reply('connect.accepted', { connectionId, recoveryTicket: this.options.noTicket ? undefined : this.ticket });
      case 'signal.offer':
        return reply('signal.answer', { connectionId, targetDeviceId, sdp: 'local-answer' });
      case 'transport.selected':
        assert.equal(payload.transport, 'lan');
        return;
      case 'secure.handshake':
        this.handshakes++;
        this.noise.readHandshake(protocol.fromBase64Url(payload.data));
        return reply('secure.handshake', {
          connectionId, targetDeviceId, step: 2, data: protocol.toBase64Url(this.noise.writeHandshake()),
        });
      case 'connection.lease.request':
        return this.renew(payload, reply);
      case 'pong':
        this.barrier.resolve();
        return;
      case 'connection.lease.close':
        assert.equal(payload.connectionId, connectionId);
        return;
      default:
        throw Error('客户端发送了预期外的控制帧类型');
    }
  }

  hello(payload, reply) {
    this.offers.push(payload.capabilities.includes(resume));
    const supported = this.options.resume && !(this.options.downgrade && this.offers.length > 1);
    reply('hello.ack', {
      protocol: 1, serverVersion: 'local', connectionSessionId: randomUUID(), heartbeatIntervalMs: 25_000,
      maxControlFrameBytes: protocol.MAX_CONTROL_FRAME_BYTES, maxRelayFrameBytes: protocol.MAX_RELAY_FRAME_BYTES,
      capabilities: supported ? ['transport.lan', resume] : ['transport.lan'],
    });
  }

  renew(payload, reply) {
    assert.ok(this.noise.complete);
    assert.equal(payload.connectionId, this.connectionId);
    assert.ok(payload.ticket === this.ticket, '恢复未使用最近一次确认的凭据');
    assert.ok(!this.renewals.has(payload.requestId));
    this.renewals.add(payload.requestId);
    if (this.options.revoked && this.offers.length > 1) {
      return reply('error', { code: 'DEVICE_REVOKED', message: 'DEVICE_REVOKED', retryable: false });
    }
    if (!this.options.skipAck) {
      this.ticket = randomUUID();
      reply('connection.lease.ack', { ...payload, ticket: this.ticket, leaseMs: 300_000 });
    }
    // 以同一控制 WS 上的应答证明前面的 ACK 已处理。
    reply('ping', { nonce: randomUUID() });
  }

  async cut(code, reason) {
    const notice = once(this.localSocket, 'close');
    if (code) this.socket.close(code, reason);
    else this.socket.terminate();
    await notice;
  }

  async authorizeRecovery() {
    this.barrier = Promise.withResolvers();
    this.recovery.resolve(randomUUID());
    await Promise.race([this.barrier.promise, this.ended.promise]);
  }

  async exchange() {
    const seq = this.delivered + 1;
    const result = await this.core.rpc('loopback.call', { seq });
    assert.equal(result.seq, seq);
    this.delivered++;
  }
}

async function open(t, options = {}) {
  const peer = new LeasePeer(options);
  const server = new WebSocketServer({ host: '127.0.0.1', port: 0 });
  const previous = globalThis.WebSocket;
  t.after(async () => {
    globalThis.WebSocket = previous;
    await peer.core?.close();
    peer.noise.destroy();
    for (const socket of server.clients) socket.terminate();
    await new Promise(resolve => server.close(resolve));
  });
  await once(server, 'listening');
  globalThis.WebSocket = class extends WebSocket {
    constructor(url) { super(url); peer.localSocket = this; }
  };
  server.on('connection', socket => {
    socket.on('message', data => peer.handle(socket, protocol.decodeControlFrame(data.toString())));
  });
  peer.time = clock(t);
  const path = 'ws://127.0.0.1:' + server.address().port + '/ws/v1/connect';
  peer.inner = new AdaptiveTransport(path, {
    role: 'client', deviceId: peer.client.deviceId, targetDeviceId: peer.host.deviceId,
    accessToken: randomUUID(), rtcFactory: peer.rtc, failOnWebRtcFallback: true,
    refreshAccessToken: () => peer.recovery.promise,
  });
  peer.secure = new ClientSecureTransport(peer.inner, peer.client, peer.host);
  peer.core = new RemoteClientCore(peer.secure);
  peer.secure.onClose(error => {
    peer.closed.push(error?.code);
    peer.ended.resolve();
  });
  await peer.core.connect();
  assert.equal(peer.secure.getStats().mode, 'LAN');
  if (options.resume && !options.noTicket) await peer.barrier.promise;
  await peer.exchange();
  return peer;
}

for (const seconds of [1, 3, 5, 30, 299]) {
  test(`控制 WS 失联 ${seconds} 秒，LAN 每秒一轮加密收发，恢复沿用原授权连接`, { timeout: 5_000 }, async t => {
    const peer = await open(t, { resume: true });
    await peer.cut();
    for (let frame = 0; frame < seconds; frame++) {
      peer.time.tick(1_000);
      assert.equal(peer.secure.getStats().mode, 'LAN');
      await peer.exchange();
    }
    await peer.authorizeRecovery();
    const after = await peer.inner.connectionDetails();
    assert.equal(after.connectionId, peer.connectionId);
    assert.equal(after.controlChannelState, 'open');
    assert.equal(after.recoveryExpiresAt, Date.now() + 300_000);
    assert.equal(after.webRtc.mode, 'LAN');
    await peer.exchange();
    assert.deepEqual(peer.offers, [true, true]);
    assert.equal(peer.renewals.size, 2);
    assert.equal(peer.requests, 1);
    assert.equal(peer.handshakes, 1);
    assert.equal(peer.noise.receivingCounter(), BigInt(seconds + 2));
    assert.equal(peer.noise.sendingCounter(), BigInt(seconds + 2));
    assert.deepEqual(peer.closed, []);
  });
}

for (const [scenario, options] of [
  ['服务端未协商能力', {}],
  ['未签发恢复凭据', { resume: true, noTicket: true }],
  ['首个确认未到', { resume: true, skipAck: true }],
]) {
  test(`${scenario}时控制 WS 失联必须关停原数据通道`, { timeout: 5_000 }, async t => {
    const peer = await open(t, options);
    await peer.cut();
    assert.equal(peer.secure.getStats().connected, false);
    assert.equal(peer.closed.length, 1);
    assert.equal(peer.renewals.size, options.skipAck ? 1 : 0);
    await assert.rejects(peer.exchange(), { code: 'TRANSPORT_CLOSED' });
    assert.equal(peer.noise.receivingCounter(), 1n);
  });
}

test('控制面未恢复时授权第 300 秒失效，数据面持续活动不能续租', { timeout: 5_000 }, async t => {
  const peer = await open(t, { resume: true });
  await peer.cut();
  peer.time.tick(299_999);
  await peer.exchange();
  assert.deepEqual(peer.closed, []);
  peer.time.tick(1);
  assert.deepEqual(peer.closed, ['TRANSPORT_CLOSED']);
  assert.equal(peer.secure.getStats().connected, false);
  await assert.rejects(peer.exchange(), { code: 'TRANSPORT_CLOSED' });
  assert.equal(peer.noise.receivingCounter(), 2n);
  assert.equal(peer.renewals.size, 1);
});

for (const [code, end] of [[4001, 'DEVICE_REVOKED'], [4003, 'CONNECTION_REPLACED'], [1013, 'TRANSPORT_CLOSED']]) {
  test(`已获租约收到终止码 ${code} 时不消耗宽限时间`, { timeout: 5_000 }, async t => {
    const peer = await open(t, { resume: true });
    const before = Date.now();
    await peer.cut(code, code === 1013 ? 'rediscover gateway' : end);
    assert.equal(Date.now(), before);
    assert.deepEqual(peer.closed, [end]);
    assert.equal(peer.secure.getStats().connected, false);
    await assert.rejects(peer.exchange(), { code: 'TRANSPORT_CLOSED' });
    assert.equal(peer.noise.receivingCounter(), 1n);
  });
}

// 独立驱动两个时钟，覆盖休眠期间单调时钟暂停和手工修改系统时间。
function leaseClock(t) {
  const { timers } = t.mock;
  timers.enable({ apis: ['setInterval'] });
  const clocks = { elapsed: 0, wall: 0 };
  t.mock.method(performance, 'now', () => clocks.elapsed);
  t.mock.method(Date, 'now', () => clocks.wall + 10_000);
  const requests = [];
  const expired = [];
  const rejected = [];
  const lease = new ControlLease(randomUUID(), randomUUID(),
    request => requests.push(request), () => expired.push(true),
    { onAckRejected: event => rejected.push(event.reason) });
  t.after(() => lease.stop());
  lease.start();
  return { lease, clocks, requests, expired, rejected };
}

for (const clockName of ['elapsed', 'wall']) {
  test(`初次确认延迟 29999 毫秒，${clockName} 从发送起 300000 毫秒硬过期`, t => {
    const { clocks, requests, lease, expired } = leaseClock(t);
    assert.equal(lease.canDetach(), false);
    clocks[clockName] = 29_999;
    lease.acknowledge({ ...requests[0], ticket: randomUUID(), leaseMs: 300_000 });
    assert.equal(lease.canDetach(), true);
    assert.equal(lease.remainingMs(), 270_001);
    clocks[clockName] = 299_999;
    assert.equal(lease.canDetach(), true);
    assert.equal(lease.remainingMs(), 1);
    clocks[clockName]++;
    assert.equal(lease.canDetach(), false);
    assert.equal(lease.valid(), false);
    assert.equal(expired.length, 1);
  });

  test(`${clockName} 经过 30000 毫秒的首 ACK 不能授予独立存活权`, t => {
    const { clocks, requests, lease, rejected } = leaseClock(t);
    clocks[clockName] = 30_000;
    lease.acknowledge({ ...requests[0], ticket: randomUUID(), leaseMs: 300_000 });
    assert.equal(lease.canDetach(), false);
    assert.deepEqual(rejected, ['late-ack']);
  });
}

for (const [failure, expected] of [['revoked', 'DEVICE_REVOKED'], ['downgrade', 'INVALID_MESSAGE']]) {
  test(`恢复时收到 ${expected} 立即退役原授权，不再发起建链`, { timeout: 5_000 }, async t => {
    const peer = await open(t, { resume: true, [failure]: true });
    await peer.cut();
    peer.time.tick(3_000);
    await peer.exchange();
    await peer.authorizeRecovery();
    assert.deepEqual(peer.closed, [expected]);
    assert.equal(peer.secure.getStats().connected, false);
    assert.equal(peer.renewals.size, failure === 'revoked' ? 2 : 1);
    assert.equal(peer.requests, 1);
    assert.equal(peer.handshakes, 1);
    await assert.rejects(peer.exchange(), { code: 'TRANSPORT_CLOSED' });
    assert.equal(peer.noise.receivingCounter(), 2n);
  });
}

test('旧控制通道丢失后数据也中断，迟到的授权不能复活已关闭的通道', { timeout: 5_000 }, async t => {
  const peer = await open(t, { resume: true });
  await peer.cut();
  peer.time.tick(1_000);
  peer.rtc.disconnect();
  await peer.ended.promise;
  peer.recovery.resolve(randomUUID());
  await Promise.resolve();
  peer.time.tick(30_000);
  assert.equal(peer.secure.getStats().connected, false);
  assert.equal(peer.offers.length, 1);
  assert.equal(peer.closed.length, 1);
  assert.equal(peer.renewals.size, 1);
  await assert.rejects(peer.exchange(), { code: 'TRANSPORT_CLOSED' });
});

test('先收到新一轮确认后，过时或跨连接确认不能替换凭据或延长时限', t => {
  const { lease, requests, clocks, rejected } = leaseClock(t);
  clocks.elapsed = clocks.wall = 1_000;
  lease.tick(true);
  const ticket = randomUUID();
  lease.acknowledge({ ...requests[1], ticket, leaseMs: 300_000 });
  clocks.elapsed = clocks.wall = 4_000;
  lease.acknowledge({ ...requests[0], ticket: randomUUID(), leaseMs: 300_000 });
  lease.acknowledge({ ...requests[1], connectionId: randomUUID(), ticket: randomUUID(), leaseMs: 300_000 });
  assert.deepEqual(rejected, ['unknown-request-id', 'connection-mismatch']);
  assert.ok(lease.recoveryTicket() === ticket, '迟到确认覆盖了有效凭据');
  assert.equal(lease.remainingMs(), 297_000);
});

test('过长租约和空凭据不能赋予独立存活资格', t => {
  const { lease, requests, rejected } = leaseClock(t);
  lease.acknowledge({ ...requests[0], leaseMs: 300_001 });
  lease.tick(true);
  lease.acknowledge({ ...requests[1], ticket: '', leaseMs: 300_000 });
  assert.deepEqual(rejected, ['invalid-lease-ms', 'invalid-ticket']);
  assert.equal(lease.canDetach(), false);
});

test('Host 已收到 Codex 写入但确认丢失，控制恢复不重新执行写入', { timeout: 5_000 }, async t => {
  const peer = await open(t, { resume: true });
  const codex = new CodexRemoteClient(peer.core);
  const uncertain = assert.rejects(codex.prompt('fixture', 'fixture'), { code: 'RPC_TIMEOUT' });
  await peer.writeReceived.promise;
  await peer.cut();
  peer.time.tick(30_000);
  await uncertain;
  await peer.authorizeRecovery();
  await peer.exchange();
  assert.equal(peer.requests, 1);
  assert.equal(peer.writeCount, 1);
  assert.equal(peer.noise.receivingCounter(), 3n);
  assert.equal(peer.noise.sendingCounter(), 2n);
});
