import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import {
  loadRuntimeDependencies,
  toBase64Url,
  fromBase64Url,
} from './core/sim_remote_crypto.mjs';

const [origin, account, password, hostId] = process.argv.slice(2);
const deps = await loadRuntimeDependencies();
const { WebSocket, NoiseIkSession, createNoisePrologue, SecureMessageCodec } = deps;

async function post(path, body, bearer) {
  const res = await fetch(origin + path, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(bearer ? { Authorization: `Bearer ${bearer}` } : {}),
    },
    body: JSON.stringify(body),
  });
  assert.equal(res.status, 200, `${path} status=${res.status}`);
  return res.json();
}
async function get(path, bearer) {
  const res = await fetch(origin + path, {
    headers: { Authorization: `Bearer ${bearer}` },
  });
  assert.equal(res.status, 200, `${path} status=${res.status}`);
  return res.json();
}

const login = await post('/api/v1/auth/login', { email: account, password });
const clientKeys = deps.generateKeyPair();
const clientDeviceId = randomUUID();
const tokens = await post('/api/v1/devices/register', {
  v: 1,
  device: {
    deviceId: clientDeviceId,
    name: 'E2E Probe Client',
    role: 'client',
    platform: 'android',
    identityKey: clientKeys.publicKey,
    clientVersion: '0.6.11',
  },
}, login.token);

const hostDesc = await get(`/api/v1/devices/${hostId}`, tokens.accessToken);
assert.equal(hostDesc.name, 'E2E Sim Host');

const ws = new WebSocket(origin.replace(/^http/, 'ws') + '/ws/v1/connect');
const incomingQueue = [];
const waiters = [];
function pushFrame(raw) {
  const frame = JSON.parse(raw);
  if (waiters.length > 0) waiters.shift()(frame);
  else incomingQueue.push(frame);
}
if (typeof ws.on === 'function') {
  ws.on('message', (b) => pushFrame(b.toString('utf8')));
} else {
  ws.onmessage = (e) => pushFrame(String(e.data));
}
async function nextFrame() {
  if (incomingQueue.length > 0) return incomingQueue.shift();
  return new Promise((resolve) => waiters.push(resolve));
}
await new Promise((resolve) => {
  if (typeof ws.once === 'function') ws.once('open', resolve);
  else ws.onopen = resolve;
});

function sendCtrl(type, payload) {
  ws.send(JSON.stringify({ v: 1, id: randomUUID(), type, timestamp: Date.now(), payload }));
}

sendCtrl('hello', {
  role: 'client',
  deviceId: clientDeviceId,
  accessToken: tokens.accessToken,
  protocols: [1],
  capabilities: ['transport.relay'],
  clientVersion: '0.6.11',
});

let frame = await nextFrame();
assert.equal(frame.type, 'hello.ack');

sendCtrl('connect.request', { hostDeviceId: hostId, preferredTransports: ['relay'] });
frame = await nextFrame();
assert.equal(frame.type, 'connect.accepted');
const connectionId = frame.payload.connectionId;

sendCtrl('transport.selected', { connectionId, targetDeviceId: hostId, transport: 'relay' });

const noise = new NoiseIkSession({
  role: 'initiator',
  localPrivateKey: clientKeys.privateKey,
  localPublicKey: clientKeys.publicKey,
  remotePublicKey: hostDesc.identityKey,
  prologue: createNoisePrologue(connectionId, hostId, clientDeviceId),
});

sendCtrl('secure.handshake', {
  connectionId,
  targetDeviceId: hostId,
  step: 1,
  data: toBase64Url(noise.writeHandshake(new Uint8Array(0))),
});

frame = await nextFrame();
assert.equal(frame.type, 'secure.handshake');
assert.equal(frame.payload.step, 2);
noise.readHandshake(fromBase64Url(frame.payload.data));
assert.equal(noise.complete, true);

const outCodec = new SecureMessageCodec();
const inCodec = new SecureMessageCodec();
let outCounter = 0;
let inCounter = 0;
const events = [];
const rpcWaiters = new Map();

function sendMsg(type, payload, id = randomUUID()) {
  const bytes = new TextEncoder().encode(JSON.stringify({ v: 1, id, type, timestamp: Date.now(), payload }));
  for (const chunk of outCodec.encode(bytes)) {
    sendCtrl('relay', {
      connectionId,
      targetDeviceId: hostId,
      counter: outCounter++,
      ciphertext: toBase64Url(noise.encrypt(chunk)),
    });
  }
}

async function pump() {
  while (true) {
    const f = await nextFrame();
    if (f.type === 'ping') { sendCtrl('pong', f.payload); continue; }
    if (f.type !== 'relay') continue;
    assert.equal(f.payload.counter, inCounter++);
    const pt = noise.decrypt(fromBase64Url(f.payload.ciphertext));
    const rawMsg = inCodec.decode(pt);
    if (!rawMsg) continue;
    const msg = JSON.parse(new TextDecoder().decode(rawMsg));
    if (msg.type === 'rpc.response') {
      rpcWaiters.get(msg.payload.requestId)?.(msg.payload.result);
    } else if (msg.type === 'event') {
      events.push(msg.payload);
    }
  }
}
// 无法解码的帧必须让探针立即失败，避免请求超时掩盖原因。
void pump().catch(error => {
  console.error('本地模拟回执流异常', error.name);
  process.exit(1);
});

