// 为已安装插件提供隔离 RPC 边界，验证目录、历史回查和内存产物读取。完整链路单独接入真实手机门面。
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

const bus = 'control-bus';
const task = 'active-artifact-task';
const workspaceId = 'phone-capabilities';

function completion(requestId, sessionId) {
  return { request_id: requestId, taskSessionId: sessionId, state: 'completed', execution: { status: 'succeeded' } };
}

function event(seq, receipt) {
  const content = [{ type: 'text', text: JSON.stringify(receipt) }];
  return { type: 'event', event: { seq, type: 'assistant/message', data: { message: { content } } } };
}

function artifactFixture() {
  const id = 'verify-oversized-0001';
  const terminal = { ...completion(id, task), resultAvailable: true };
  const raw = Buffer.from(JSON.stringify({ ...terminal, result: { snapshotId: 'snap-0611', payload: 'z'.repeat(20_000) } }));
  const artifactId = 'result-' + id;
  const version = 'sha256:' + createHash('sha256').update(raw).digest('hex');
  const resultArtifact = { artifactId, path: 'artifacts/' + artifactId, mimeType: 'application/json', bytes: raw.length, version };
  return { id, raw, resultArtifact, record: event(0, { ...terminal, resultArtifact }) };
}

function readArtifact({ raw, resultArtifact }, endpoint, args) {
  assert.equal(args.workspaceFileScopeId, task);
  assert.equal(args.path, resultArtifact.path);
  const absolutePath = '/' + [workspaceId, task, args.path].join('/');
  const stat = { absolutePath, bytes: raw.length, version: resultArtifact.version };
  if (endpoint === 'workspaceFiles/stat') return stat;
  const { offset, length } = args.range;
  const end = Math.min(raw.length, offset + length);
  return { ...stat, offset, data: raw.subarray(offset, end).toString('base64'), eof: end === raw.length };
}

function workspace(state) {
  return { workspaceId, path: workspaceId, title: '隔离手机', sessionIds: [...state.ids] };
}

function streamFrame(state, payload) {
  if (payload.endpoint === 'workspace/follow') {
    return { type: 'baseline', cursor: 0, value: { items: [workspace(state)] } };
  }
  assert.equal(payload.endpoint, 'session/follow');
  const id = payload.payload.args.request.address.sessionId;
  assert.ok(state.ids.includes(id), '历史必须属于当前工作区');
  const records = id === bus ? [...state.records] : [state.artifact.record];
  return { type: 'snapshot', cursor: records.length, hasMore: false, records, projections: { values: {} } };
}

function recordStatus(state, request) {
  assert.equal(request.sessionId, bus);
  const { op, request_id: id, args } = JSON.parse(request.content[0].text);
  assert.equal(op, 'request.status');
  const result = { ...completion(args.targetRequestId, args.targetTaskSessionId), resultAvailable: false };
  state.records.push(event(state.records.length, { ...completion(id, bus), result }));
  return { accepted: true };
}

function call(state, { endpoint, payload }) {
  const args = payload.args;
  switch (endpoint) {
    case 'workspace/create':
      if (args.request.path !== workspaceId) {
        return { ok: false, error: { code: 'CONTROL_WORKSPACE_NOT_FOUND', message: '隔离范围拒绝', details: {} } };
      }
      return { ok: true, value: { workspace: workspace(state), created: false } };
    case 'session/create':
      return { ok: true, value: { sessionId: 'isolated-task-' + ++state.created } };
    case 'session/list':
      return { ok: true, value: { items: state.ids.map((sessionId, index) => ({
        sessionId, title: sessionId, running: false, blank: false, updatedAt: 1000 + index,
      })) } };
    case 'session/prompt':
      return { ok: true, value: recordStatus(state, args.request) };
    case 'workspaceFiles/stat':
    case 'workspaceFiles/readBytes':
      return { ok: true, value: readArtifact(state.artifact, endpoint, args) };
    default:
      throw new Error('隔离客户端收到未登记端点 ' + endpoint);
  }
}

export function isolatedRpc() {
  const events = new Set();
  const listeners = new Set();
  const state = { ids: [bus], records: [], artifact: artifactFixture(), created: 0 };
  const trace = [];
  const client = {
    getStats() { return { mode: 'Relay', connected: true }; },
    onEvent(handler) { events.add(handler); return () => events.delete(handler); },
    onClose(handler) { listeners.add(handler); return () => listeners.delete(handler); },
    async close() {
      for (const notify of listeners) notify();
      listeners.clear();
      events.clear();
    },
    async rpc(route, payload) {
      trace.push({ route, endpoint: payload?.endpoint });
      if (route === 'harness.transport.describe') return { capabilities: ['harness.remote.v3'] };
      if (route === 'harness.remote.stream.open') {
        const data = { streamId: payload.streamId, hasValue: true, value: streamFrame(state, payload) };
        setImmediate(() => {
          for (const handler of events) handler({ event: 'harness.remote.frame', data });
        });
        return {};
      }
      if (route === 'harness.remote.stream.close') return {};
      if (route === 'harness.remote.call') return call(state, payload);
      throw new Error('隔离客户端收到未登记路由 ' + route);
    },
  };
  return { trace, client, oversizedId: state.artifact.id, publishArtifact() { state.ids.push(task); } };
}
