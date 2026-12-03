import { debuglog } from 'node:util';

const debugBridge = debuglog('oai-phone-mcp');

function parseHistoryJson(value, diagnostic) {
  if (typeof value !== 'string') return undefined;
  try {
    return JSON.parse(value);
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error;
    // 只记录诊断码，历史正文可能包含敏感内容。
    debugBridge(diagnostic);
    return undefined;
  }
}

function localApproval(event, requestId) {
  const data = event?.data;
  if (data?.request_id !== requestId) return undefined;
  if (event.type === 'turn/start' || event.type === 'turn/end') return false;
  if (data.localOnly !== true || data.id !== `local-${requestId}`) return undefined;
  if (event.type === 'approval/asked') return true;
  if (event.type === 'approval/decided') return false;
  return undefined;
}

function assistantText(event) {
  const content = event.data?.message?.content;
  return content?.find(block => block.type === 'text')?.text;
}

function assistantReceipt(event, { taskSessionId, request_id: requestId }) {
  if (event?.type !== 'assistant/message') return undefined;
  const result = parseHistoryJson(assistantText(event), 'BRIDGE_HISTORY_RECEIPT_INVALID');
  if (result?.request_id !== requestId) return undefined;
  if (result.taskSessionId !== undefined && result.taskSessionId !== taskSessionId) {
    throw Object.assign(new Error('BRIDGE_RECEIPT_IDENTITY_MISMATCH'), { taskSessionId, state: 'outcome_unknown' });
  }
  return result;
}

export function inspectReceiptPage(records, identity, observation, canAwait) {
  for (const record of [...(records ?? [])].reverse()) {
    if (record.truncated) {
      observation.sawTruncated = true;
      continue;
    }
    const event = parseHistoryJson(record.json, 'BRIDGE_HISTORY_EVENT_INVALID')?.event;
    // 先读最新记录。只在首次看到该请求的确认或轮次事件时更新确认状态。
    if (observation.localApprovalPending === undefined) {
      observation.localApprovalPending = localApproval(event, identity.request_id);
      if (canAwait && !observation.sawTruncated && observation.localApprovalPending) {
        return { awaitingConfirmation: true };
      }
    }
    const receipt = assistantReceipt(event, identity);
    if (receipt) return { receipt };
  }
  return undefined;
}

export function shouldRecoverReceipt(status, identity, observation) {
  // 旧页的确认记录需要回查账本。首页状态可以决定是否仍在运行。
  const settled = status === 'idle' || status === 'failed';
  return observation.localApprovalPending === true
    || (identity.taskSessionId !== 'control-bus' && (observation.sawTruncated || settled));
}

export function queriedReceipt(receipt, requestId) {
  // 查询未完成时外层回执仅代表查询本身。
  return {
    resultAvailable: false,
    query: {
      request_id: requestId,
      taskSessionId: 'control-bus',
      state: receipt.state,
      ...(receipt.execution === undefined ? {} : { execution: receipt.execution }),
      ...(receipt.error === undefined ? {} : { error: receipt.error }),
      ...(receipt.receipt === undefined ? {} : { receipt: receipt.receipt }),
    },
  };
}
