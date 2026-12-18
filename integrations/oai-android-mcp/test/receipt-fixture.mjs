export const fixed = { hostId: 'phone-a', backend: 'harness', workspaceId: 'phone-capabilities' };
export const authority = { snapshot: async () => 'epoch' };

export function assistantRecord(payload, truncated = false) {
  return {
    truncated,
    json: JSON.stringify({
      event: {
        type: 'assistant/message',
        data: { message: { content: [{ type: 'text', text: JSON.stringify(payload) }] } },
      },
    }),
  };
}

function readHistory(options, args, busRecords) {
  const { taskReadError, taskHistory = [], taskStatus = 'idle' } = options;
  const control = args.sessionId === 'control-bus';
  const error = typeof taskReadError === 'function' ? taskReadError(args) : !control && taskReadError;
  if (error) throw error;
  return control ? { status: 'idle', records: busRecords } : { status: taskStatus, records: taskHistory };
}

export function receiptRuntime(options = {}) {
  const { busStatusReply, downloadHandler, scopedFiles, requireSessionError, statusOverrides } = options;
  const calls = [];
  const busRecords = [];
  let state = { connected: true, connectedTargetDeviceId: 'phone-a', recoveryGeneration: 0, ...statusOverrides };
  const runtime = {
    calls,
    status: () => state,
    setState(next) { state = { ...state, ...next }; },
    async discoverToolWorkspaces() { return { workspaces: [{ backend: 'harness', workspaceId: 'phone-capabilities' }] }; },
    async runSessionTool(operation, args) {
      calls.push({ operation, args });
      if (operation === 'remote_download_file') {
        if (!downloadHandler) throw new Error('DOWNLOAD_NOT_CONFIGURED');
        return downloadHandler(args);
      }
      if (operation === 'remote_send_message') {
        const message = JSON.parse(args.message);
        if (message.op === 'request.status' && busStatusReply) {
          busRecords.push(assistantRecord(busStatusReply(message)));
        }
        return { status: 'accepted' };
      }
      if (operation === 'remote_wait_sessions') return { sessions: [{ status: 'idle' }] };
      if (operation === 'remote_read_session') return readHistory(options, args, busRecords);
      return {};
    },
  };
  if (scopedFiles) attachFiles(runtime, scopedFiles, requireSessionError);
  return runtime;
}

function attachFiles(runtime, scopedFiles, requireSessionError) {
  const { calls } = runtime;
  runtime.sessionTools = {
    async requireSession(_gateway, args) {
      calls.push({ operation: 'requireSession', args });
      if (requireSessionError) throw requireSessionError;
    },
  };
  runtime.withToolRemote = async (hostId, signal, query) => {
    calls.push({ operation: 'withToolRemote', args: { hostId } });
    return query({ features: { remoteGateway: true } }, signal);
  };
  runtime.remoteTypertGateway = () => ({
    async invoke(request) {
      calls.push({ operation: `${request.namespace}/${request.method}`, args: request.args });
      return scopedFiles(request.method, request.args);
    },
  });
}
