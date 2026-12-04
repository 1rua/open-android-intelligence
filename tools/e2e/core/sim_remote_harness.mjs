// 仿真 Harness 共享工作区和会话，各隧道按自己的订阅与序号转发事件。
import { randomUUID } from 'node:crypto';
import { createProtocolFrame } from './sim_remote_tunnel.mjs';

function getRequest(args) {
  return args.request && typeof args.request === 'object' ? args.request : args;
}

function extractSessionIdFromArgs(args) {
  const req = getRequest(args);
  if (typeof req.sessionId === 'string' && req.sessionId) return req.sessionId;
  if (req.address && typeof req.address === 'object' && typeof req.address.sessionId === 'string') {
    return req.address.sessionId;
  }
  if (typeof args.agentId === 'string' && args.agentId) return args.agentId;
  return 'e2e-session-1';
}

function hasCarrierArgs(payload) {
  return payload && typeof payload === 'object' && payload.args && typeof payload.args === 'object';
}

function unwrapStreamArgs(payload) {
  if (hasCarrierArgs(payload)) return payload.args;
  return payload && typeof payload === 'object' ? payload : {};
}

function sendRpcResponse(tunnel, requestId, result) {
  return tunnel.sendMessage(createProtocolFrame('rpc.response', { requestId, result }));
}

function sendRpcError(tunnel, requestId, code, message) {
  return tunnel.sendMessage(createProtocolFrame('rpc.error', { requestId, code, message }));
}

function emitHarnessFrame(tunnel, streamId, value) {
  const seq = ++tunnel.eventSeq;
  return tunnel.sendMessage(createProtocolFrame('event', {
    seq,
    event: 'harness.remote.frame',
    data: { streamId, hasValue: true, value },
  }));
}

function forwardTurnEvents(tunnel, sessionId, records) {
  // 等本轮 RPC 响应排进发送链，再向该隧道当时仍订阅此会话的流转发。
  setImmediate(() => {
    for (const [streamId, sub] of tunnel.streams.entries()) {
      if (sub.endpoint !== 'session/follow' || sub.sessionId !== sessionId) continue;
      for (const record of records) {
        void emitHarnessFrame(tunnel, streamId, record);
      }
    }
  });
}

function createTurnRecords(session, { turnId, turnNo, now, requestId, userText, replyText }) {
  function record(type, offset, data = {}) {
    return {
      type: 'event',
      event: {
        type,
        seq: ++session.nextSeq,
        time: now + offset,
        data: { turnId, turn: turnNo, ...data },
      },
    };
  }
  return [
    record('turn/start', 0),
    record('user/message', 1, {
      message: {
        id: `user-${session.sessionId}-${turnNo}`,
        role: 'user',
        source: { rpcId: requestId },
        content: [{ type: 'text', text: userText }],
      },
    }),
    record('assistant/message', 2, {
      message: {
        id: `assistant-${session.sessionId}-${turnNo}`,
        role: 'assistant',
        content: [{ type: 'text', text: replyText }],
      },
    }),
    record('turn/end', 3, { reason: { kind: 'completed' } }),
  ];
}

