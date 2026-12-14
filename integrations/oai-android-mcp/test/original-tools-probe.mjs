// 固定上游原工具互通验证：仅系统采集器为替身，真实门面、Session 工具和文件解析不改写。
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createInterface } from 'node:readline';
import { upstreamModules } from '../../../tools/remote-interop/upstream-modules.mjs';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { mkdtemp } from 'node:fs/promises';
import { homedir, tmpdir } from 'node:os';
import { delimiter, join, resolve } from 'node:path';
import { PhoneMcpBridge } from '../src/bridge.mjs';
import { installPhoneToolConnectionGuard, runPhoneSessionTool, selectedPhoneToolConnection } from '../src/phone-tool-connection.mjs';
const root = resolve(process.argv[2] ?? '.');
// 直接执行技能中以工具名标记的 JSON，只替换本次探针产生的标识符和产物路径。
const skill = readFileSync(join(root, 'integrations/skills/oai-phone-control/SKILL.md'), 'utf8');
const examples = new Map();
for (const [, label, body] of skill.matchAll(/```json (remote_\w+(?: [\w.]+)?)\r?\n([^`]+)```/gu)) {
  assert.ok(!examples.has(label), `技能中的 JSON 示例标识重复 ${label}`);
  examples.set(label, body);
}
function runSkillTool(name, variables, op) {
  const label = op ? `${name} ${op}` : name;
  const example = examples.get(label);
  assert.ok(example, `技能缺少 ${label} 的 JSON 示例`);
  const values = { HOST_ID: target.hostId, ...variables };
  const json = example.replace(/<([A-Z_]+)>/gu, (_, key) => {
    assert.ok(values[key], `技能示例存在未绑定字段 ${key}`);
    return values[key];
  });
  const input = JSON.parse(json);
  if (op) assert.deepEqual(JSON.parse(input.message), { request_id: variables.REQUEST_ID, op, args: {} });
  return tools.run(name, input, signal);
}

async function readSkillReceipt(sessionId, requestId) {
  const history = await runSkillTool('remote_read_session', { TASK_SESSION_ID: sessionId });
  assert.equal(history.sessionId, sessionId);
  assert.equal(history.status, 'idle');
  for (const record of history.records) {
    if (record.type !== 'assistant/message' || record.truncated) continue;
    const { content } = JSON.parse(record.json).event.data.message;
    const receipt = JSON.parse(content.find(block => block.type === 'text').text);
    if (receipt.request_id === requestId && receipt.taskSessionId === sessionId) return { history, record, receipt };
  }
  assert.fail(`技能首次读取的 ${history.records.length} 条记录中缺少原会话请求 ${requestId} 的完整回执`);
}
assert.ok(process.env.JAVA_HOME, '互通探针需要 JAVA_HOME 指向 JDK 21');
const probeHome = await mkdtemp(join(tmpdir(), 'oai-phone-tools-probe-'));
const { load } = await upstreamModules(probeHome);
const { RemoteSessionTools } = await load('packages/plugin/src/remote-session-tools.ts');
const cacheRoot=join(process.env.GRADLE_USER_HOME ?? join(homedir(), '.gradle'),'caches/modules-2/files-2.1');
const jar=(pkg,ver)=>{const base=join(cacheRoot,pkg,ver);for(const h of readdirSync(base)){for(const f of readdirSync(join(base,h))){if(f.endsWith('.jar'))return join(base,h,f)}}throw Error(`互通探针缺少运行依赖：${pkg}/${ver}`)};
// AGP 9 内建 Kotlin 分别为测试和生产变体输出字节码，禁止回退到旧插件留下的类。
const kotlinClasses = (module, variant, task) =>
  join(root, 'apps/android', module, 'build/intermediates/built_in_kotlinc', variant, task, 'classes');
const classRoots = [
  kotlinClasses('gateway-client', 'debugUnitTest', 'compileDebugUnitTestKotlin'),
  kotlinClasses('gateway-client', 'debug', 'compileDebugKotlin'),
  kotlinClasses('control-ports', 'debug', 'compileDebugKotlin'),
];
for (const [index, path] of [
 [0, 'com/openandroidintelligence/gateway/remote/facade/PhoneVirtualHostProbe.class'],
 [1, 'com/openandroidintelligence/gateway/remote/facade/PhoneControlBus.class'],
 [2, 'com/openandroidintelligence/control/remote/ControlRequestMetadata.class'],
]) assert.ok(existsSync(join(classRoots[index], path)), `互通探针缺少 JVM 类：${path}；请运行 npm run test:phone-mcp:interop`);
const cp=[...classRoots,jar('org.jetbrains.kotlin/kotlin-stdlib','2.2.10'),jar('org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm','1.9.0')].join(delimiter);
const child=spawn(join(process.env.JAVA_HOME,'bin/java'),['-cp',cp,'com.openandroidintelligence.gateway.remote.facade.PhoneVirtualHostProbe'],{stdio:['pipe','pipe','inherit']});
const pending=[];
let childFailure;
const fail = error => { childFailure = error; for (const waiting of pending.splice(0)) waiting.reject(error); };
child.once('error', fail);
child.once('exit', (code, signal) => fail(Error(`手机 JVM 探针提前退出：${code ?? signal}`)));
child.stdin.on('error', fail);
const deadline = setTimeout(() => { fail(Error('手机互通探针超过 30 秒')); child.kill(); }, 30_000);
const lines=createInterface({input:child.stdout});
lines.on('line',line=>{
 try { const value=JSON.parse(line);if(value.event){for(const fn of listeners)fn(value);}else pending.shift()?.resolve(value.response); }
 catch (error) { fail(error); child.kill(); }
});
const route=(method,params)=>new Promise((resolveResponse,rejectResponse)=>{
 if (childFailure) { rejectResponse(childFailure); return; }
 const timeout = setTimeout(() => { fail(Error(`手机 RPC 响应超时：${method}`)); child.kill(); }, 10_000);
 pending.push({ resolve: value => { clearTimeout(timeout); resolveResponse(value); }, reject: error => { clearTimeout(timeout); rejectResponse(error); } });
 child.stdin.write(JSON.stringify({method,params})+'\n');
});
const listeners=new Set();
const client={onEvent(fn){listeners.add(fn);return()=>listeners.delete(fn)},onClose(){return()=>{}},rpc:route};
const remote={client,features:{remoteGateway:true}};
const signal=new AbortController().signal;const target={hostId:'probe-phone',backend:'harness',workspaceId:'phone-capabilities'};
const tools = new RemoteSessionTools(async (host, active, query) => {
  assert.equal(host, target.hostId, '原生工具必须连接本次选定的手机');
  return query(remote, active);
});
try{
 const listing=await tools.run('remote_list_sessions',target,signal);assert.ok(listing.sessions.some(x=>x.sessionId==='control-bus'));
 // 本地采集器只提供空目录，验证总线回执归属及结构，不假定真机能力。
 const capabilitiesId = 'native-capabilities-0001';
 const preflight = await runSkillTool('remote_send_message', { REQUEST_ID: capabilitiesId }, 'phone.capabilities');
 assert.equal(preflight.status, 'accepted');
 assert.equal(preflight.operationId, capabilitiesId);
 const { receipt: capabilities } = await readSkillReceipt('control-bus', capabilitiesId);
 assert.equal(capabilities.state, 'completed');
 assert.equal(capabilities.execution.status, 'succeeded');
 assert.deepEqual(capabilities.result, {});
 const created = await runSkillTool('remote_create_session', { CREATE_OP_ID: 'create-task-00000001' });
 assert.equal(created.status, 'accepted');
 const sessionId = created.sessionId;
 assert.ok(sessionId && sessionId !== 'control-bus', '手机任务应有独立会话');
 const second = await runSkillTool('remote_create_session', { CREATE_OP_ID: 'create-task-00000002' });
 assert.equal(second.status, 'accepted');
 assert.ok(second.sessionId && second.sessionId !== 'control-bus', '第二次创建也应得到独立会话');
 assert.notEqual(second.sessionId, sessionId);
 const treeId='native-tree-00000001';
 const sent=await tools.run('remote_send_message',{...target,sessionId,operationId:treeId,message:JSON.stringify({request_id:treeId,op:'ui.dump_tree',args:{}})},signal);assert.equal(sent.status,'accepted');
 const waited=await tools.run('remote_wait_sessions',{targets:[{...target,sessionId}],timeoutMs:1000},signal);assert.equal(waited.sessions[0].status,'idle');
 const { history, receipt: tree } = await readSkillReceipt(sessionId, treeId);
 assert.equal(tree.result.snapshotId, 'probe-snapshot');
 const downloaded=await tools.run('remote_download_file',{...target,sessionId,path:'artifacts/probe-artifact'},signal);assert.equal(downloaded.status,'downloaded');assert.equal(downloaded.bytes,18);
 assert.equal(readFileSync(downloaded.localPath).length,18);
 const oversizedId='native-oversized-0001';
 const sentLong=await tools.run('remote_send_message',{...target,sessionId:second.sessionId,operationId:oversizedId,message:JSON.stringify({request_id:oversizedId,op:'ui.dump_tree',args:{text:'oversized-receipt-probe'}})},signal);assert.equal(sentLong.status,'accepted');
 const waitedLong=await tools.run('remote_wait_sessions',{targets:[{...target,sessionId:second.sessionId}],timeoutMs:1000},signal);assert.equal(waitedLong.sessions[0].status,'idle');
 const { record: summaryRecord, receipt } = await readSkillReceipt(second.sessionId, oversizedId);
 assert.equal(summaryRecord.truncated,false,'手机端 16,000 UTF-16 预算转产物后，历史摘要不得被上游截断');
 assert.ok(summaryRecord.json.length<=16000,'历史摘要记录必须在 16,000 UTF-16 单元预算内');
 assert.equal(receipt.request_id,oversizedId);
 assert.equal(receipt.taskSessionId,second.sessionId);
 assert.equal(receipt.state,'completed');
 assert.equal(receipt.execution.status, 'succeeded');
 assert.equal(receipt.resultAvailable,true);
 const artifactRef=receipt?.resultArtifact;
 assert.ok(artifactRef?.path,'终态摘要必须引用同任务完整结果 artifact');
 assert.equal(artifactRef.path,`artifacts/result-${oversizedId}`);
 assert.match(artifactRef.version,/^sha256:[0-9a-f]{64}$/u,'结果 artifact 版本必须为完整 SHA-256');
 const artifact = await runSkillTool('remote_download_file', { TASK_SESSION_ID: second.sessionId, ARTIFACT_PATH: artifactRef.path });
 assert.equal(artifact.status,'downloaded');assert.equal(artifact.bytes,artifactRef.bytes);assert.ok(artifact.bytes>16000,'完整结果 artifact 必须比上游历史记录预算更长');
 const artifactBytes=readFileSync(artifact.localPath);assert.equal(artifactBytes.length,artifactRef.bytes);
 const artifactSha256=createHash('sha256').update(artifactBytes).digest('hex');
 assert.equal(`sha256:${artifactSha256}`,artifactRef.version,'下载产物字节哈希必须与摘要 version 一致');
 const fullReceipt=JSON.parse(artifactBytes.toString('utf8'));
 assert.equal(fullReceipt.request_id,oversizedId);
 assert.equal(fullReceipt.taskSessionId,second.sessionId);
 assert.equal(fullReceipt.state, 'completed');
 assert.equal(fullReceipt.execution.status, 'succeeded');
 assert.equal(fullReceipt.result.snapshotId,'probe-oversized-snapshot');
 assert.equal(fullReceipt.result.payload.length,20000);
 // 覆盖旧 12,000 字符正文阈值盲区：正文约 7,100 字符（<12,000），但整条 Session V3 序列化记录 >16,000 UTF-16 单元，必须同样转产物且不被截断。
 const blindSpotId='native-blindspot-0001';
 const sentBlind=await tools.run('remote_send_message',{...target,sessionId:second.sessionId,operationId:blindSpotId,message:JSON.stringify({request_id:blindSpotId,op:'plugin.invoke',args:{pluginId:'org.openandroidintelligence.probe',capabilityId:'org.openandroidintelligence.probe.receipt@1.0.0',method:'oversized',params:{repeat:7000}}})},signal);assert.equal(sentBlind.status,'accepted');
 const waitedBlind=await tools.run('remote_wait_sessions',{targets:[{...target,sessionId:second.sessionId}],timeoutMs:1000},signal);assert.equal(waitedBlind.sessions[0].status,'idle');
 const blindHistory=await tools.run('remote_read_session',{...target,sessionId:second.sessionId,maxMessages:50},signal);assert.equal(blindHistory.status,'idle');
 const blindRecord=blindHistory.records.find(r=>r.type==='assistant/message'&&r.json.includes(blindSpotId));assert.ok(blindRecord,'旧阈值盲区回执必须保留完整摘要');
 assert.equal(blindRecord.truncated,false,'旧阈值盲区回执不得被上游截断');
 assert.ok(blindRecord.json.length<=16000);
 const blindReceipt=JSON.parse(JSON.parse(blindRecord.json).event.data.message.content.find(b=>b.type==='text').text);
 assert.ok(blindReceipt?.resultArtifact?.path,'旧阈值盲区回执必须转入同任务 resultArtifact');
 const blindArtifact=await tools.run('remote_download_file',{...target,sessionId:second.sessionId,path:blindReceipt.resultArtifact.path},signal);assert.equal(blindArtifact.status,'downloaded');assert.equal(blindArtifact.bytes,blindReceipt.resultArtifact.bytes);
 const blindBytes=readFileSync(blindArtifact.localPath);assert.equal(blindBytes.length,blindReceipt.resultArtifact.bytes);
 assert.equal(`sha256:${createHash('sha256').update(blindBytes).digest('hex')}`,blindReceipt.resultArtifact.version);
 assert.equal(JSON.parse(blindBytes.toString('utf8')).result.payload.length,7000);
 const statusId='native-status-0000001';
 const sentStatus=await tools.run('remote_send_message',{...target,sessionId:'control-bus',operationId:statusId,message:JSON.stringify({request_id:statusId,op:'request.status',args:{targetRequestId:oversizedId,targetTaskSessionId:second.sessionId}})},signal);assert.equal(sentStatus.status,'accepted');
 const { receipt: statusEnvelope } = await readSkillReceipt('control-bus', statusId);
 assert.equal(statusEnvelope.request_id,statusId);
 assert.equal(statusEnvelope.taskSessionId,'control-bus');
 assert.equal(statusEnvelope.state,'completed');
 assert.equal(statusEnvelope.result.request_id,oversizedId);
 assert.equal(statusEnvelope.result.taskSessionId,second.sessionId);
 assert.equal(statusEnvelope.result.state,'completed');
 assert.equal(statusEnvelope.result.resultAvailable,true);

 // 原会话已有其他回执时，按信封标识刷新并读取本次单步读屏结果。
 const busTreeId = 'native-bus-tree-0001';
 const busSent = await runSkillTool('remote_send_message', { REQUEST_ID: busTreeId }, 'ui.dump_tree');
 assert.equal(busSent.status, 'accepted');
 assert.equal(busSent.operationId, busTreeId);
 const busWaited = await runSkillTool('remote_wait_sessions', { TASK_SESSION_ID: 'control-bus' });
 assert.equal(busWaited.sessions[0].status, 'idle');
 const { receipt: busTree } = await readSkillReceipt('control-bus', busTreeId);
 assert.equal(busTree.state, 'completed');
 assert.equal(busTree.execution.status, 'succeeded');
 assert.equal(busTree.result.snapshotId, 'probe-snapshot');

 const approvalTask = await tools.run('remote_create_session', { ...target, operationId: 'create-approval-task' }, signal);
 assert.equal(approvalTask.status, 'accepted');
 const binding = { ...target, taskSessionId: approvalTask.sessionId };
 const session = { ...target, sessionId: approvalTask.sessionId };
 const awaitingId = 'probe-approval-awaiting';
 const queuedId = 'probe-approval-queued';
 const bridge = new PhoneMcpBridge({
   status: () => ({ connected: true, connectedTargetDeviceId: target.hostId, recoveryGeneration: 0 }),
   discoverToolWorkspaces: async () => ({ workspaces: [target] }),
   runSessionTool: (operation, args, active) => tools.run(operation, args, active),
 }, { snapshot: async () => 'probe-epoch' });
 const sentForApproval = await tools.run('remote_send_message', {
   ...session, operationId: awaitingId,
   message: JSON.stringify({ request_id: awaitingId, op: 'ui.dump_tree', args: { text: 'local-approval-probe' } }),
 }, signal);
 assert.equal(sentForApproval.status, 'accepted');
 const waiting = await tools.run('remote_wait_sessions', { targets: [session], timeoutMs: 1000 }, signal);
 assert.equal(waiting.sessions[0].status, 'needs_user_input');
 const queued = await bridge.call('start', {
   ...binding, request: { request_id: queuedId, op: 'ui.dump_tree', args: {} },
 }, signal);
 assert.equal(queued.state, 'accepted');
 assert.equal(queued.request_id, queuedId);
 assert.equal((await bridge.call('request_result', { ...binding, targetRequestId: awaitingId }, signal)).state, 'awaiting_confirmation');
 await bridge.call('cancel', { ...binding, request_id: 'probe-approval-cancel', targetRequestId: awaitingId }, signal);
 const drained = await tools.run('remote_wait_sessions', { targets: [session], timeoutMs: 1000 }, signal);
 assert.equal(drained.sessions[0].status, 'idle');
 assert.equal((await bridge.call('request_result', { ...binding, targetRequestId: awaitingId }, signal)).state, 'cancelled');
 assert.equal((await bridge.call('request_result', { ...binding, targetRequestId: queuedId }, signal)).state, 'completed');
 bridge.close();

 // 用未修改的固定版工具及真实门面复现两处换线时序。只替换所选连接对象，不触发设备操作。
 let selected;
 let beforeCatalog;
 let wireWrites = 0;
 const select = () => {
   selected = { target: { deviceId: target.hostId }, features: remote.features, client: {
     ...client,
     async rpc(method, params) {
       if (method === 'harness.remote.call' && params.endpoint === 'session/create') wireWrites++;
       return client.rpc(method, params);
     },
   } };
 };
 const nativeRuntime = {
   activeRemote: () => selected,
   async withToolRemote(_hostId, active, query) {
     const origin = selected;
     const result = await query(origin, active);
     if (selected !== origin) throw new Error('CANCELLED');
     return result;
   },
   runSessionTool: (operation, args, active) => guardedTools.run(operation, args, active),
 };
 const guardedTools = new RemoteSessionTools(
   (hostId, active, query) => nativeRuntime.withToolRemote(hostId, active, async (carrier, verified) => {
     // 目录回复后，Tool 尚未执行真实载体写入。
     const wrapped = { ...carrier, client: { ...carrier.client, onEvent(handler) {
       return carrier.client.onEvent(event => {
         beforeCatalog?.();
         beforeCatalog = undefined;
         handler(event);
       });
     } } };
     return query(wrapped, verified);
   }),
 );
 const release = installPhoneToolConnectionGuard(nativeRuntime);
 try {
   for (const point of ['entry', 'catalog']) {
     select();
     const operationId = `probe-switch-${point}-0001`;
     const args = { ...target, operationId };
     const expected = selectedPhoneToolConnection(nativeRuntime);
     if (point === 'entry') select();
     else beforeCatalog = select;
     const receipt = await runPhoneSessionTool(nativeRuntime, 'remote_create_session', args, signal, { expectedConnection: expected });
     assert.equal(receipt.dispatched, false);
     assert.equal(receipt.error.code, 'PHONE_TARGET_CONNECTION_CHANGED');
     assert.equal(beforeCatalog, undefined);
     assert.deepEqual(await nativeRuntime.runSessionTool('remote_get_operation', { operationId }, signal), receipt);
     assert.deepEqual(await nativeRuntime.runSessionTool('remote_create_session', args, signal), receipt);
   }
   assert.equal(wireWrites, 0);
 } finally { release(); }

 console.log(JSON.stringify({nativeTools:'PASS',connectionFence:'PASS',sessionId,secondSessionId:second.sessionId,records:history.records.length,summaryRecordLength:summaryRecord.json.length,download:downloaded,artifact:{bytes:artifact.bytes,sha256:artifactSha256}}));
}finally{clearTimeout(deadline);lines.close();child.stdin.end();child.kill();}