async function rpc(method, params) {
  const id = randomUUID();
  const p = new Promise((resolve) => rpcWaiters.set(id, resolve));
  sendMsg('rpc.request', { method, params }, id);
  return p;
}

const desc = await rpc('harness.transport.describe', {});
assert.ok(desc.capabilities.includes('harness.remote.v3'));

await rpc('harness.remote.stream.open', {
  streamId: 'ws-stream-1',
  endpoint: 'workspace/follow',
  payload: { args: {} },
});
const created = await rpc('harness.remote.call', {
  endpoint: 'session/create',
  payload: { args: { request: { workspaceId: 'e2e-sim-ws' } } },
});
const sid = created.value.sessionId;
assert.ok(sid);

await rpc('harness.remote.stream.open', {
  streamId: 'sess-stream-1',
  endpoint: 'session/follow',
  payload: { args: { request: { address: { kind: 'session', sessionId: sid }, assistantStream: true } } },
});

function sessionCall(endpoint, args) {
  return rpc('harness.remote.call', { endpoint, payload: { args } });
}

const models = await sessionCall('session/modelCatalog', {});
assert.equal(models.ok, true);
assert.deepEqual(models.value.default, { provider: 'sim', model: 'e2e-sim-model' });
const group = models.value.groups.find(({ id }) => id === models.value.default.provider);
const alternate = group.models.find(({ id }) => id !== models.value.default.model);
const selected = { provider: group.id, model: alternate.id };
const switched = await sessionCall('session/selectModel', { request: { sessionId: sid, ...selected } });
assert.equal(switched.ok, true);
assert.deepEqual(switched.value.selected, selected);
const beforePrompt = await sessionCall('session/projections', { request: { sessionId: sid } });
assert.deepEqual(beforePrompt.value.values.modelSelection, { next: selected, lastUsed: null });

const cmds = await rpc('harness.remote.call', {
  endpoint: 'commands/list',
  payload: { args: { agentId: sid } },
});
assert.equal(cmds.ok, true);

const pageRes = await rpc('harness.remote.call', {
  endpoint: 'session/page',
  payload: { args: { request: { address: { kind: 'session', sessionId: sid }, maxMessages: 20 } } },
});
assert.equal(pageRes.ok, true);

const renameRes = await rpc('harness.remote.call', {
  endpoint: 'session/rename',
  payload: { args: { request: { sessionId: sid, title: 'Renamed E2E Session' } } },
});
assert.equal(renameRes.value.title, 'Renamed E2E Session');

await rpc('harness.remote.stream.open', {
  streamId: 'ev-stream-1',
  endpoint: '$events',
  payload: { args: {} },
});

const promptRes = await rpc('harness.remote.call', {
  endpoint: 'session/prompt',
  payload: { args: { request: { sessionId: sid, requestId: 'req-e2e-1', mode: 'queue', content: [{ type: 'text', text: 'Hello OAI E2E' }] } } },
});
assert.equal(promptRes.value.accepted, true);
const afterPrompt = await sessionCall('session/projections', { request: { sessionId: sid } });
assert.deepEqual(afterPrompt.value.values.modelSelection, { next: selected, lastUsed: selected });
const original = await sessionCall('session/projections', { request: { sessionId: 'e2e-session-1' } });
assert.deepEqual(original.value.values.modelSelection, { next: null, lastUsed: null });

// 等待推送包含 E2E_PONG: Hello OAI E2E 与 turn/end
const deadline = Date.now() + 5000;
while (Date.now() < deadline) {
  const hasTurnEnd = events.some((e) => e.data?.value?.event?.type === 'turn/end');
  if (hasTurnEnd) break;
  await new Promise((r) => setTimeout(r, 30));
}
const assistant = events.find((e) => e.data?.value?.event?.type === 'assistant/message');
assert.ok(assistant, '缺少 assistant/message 流事件');
assert.equal(assistant.data.value.event.data.message.content[0].text, 'E2E_PONG: Hello OAI E2E');

// 验证 session/page 历史中也记录了本轮对话（seq 连续 1..4）
const afterPage = await rpc('harness.remote.call', {
  endpoint: 'session/page',
  payload: { args: { request: { address: { kind: 'session', sessionId: sid }, maxMessages: 20 } } },
});
assert.equal(afterPage.value.records.length, 4);
assert.deepEqual(
  afterPage.value.records.map((r) => r.event.seq),
  [1, 2, 3, 4],
);

// 校验大于 48KB 的 DSHF 分片加密通信正常重组
const bigPayload = 'X'.repeat(60_000);
const bigRes = await rpc('harness.remote.call', {
  endpoint: 'session/rename',
  payload: { args: { request: { sessionId: sid, title: bigPayload } } },
});
assert.equal(bigRes.value.title.length, 60_000);

ws.close();
console.log('PROBE_OK');
process.exit(0);
