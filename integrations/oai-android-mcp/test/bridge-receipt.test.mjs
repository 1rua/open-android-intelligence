import { test } from 'node:test';
import assert from 'node:assert/strict';
import { PhoneMcpBridge } from '../src/bridge.mjs';

import { assistantRecord, authority, fixed, receiptRuntime } from './receipt-fixture.mjs';

function localApprovalRecord(requestId, type = 'approval/asked', id = `local-${requestId}`) {
  return {
    truncated: false,
    json: JSON.stringify({ event: { type, data: { request_id: requestId, id, localOnly: true } } }),
  };
}

test('普通历史缺失或遇到 truncated:true 时回查 control-bus request.status，解包并核对内层身份', async () => {
  for (const [label, taskStatus, taskHistory] of [
    ['history-missing', 'idle', []],
    ['history-truncated', 'running', [{ truncated: true, json: '{"event":{"type":"assistant/message"' }]],
  ]) {
    const runtime = receiptRuntime({
      taskStatus,
      taskHistory,
      busStatusReply: (query) => ({
        request_id: query.request_id,
        taskSessionId: 'control-bus',
        state: 'completed',
        execution: { status: 'succeeded' },
        result: {
          request_id: query.args.targetRequestId,
          taskSessionId: query.args.targetTaskSessionId,
          state: 'outcome_unknown',
          execution: { status: 'unknown' },
          resultAvailable: false,
        },
      }),
    });
    const bridge = new PhoneMcpBridge(runtime, authority);
    const result = await bridge.call('request_result', { ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-request-0001' });
    assert.equal(result.request_id, 'target-request-0001', label);
    assert.equal(result.taskSessionId, 'task-1', label);
    assert.equal(result.state, 'outcome_unknown', label);
    assert.equal(result.execution.status, 'unknown', label);
    assert.equal(result.resultAvailable, false, label);
    const statusCalls = runtime.calls.filter(call => call.operation === 'remote_send_message');
    assert.equal(statusCalls.length, 1, label);
    assert.equal(statusCalls[0].args.sessionId, 'control-bus', label);
    assert.equal(JSON.parse(statusCalls[0].args.message).op, 'request.status', label);
  }
});

test('pending 与权限失败只返回原状态，不回退 request.status', async () => {
  for (const [status, records] of [
    ['needs_user_input', [localApprovalRecord('target-pending-0001')]],
    ['running', []],
    ['idle', [assistantRecord({ request_id: 'target-pending-0001', taskSessionId: 'task-1', state: 'denied', execution: { status: 'not_started' }, error: { code: 'PERMISSION_DENIED', message: 'denied' } })]],
  ]) {
    const runtime = receiptRuntime({ taskHistory: records, taskStatus: status });
    const bridge = new PhoneMcpBridge(runtime, authority);
    const result = await bridge.call('request_result', { ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-pending-0001' });
    assert.equal(runtime.calls.some(call => call.operation === 'remote_send_message'), false);
    if (status === 'needs_user_input') assert.equal(result.state, 'awaiting_confirmation');
    if (status === 'idle') assert.equal(result.state, 'denied');
  }
});

test('同一任务的多个请求按各自 ID 读取本机确认', async () => {
  const awaiting = 'target-awaiting-0001';
  const queued = 'target-queued-000001';
  const runtime = receiptRuntime({ taskStatus: 'needs_user_input', taskHistory: [
    localApprovalRecord(awaiting),
    localApprovalRecord(queued, 'approval/asked', `local-${awaiting}`),
  ] });
  const bridge = new PhoneMcpBridge(runtime, authority);
  const results = await Promise.all([awaiting, queued].map(targetRequestId => bridge.call('request_result', {
    ...fixed, taskSessionId: 'task-1', targetRequestId,
  })));
  assert.deepEqual(results.map(({ request_id: requestId, state }) => [requestId, state]), [
    [awaiting, 'awaiting_confirmation'], [queued, 'accepted'],
  ]);
  assert.equal(runtime.calls.some(call => call.operation === 'remote_send_message'), false);
});

test('翻页时新一页的本机决定覆盖更早的确认请求', async () => {
  const decided = 'target-decided-00001';
  const awaiting = 'target-awaiting-0001';
  const nextCursor = { throughSeq: 31, beforeSeq: 29 };
  const runtime = receiptRuntime();
  const originalRun = runtime.runSessionTool;
  let paged = false;
  runtime.runSessionTool = async (operation, args) => {
    if (operation !== 'remote_read_session') return originalRun(operation, args);
    if (args.cursor) {
      assert.deepEqual(args.cursor, nextCursor);
      paged = true;
      return { status: 'running', records: [localApprovalRecord(decided)] };
    }
    return { status: 'needs_user_input', nextCursor, records: [
      localApprovalRecord(decided, 'approval/decided'), localApprovalRecord(awaiting),
    ] };
  };
  const bridge = new PhoneMcpBridge(runtime, authority);
  const result = await bridge.call('request_result', { ...fixed, taskSessionId: 'task-1', targetRequestId: decided });
  assert.equal(paged, true);
  assert.equal(result.state, 'accepted');
  assert.equal(runtime.calls.some(call => call.operation === 'remote_send_message'), false);
});

test('旧页的本机确认事件需要以同请求的当前账本复核', async () => {
  const requestId = 'target-paged-000001';
  const nextCursor = { throughSeq: 31, beforeSeq: 29 };
  for (const taskId of ['task-1', 'control-bus']) {
    const runtime = receiptRuntime({ busStatusReply: (query) => ({
      request_id: query.request_id,
      taskSessionId: 'control-bus',
      state: 'completed',
      result: { request_id: requestId, taskSessionId: taskId, state: 'completed', resultAvailable: false },
    }) });
    const originalRun = runtime.runSessionTool;
    let paged = false;
    runtime.runSessionTool = async (operation, args) => {
      if (operation !== 'remote_read_session' || args.sessionId !== taskId
        || runtime.calls.some(call => call.operation === 'remote_send_message')) return originalRun(operation, args);
      if (args.cursor) {
        assert.deepEqual(args.cursor, nextCursor);
        paged = true;
        return { status: 'idle', records: [localApprovalRecord(requestId)] };
      }
      return { status: 'running', nextCursor, records: [] };
    };
    const bridge = new PhoneMcpBridge(runtime, authority);
    const result = await bridge.call('request_result', { ...fixed, taskSessionId: taskId, targetRequestId: requestId });
    assert.equal(paged, true);
    assert.equal(result.state, 'completed');
    const checks = runtime.calls.filter(call => call.operation === 'remote_send_message');
    assert.equal(checks.length, 1);
    assert.equal(runtime.calls.some(call => call.operation === 'remote_wait_sessions'), false);
    const query = JSON.parse(checks[0].args.message);
    assert.equal(query.op, 'request.status');
    assert.deepEqual(query.args, { targetRequestId: requestId, targetTaskSessionId: taskId });
  }
});

test('回执内层 taskSessionId 或 request_id 不一致时拒绝伪造结果（含直接 request_status 与回退）', async () => {
  for (const wrongInner of [
    { request_id: 'other-request-00001', taskSessionId: 'task-1', state: 'completed', resultAvailable: false },
    { request_id: 'target-bad-0000001', taskSessionId: 'task-other', state: 'completed', resultAvailable: false },
  ]) {
    const runtime = receiptRuntime({
      taskHistory: [],
      busStatusReply: (query) => ({
        request_id: query.request_id,
        taskSessionId: 'control-bus',
        state: 'completed',
        execution: { status: 'succeeded' },
        result: wrongInner,
      }),
    });
    const bridge = new PhoneMcpBridge(runtime, authority);
    await assert.rejects(
      bridge.call('request_result', { ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-bad-0000001' }),
      (error) => error.message === 'BRIDGE_RECEIPT_IDENTITY_MISMATCH' && error.state === 'outcome_unknown',
    );
    await assert.rejects(
      bridge.call('request_status', { ...fixed, taskSessionId: 'task-1', request_id: 'status-bad-00000001', targetRequestId: 'target-bad-0000001' }),
      (error) => error.message === 'BRIDGE_RECEIPT_IDENTITY_MISMATCH' && error.state === 'outcome_unknown',
    );
  }
});

test('旧任务退出目录报 SESSION_NOT_IN_WORKSPACE 时回查同一目标 control-bus，同时保留授权与连接错误失败语义', async () => {
  // 1. 手机重启后原任务退出目录，remote_read_session 抛出 SESSION_NOT_IN_WORKSPACE -> 回查 control-bus request.status
  const retiredRuntime = receiptRuntime({
    taskReadError: (args) => (args.sessionId === 'retired-task-1' ? new Error('SESSION_NOT_IN_WORKSPACE') : undefined),
    busStatusReply: (query) => ({
      request_id: query.request_id,
      taskSessionId: 'control-bus',
      state: 'completed',
      execution: { status: 'succeeded' },
      result: {
        request_id: query.args.targetRequestId,
        taskSessionId: query.args.targetTaskSessionId,
        state: 'completed',
        execution: { status: 'succeeded' },
        resultAvailable: false,
      },
    }),
  });
  const retiredResult = await new PhoneMcpBridge(retiredRuntime, authority).call('request_result', {
    ...fixed, taskSessionId: 'retired-task-1', targetRequestId: 'target-retired-0001',
  });
  assert.equal(retiredResult.request_id, 'target-retired-0001');
  assert.equal(retiredResult.taskSessionId, 'retired-task-1');
  assert.equal(retiredResult.state, 'completed');
  assert.equal(retiredResult.execution.status, 'succeeded');
  assert.equal(retiredResult.resultAvailable, false);
  const statusCalls = retiredRuntime.calls.filter(call => call.operation === 'remote_send_message');
  assert.equal(statusCalls.length, 1);
  assert.equal(statusCalls[0].args.sessionId, 'control-bus');
  assert.deepEqual(JSON.parse(statusCalls[0].args.message).args, {
    targetRequestId: 'target-retired-0001',
    targetTaskSessionId: 'retired-task-1',
  });
});

test('仅原任务退出目录可回查，保留控制总线缺失和其他错误', async () => {
  // 2. control-bus 自身报 SESSION_NOT_IN_WORKSPACE 绝不递归回查
  const busMissingRuntime = receiptRuntime({
    taskReadError: () => new Error('SESSION_NOT_IN_WORKSPACE'),
  });
  await assert.rejects(
    new PhoneMcpBridge(busMissingRuntime, authority).call('request_result', {
      ...fixed, taskSessionId: 'control-bus', targetRequestId: 'target-bus-missing1',
    }),
    /SESSION_NOT_IN_WORKSPACE/u,
  );
  assert.equal(busMissingRuntime.calls.some(call => call.operation === 'remote_send_message'), false);

  // 3. 授权失败、连接断开、工作区缺失等非目录缺失错误必须保留原失败语义，绝不走 control-bus 回查
  for (const [label, errorCode] of [
    ['auth-revoked', 'DEVICE_REVOKED'],
    ['remote-authority', 'REMOTE_AUTHORITY_CHANGED'],
    ['transport-closed', 'TRANSPORT_CLOSED'],
    ['workspace-missing', 'WORKSPACE_NOT_FOUND'],
  ]) {
    const failRuntime = receiptRuntime({ taskReadError: new Error(errorCode) });
    await assert.rejects(
      new PhoneMcpBridge(failRuntime, authority).call('request_result', {
        ...fixed, taskSessionId: 'task-err', targetRequestId: 'target-fail-0000001',
      }),
      new RegExp(errorCode, 'u'),
      label,
    );
    assert.equal(failRuntime.calls.some(call => call.operation === 'remote_send_message'), false, label);
  }
});

test('任务退出目录时连接变更会抢先中断回查', async () => {
  // 4. 抛出 SESSION_NOT_IN_WORKSPACE 的同时若发生连接变更或授权失效，必须立刻按连接/授权错误失败，不得进入回查
  const racingRuntime = receiptRuntime({
    taskReadError: (args) => {
      if (args.sessionId === 'retired-race-1') {
        racingRuntime.setState({ connected: false, connectedTargetDeviceId: undefined });
        return new Error('SESSION_NOT_IN_WORKSPACE');
      }
      return undefined;
    },
    busStatusReply: () => { throw new Error('SHOULD_NOT_QUERY_BUS'); },
  });
  await assert.rejects(
    new PhoneMcpBridge(racingRuntime, authority).call('request_result', {
      ...fixed, taskSessionId: 'retired-race-1', targetRequestId: 'target-race-0000001',
    }),
    /BRIDGE_CONNECTION_CHANGED/u,
  );
  assert.equal(racingRuntime.calls.some(call => call.operation === 'remote_send_message'), false);
});

test('control-bus 查询未完成、失败或传输未知时，只返回查询自身状态', async () => {
  const fixedInput = { ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-bus-state0001' };
  const pendingRuntime = receiptRuntime();
  const pending = await new PhoneMcpBridge(pendingRuntime, authority).call('request_result', fixedInput);
  assert.equal(pending.query.state, 'accepted');

  const failure = { code: 'PERMISSION_DENIED', message: '查询无权访问回执。' };
  const failedRuntime = receiptRuntime({ busStatusReply: query => ({
    request_id: query.request_id,
    taskSessionId: 'control-bus',
    state: 'failed',
    execution: { status: 'not_started' },
    error: failure,
  }) });
  const failed = await new PhoneMcpBridge(failedRuntime, authority).call('request_result', fixedInput);
  assert.equal(failed.query.state, 'failed');
  assert.deepEqual(failed.query.error, failure);
  assert.deepEqual(failed.query.execution, { status: 'not_started' });

  const unknownRuntime = receiptRuntime();
  const run = unknownRuntime.runSessionTool;
  unknownRuntime.runSessionTool = async (operation, args) => {
    if (operation === 'remote_send_message' && args.sessionId === 'control-bus') {
      unknownRuntime.calls.push({ operation, args });
      return { status: 'unknown', operationId: args.operationId };
    }
    return run(operation, args);
  };
  const unknown = await new PhoneMcpBridge(unknownRuntime, authority).call('request_result', fixedInput);
  assert.equal(unknown.query.state, 'outcome_unknown');
  assert.equal(unknown.query.receipt.status, 'unknown');

  for (const [runtime, result] of [[pendingRuntime, pending], [failedRuntime, failed], [unknownRuntime, unknown]]) {
    const rpc = runtime.calls.find(call => call.operation === 'remote_send_message');
    assert.equal(result.request_id, fixedInput.targetRequestId);
    assert.equal(result.taskSessionId, fixedInput.taskSessionId);
    assert.equal(result.resultAvailable, false);
    assert.equal(Object.hasOwn(result, 'state'), false);
    assert.equal(Object.hasOwn(result, 'error'), false);
    assert.equal(result.query.taskSessionId, 'control-bus');
    assert.equal(result.query.request_id, rpc.args.operationId);
    assert.notEqual(result.query.request_id, result.request_id);
  }
});

test('控制总线已完成查询时返回原请求的失败结果', async () => {
  const fixedInput = { ...fixed, taskSessionId: 'task-1', targetRequestId: 'target-bus-state0001' };
  const matched = receiptRuntime({ busStatusReply: query => ({
    request_id: query.request_id,
    taskSessionId: 'control-bus',
    state: 'completed',
    result: { request_id: fixedInput.targetRequestId, taskSessionId: fixedInput.taskSessionId,
      state: 'failed', error: { code: 'EXECUTION_FAILED' } },
  }) });
  const result = await new PhoneMcpBridge(matched, authority).call('request_result', fixedInput);
  assert.equal(result.state, 'failed');
  assert.deepEqual(result.error, { code: 'EXECUTION_FAILED' });
  assert.equal(Object.hasOwn(result, 'query'), false);
});