export class SimRemoteHarness {
  #calls = new Map([
    ['workspace/list', this.listWorkspaces],
    ['session/list', this.listSessions],
    ['session/create', this.createSession],
    ['session/page', this.readSessionHistory],
    ['session/history', this.readSessionHistory],
    ['session/modelCatalog', this.listModels],
    ['session/projections', this.readSessionProjections],
    ['session/selectModel', this.selectModel],
    ['commands/list', () => ({ ok: true, value: { catalogVersion: '1', items: [] } })],
    ['session/rename', this.renameSession],
    ['session/cancel', () => ({ ok: true, value: { accepted: true } })],
    ['$events/result', () => ({ ok: true, value: { ok: true } })],
    ['session/prompt', this.promptSession],
  ]);

  constructor(expectPrefix) {
    this.expectPrefix = expectPrefix;
    this.defaultModel = { provider: 'sim', model: 'e2e-sim-model' };
    this.modelGroup = {
      id: this.defaultModel.provider,
      name: 'E2E Sim Provider',
      models: [
        { id: this.defaultModel.model, name: 'E2E Sim Model' },
        { id: 'e2e-sim-model-alt', name: 'E2E Sim Model Alt' },
      ],
    };
    this.workspace = {
      workspaceId: 'e2e-sim-ws',
      path: '/e2e-sim-workspace',
      title: 'E2E Sim Workspace',
      sessionIds: ['e2e-session-1'],
    };
    this.sessions = new Map([
      [
        'e2e-session-1',
        {
          sessionId: 'e2e-session-1',
          title: 'E2E Sim Session',
          createdAt: Date.now(),
          updatedAt: Date.now(),
          nextSeq: 0,
          turnCounter: 0,
          records: [],
        },
      ],
    ]);
    this.sessionCounter = 1;
  }

  getOrCreateSession(sessionId) {
    let session = this.sessions.get(sessionId);
    if (!session) {
      const now = Date.now();
      session = {
        sessionId,
        title: `Session ${sessionId}`,
        createdAt: now,
        updatedAt: now,
        nextSeq: 0,
        turnCounter: 0,
        records: [],
      };
      this.sessions.set(sessionId, session);
      if (!this.workspace.sessionIds.includes(sessionId)) {
        this.workspace.sessionIds.push(sessionId);
      }
    }
    return session;
  }

  workspaceListing() {
    return {
      items: [{ ...this.workspace }],
      archivedSessionIds: [],
      pinnedSessionIds: [],
    };
  }

  listWorkspaces() {
    return { ok: true, value: this.workspaceListing() };
  }

  listSessions() {
    const items = Array.from(this.sessions.values()).map(session => ({
      sessionId: session.sessionId,
      title: session.title,
      createdAt: session.createdAt,
      updatedAt: session.updatedAt,
      archived: false,
      running: false,
      blank: session.records.length === 0,
    }));
    return { ok: true, value: { items } };
  }

  createSession() {
    this.sessionCounter += 1;
    const sessionId = `e2e-session-${this.sessionCounter}`;
    this.getOrCreateSession(sessionId);
    return { ok: true, value: { sessionId } };
  }

  readSessionHistory({ args }) {
    const session = this.getOrCreateSession(extractSessionIdFromArgs(args));
    return {
      ok: true,
      value: {
        cursor: session.nextSeq,
        records: session.records,
        hasMore: false,
        activeTurnId: null,
      },
    };
  }

  listModels() {
    return {
      ok: true,
      value: {
        default: this.defaultModel,
        routableProviders: [this.modelGroup.id],
        groups: [this.modelGroup],
        failures: [],
      },
    };
  }

  readSessionProjections({ req }) {
    const session = this.sessions.get(req.sessionId);
    if (!session) return { ok: true, value: null };
    return {
      ok: true,
      value: {
        kind: 'sequenced',
        asOfSeq: session.nextSeq,
        values: {
          modelSelection: { next: session.selectedModel ?? null, lastUsed: session.lastUsedModel ?? null },
        },
      },
    };
  }

  selectModel({ req }) {
    const session = this.sessions.get(req.sessionId);
    if (
      !session ||
      req.provider !== this.modelGroup.id ||
      !this.modelGroup.models.some(model => model.id === req.model)
    ) {
      return { ok: false, error: { code: 'model-unavailable', message: '会话或模型不可用' } };
    }
    const selected = {
      provider: req.provider,
      model: req.model,
      ...(req.reasoningEffort ? { reasoningEffort: req.reasoningEffort } : {}),
    };
    session.selectedModel = selected;
    return { ok: true, value: { selected } };
  }

  renameSession({ args, req }) {
    const session = this.getOrCreateSession(extractSessionIdFromArgs(args));
    const title = typeof req.title === 'string' ? req.title : session.title;
    session.title = title;
    session.updatedAt = Date.now();
    return { ok: true, value: { title, seq: session.nextSeq } };
  }

  promptSession({ tunnel, args, req }) {
    const session = this.getOrCreateSession(extractSessionIdFromArgs(args));
    const requestId = typeof req.requestId === 'string' && req.requestId ? req.requestId : randomUUID();
    const content = Array.isArray(req.content) ? req.content : [];
    const userText = content
      .filter(part => part && part.type === 'text' && typeof part.text === 'string')
      .map(part => part.text)
      .join('\n');

    session.lastUsedModel = session.selectedModel ?? this.defaultModel;
    const turnNo = ++session.turnCounter;
    const turnId = `turn-${turnNo}`;
    const now = Date.now();
    const records = createTurnRecords(session, {
      turnId, turnNo, now, requestId, userText, replyText: `${this.expectPrefix}${userText}`,
    });
    session.records.push(...records);
    session.updatedAt = now + 3;
    forwardTurnEvents(tunnel, session.sessionId, records);
    return {
      ok: true,
      value: { accepted: true, requestId, turn: { id: turnId }, generationId: turnId },
    };
  }

  async handleHarnessCall(tunnel, endpoint, payload) {
    const args = hasCarrierArgs(payload) ? payload.args : (payload || {});
    const req = getRequest(args);
    const handler = this.#calls.get(endpoint);
    if (!handler) {
      return {
        ok: false,
        error: { code: 'METHOD_NOT_FOUND', message: `Unsupported endpoint: ${endpoint}`, details: {} },
      };
    }
    return handler.call(this, { tunnel, args, req });
  }

  describeTransport() {
    return {
      capabilities: ['harness.remote.v3'],
      workspaceTypes: [{
        id: 'harness',
        name: this.workspace.title,
        capability: 'harness.remote.v3',
        available: true,
      }],
    };
  }

  initialStreamFrame(endpoint, sessionId) {
    switch (endpoint) {
      case 'workspace/follow':
        return { type: 'baseline', value: this.workspaceListing() };
      case 'session/follow': {
        const session = this.getOrCreateSession(sessionId);
        return {
          type: 'snapshot',
          cursor: session.nextSeq,
          hasMore: false,
          records: session.records,
          projections: { asOfSeq: session.nextSeq, values: {} },
        };
      }
      case '$events':
        return { type: 'ready', clientId: 'e2e-sim-client-1', host: { home: this.workspace.path } };
      case 'session/control':
        return { type: 'baseline', value: { projections: {} } };
      default:
        return undefined;
    }
  }

  async openStream(tunnel, requestId, params) {
    const { streamId, endpoint } = params;
    const args = unwrapStreamArgs(params.payload);
    const sessionId = endpoint === 'session/follow' ? extractSessionIdFromArgs(args) : undefined;
    tunnel.streams.set(streamId, { endpoint, sessionId });
    await sendRpcResponse(tunnel, requestId, {});
    const initial = this.initialStreamFrame(endpoint, sessionId);
    if (initial) await emitHarnessFrame(tunnel, streamId, initial);
  }

  async handleRpcRequest(tunnel, msg) {
    const requestId = msg.id;
    const method = msg.payload?.method;
    const params = msg.payload?.params || {};
    try {
      let result;
      switch (method) {
        case 'harness.transport.describe':
          result = this.describeTransport();
          break;
        case 'harness.remote.call':
          result = await this.handleHarnessCall(tunnel, params.endpoint, params.payload);
          break;
        case 'harness.remote.stream.open':
          await this.openStream(tunnel, requestId, params);
          return;
        case 'harness.remote.stream.close':
          tunnel.streams.delete(params.streamId);
          result = {};
          break;
        default:
          await sendRpcError(tunnel, requestId, 'METHOD_NOT_FOUND', `Unknown method: ${method}`);
          return;
      }
      await sendRpcResponse(tunnel, requestId, result);
    } catch (err) {
      await sendRpcError(tunnel, requestId, 'RPC_FAILED', err instanceof Error ? err.message : String(err));
    }
  }
}
