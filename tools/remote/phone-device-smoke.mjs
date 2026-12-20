// 仅供已绑定的真机验收。每次请求走仓库中的原始 Skill，永不重放动作，也不自动授权。
import { lstatSync, mkdtempSync, readFileSync, realpathSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { isAbsolute, join, relative, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { crc32, inflateSync } from 'node:zlib';
import { runPhone } from '../../integrations/skills/oai-phone-control/scripts/phone.mjs';

const settings = 'com.android.settings';
const appWindow = 1;
// 与 Android ScreenTreeReader 的语义节点、遍历次数和深度上限一致。
const maxNodes = 512;
const maxVisited = 2048;
const maxDepth = 32;
const queryTypes = [
  ['notifications.query', 'notification', 'notifications'],
  ['sms.query', 'sms', 'readSms'],
  ['call_log.query', 'call', 'readCallLog'],
];
const modes = new Set(['manual', 'read_only', 'automatic']);
const states = new Set(['completed', 'failed', 'denied', 'awaiting_confirmation', 'running', 'outcome_unknown', 'cancelled', 'not_dispatched']);
// 手机端已明确限制操作时，保留原因并结束本轮验收，后续步骤不再发起请求。
const stopReasons = new Set([
  'LOCAL_CONTROL_PAUSED', 'PHONE_BACKGROUND_DISABLED', 'SCREEN_DEVICE_LOCKED', 'LOCAL_EMERGENCY_STOP',
]);
const safeErrors = new Set([
  ...stopReasons,
  'PHONE_TIMEOUT', 'PORT_BUSY', 'INTERRUPTED', 'PHONE_STATUS_REQUIRED', 'DEVICE_MISMATCH',
  'PHONE_REBIND_REQUIRED', 'PHONE_REAUTHORIZATION_REQUIRED', 'PHONE_CONTROL_DISABLED',
  'LOCAL_CAPABILITY_DISABLED', 'LOCAL_READ_ONLY',
  'LOCAL_AUTHORIZATION_CHANGED', 'LOCAL_USER_REJECTED', 'SYSTEM_PERMISSION_REVOKED',
  'ACCESSIBILITY_SERVICE_UNAVAILABLE', 'NOTIFICATION_LISTENER_UNAVAILABLE',
  'NOTIFICATION_ACCESS_REQUIRED', 'READ_SMS_REQUIRED', 'READ_CALL_LOG_REQUIRED',
  'SNAPSHOT_STALE', 'SCREEN_REDACTION_UNPROVABLE', 'SCREEN_LOCAL_UI_CHANGED',
  'SCREEN_WINDOW_UNAVAILABLE', 'SCREEN_CAPTURE_STALE_FRAME', 'SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED',
  'SCREEN_TARGET_NOT_SCROLLABLE', 'SCREEN_STATE_UNAVAILABLE', 'SCREEN_LOCAL_UI_LAYOUT_TIMEOUT',
]);

// 只允许预定义的字段进入报告。错误、节点或短信中出现的任意额外文字不能写到终端。
class CheckFailure extends Error {
  constructor(reason, verdict = 'FAILED', state) {
    super(reason);
    this.record = { verdict, reason, state };
  }
}

function requireFact(condition, reason, verdict) {
  if (!condition) throw new CheckFailure(reason, verdict);
}

function failureRecord(error) {
  if (error instanceof CheckFailure) return error.record;
  const reason = safeErrors.has(error?.message) ? error.message : 'CHECK_FAILED';
  return { verdict: 'FAILED', reason };
}

function completed(reply) {
  const state = states.has(reply?.state) ? reply.state : 'invalid';
  if (state === 'completed') return reply;
  const reason = safeErrors.has(reply?.error) ? reply.error : 'ACTION_NOT_COMPLETED';
  // 已派发后才暂停时结果仍不确定，保留失败状态，不以权限阻断掩盖。
  const blocked = ['denied', 'awaiting_confirmation', 'cancelled'].includes(state) ||
    (state === 'failed' && (stopReasons.has(reason) ||
      ['SCREEN_REDACTION_UNPROVABLE', 'SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED'].includes(reason)));
  throw new CheckFailure(reason, blocked ? 'BLOCKED' : 'FAILED', state);
}

function boolean(value) {
  requireFact(typeof value === 'boolean', 'INVALID_STATUS');
  return value;
}

function statusFields(result) {
  const permissions = {};
  for (const key of ['accessibility', 'notifications', 'readSms', 'sendSms', 'readPhoneState', 'readCallLog']) {
    permissions[key] = boolean(result?.permissions?.[key]);
  }
  const policies = {};
  for (const key of ['screen', 'notification', 'sms', 'call']) {
    const entry = result?.policies?.[key];
    requireFact(modes.has(entry?.mode), 'INVALID_STATUS');
    policies[key] = { enabled: boolean(entry.enabled), mode: entry.mode };
  }
  return { locked: boolean(result.locked), emergencyStopped: boolean(result.emergencyStopped), permissions, policies };
}

function allowed(status, policy, permission) {
  requireFact(status, 'STATUS_UNAVAILABLE', 'BLOCKED');
  if (policy === 'screen') requireFact(!status.locked, 'SCREEN_DEVICE_LOCKED', 'BLOCKED');
  requireFact(!status.emergencyStopped, 'LOCAL_EMERGENCY_STOP', 'BLOCKED');
  requireFact(status.policies[policy].enabled, 'LOCAL_CAPABILITY_DISABLED', 'BLOCKED');
  requireFact(status.permissions[permission], 'PERMISSION_UNAVAILABLE', 'BLOCKED');
}

function validNodeId(nodeId, windowId) {
  const prefix = 'w' + windowId + ':';
  if (!Number.isInteger(windowId) || typeof nodeId !== 'string' || !nodeId.startsWith(prefix)) return false;
  const [root, ...indices] = nodeId.slice(prefix.length).split('.', maxDepth + 2);
  if (root !== '0' || indices.length > maxDepth) return false;
  // 根占一次。到第 i 个子节点前，至少已尝试其 i 个兄弟节点，空子节点也计入遍历次数。
  let visits = 1;
  for (const index of indices) {
    if (!/^(?:0|[1-9]\d*)$/.test(index)) return false;
    visits += Number(index) + 1;
    if (visits > maxVisited) return false;
  }
  return true;
}

function checkNodeIds(nodes) {
  const ids = new Set();
  for (const node of nodes) {
    requireFact(validNodeId(node?.nodeId, node?.windowId) && !ids.has(node.nodeId), 'INVALID_NODE_ID');
    ids.add(node.nodeId);
  }
}

function treeFields(tree, masked = false) {
  requireFact(typeof tree?.snapshotId === 'string' && tree.snapshotId.length > 0, 'SNAPSHOT_UNAVAILABLE');
  requireFact(Array.isArray(tree.nodes) && (tree.nodes.length > 0 || masked), 'EMPTY_TREE');
  requireFact(typeof tree.truncated === 'boolean' && tree.nodes.length <= maxNodes, 'INVALID_TREE');
  checkNodeIds(tree.nodes);
  return { count: tree.nodes.length, truncated: tree.truncated };
}

// 截图只留在系统临时目录的私有回收区，不向终端输出任何路径或图片内容。
function privateScratch() {
  const root = realpathSync(fileURLToPath(new URL('../../', import.meta.url)));
  const temp = realpathSync(tmpdir());
  const rel = relative(root, temp);
  requireFact(rel === '..' || rel.startsWith('..' + sep) || isAbsolute(rel), 'UNSAFE_TEMP_DIRECTORY');
  return mkdtempSync(join(temp, 'oai-phone-smoke-trash-'));
}

function imageBytes(path, scratch) {
  requireFact(typeof path === 'string', 'MISSING_IMAGE');
  const rel = relative(scratch, realpathSync(path));
  requireFact(rel.split(sep).length === 2 && !rel.startsWith('..') && !isAbsolute(rel), 'UNSAFE_IMAGE');
  const file = lstatSync(path);
  requireFact(file.isFile() && file.nlink === 1, 'UNSAFE_IMAGE');
  if (process.platform !== 'win32') requireFact(!(file.mode & 0o077), 'UNSAFE_IMAGE');
  return readFileSync(path);
}

function pngChunks(data) {
  requireFact(data.subarray(0, 8).equals(Buffer.from('89504e470d0a1a0a', 'hex')), 'INVALID_PNG');
  const chunks = [];
  for (let start = 8; start < data.length;) {
    const end = start + 8 + data.readUInt32BE(start);
    requireFact(end + 4 <= data.length, 'INVALID_PNG');
    requireFact(crc32(data.subarray(start + 4, end)) === data.readUInt32BE(end), 'INVALID_PNG');
    const type = data.toString('latin1', start + 4, start + 8);
    if (type === 'IEND') requireFact(end + 4 === data.length && end === start + 8, 'INVALID_PNG');
    chunks.push({ type, data: data.subarray(start + 8, end) });
    start = end + 4;
  }
  requireFact(chunks[0]?.type === 'IHDR' && chunks.at(-1)?.type === 'IEND', 'INVALID_PNG');
  return chunks;
}

function imageFields(data) {
  const chunks = pngChunks(data);
  const header = chunks[0].data;
  requireFact(header.length === 13 && header[8] === 8 && header[12] === 0, 'INVALID_PNG');
  const width = header.readUInt32BE(0);
  const height = header.readUInt32BE(4);
  const channels = { 2: 3, 6: 4 }[header[9]];
  const size = (1 + width * channels) * height;
  requireFact(width > 0 && height > 0 && size <= 128 * 1024 * 1024, 'INVALID_PNG');
  const stream = Buffer.concat(chunks.filter(chunk => chunk.type === 'IDAT').map(chunk => chunk.data));
  const pixels = inflateSync(stream, { maxOutputLength: size });
  requireFact(pixels.length === size, 'INVALID_PNG');
  return { width, height, bytes: data.length };
}

function markable(node, windowId) {
  return node.windowId === windowId && node.enabled && !node.password &&
    (node.clickable || node.longClickable || node.editable || node.scrollable);
}

// 手机先遮蔽、标号，再按回执字节上限导出节点。标号可以指向未导出的尾部，不能多于省略的数量。
function checkMapping(result, omitted) {
  const exported = new Map(result.nodes.map(node => [node.nodeId, node]));
  const referenced = new Set();
  let missing = 0;
  for (const [index, { label, nodeId }] of result.mapping.entries()) {
    requireFact(label === index + 1 && !referenced.has(nodeId), 'INVALID_MAPPING');
    requireFact(validNodeId(nodeId, result.activeWindowId), 'INVALID_MAPPING');
    referenced.add(nodeId);
    const node = exported.get(nodeId);
    if (node) requireFact(markable(node, result.activeWindowId), 'INVALID_MAPPING');
    else missing++;
  }
  requireFact(missing <= omitted, 'INVALID_MAPPING');
}

function semanticFields(result, annotate) {
  const total = result?.semanticNodeCount;
  const fields = treeFields(result, result?.truncated === true && total === 0);
  requireFact(result.annotated === annotate && Array.isArray(result.mapping), 'INVALID_ANNOTATION');
  requireFact(Number.isInteger(total) && total <= maxNodes, 'INVALID_MAPPING');
  requireFact(fields.truncated ? total >= fields.count : total === fields.count, 'INVALID_MAPPING');
  return { ...fields, semanticNodeCount: total };
}

function captureFields(reply, scratch, annotate) {
  const { result, imagePath } = reply;
  const fields = semanticFields(result, annotate);
  const total = fields.semanticNodeCount;
  requireFact(result.markedNodeCount === result.mapping.length && result.mapping.length <= total, 'INVALID_MAPPING');
  if (!annotate) requireFact(!result.mapping.length, 'UNEXPECTED_ANNOTATION');
  checkMapping(result, total - fields.count);
  const image = imageFields(imageBytes(imagePath, scratch));
  const window = result.windows?.find(item => item.id === result.activeWindowId);
  requireFact(matchesGeometry(image, result, window?.bounds), 'IMAGE_GEOMETRY_MISMATCH');
  return { ...image, ...fields, annotated: annotate, marked: result.mapping.length };
}

function matchesGeometry(image, tree, bounds) {
  const display = tree.display ?? {};
  const full = tree.imageOffsetX === 0 && tree.imageOffsetY === 0 &&
    display.widthPixels === image.width && display.heightPixels === image.height;
  return full || (bounds && bounds.left === tree.imageOffsetX && bounds.top === tree.imageOffsetY &&
    bounds.right - bounds.left === image.width && bounds.bottom - bounds.top === image.height);
}

function sensitiveNode(node) {
  if (node.password || (node.editable && node.focused)) return true;
  return /:id\/(?:button[123]$|alertTitle|permission_(?:allow|deny)|confirm_|keyguard|biometric|password_entry)/i.test(node.resourceId);
}

function activeNodes(tree) {
  requireFact(Number.isInteger(tree.activeWindowId) && Array.isArray(tree.windows), 'NO_ACTIVE_WINDOW', 'BLOCKED');
  const active = tree.windows.filter(item => item.active || item.focused);
  requireFact(active.length === 1 && active[0].type === appWindow && active[0].id === tree.activeWindowId &&
    active[0].active && active[0].focused,
    'UNSAFE_FOREGROUND', 'BLOCKED');
  const nodes = tree.nodes.filter(item => item.windowId === tree.activeWindowId);
  requireFact(nodes.length > 0 && !nodes.some(sensitiveNode), 'SENSITIVE_SCREEN', 'BLOCKED');
  return nodes;
}

// 同一个列表项在可见区域内可能复用不同节点路径。按唯一名称匹配，位置只在当前验收内使用。
function listEvidence(content, list) {
  const rows = new Map();
  const names = new Map();
  for (const node of content) {
    const name = node.text || node.description;
    const offset = node.bounds?.top - list.bounds?.top;
    if (!name || !Number.isFinite(offset)) continue;
    const key = JSON.stringify([node.resourceId, name]);
    rows.set(key, rows.has(key) ? null : offset);
    const child = node.nodeId.slice(list.nodeId.length + 1).split('.')[0];
    names.set(name, names.has(name) ? null : list.nodeId + '.' + child);
  }
  const direct = content.filter(n => n.parentId === list.nodeId && validBounds(n.bounds));
  const tops = new Map(direct.map(n => [n.nodeId, n.bounds.top]));
  const anchors = [...names].filter(([, id]) => tops.has(id)).map(([name, id]) => [name, tops.get(id)]);
  const layout = JSON.stringify(direct.map(n => [n.bounds.top, n.bounds.bottom]));
  const multiple = new Set(anchors.map(([, top]) => top)).size > 1;
  const page = multiple && JSON.stringify([list.bounds, layout, anchors]);
  return { rows, names: new Set(anchors.map(([name]) => name)), layout, page };
}

// 整页切换没有共同名称时，须有多行可辨认且行布局发生变化，文字刷新本身不算滚动。
function replacedPage(before, after) {
  return before.page && after.page && validBounds(before.window) && validBounds(before.bounds) &&
    JSON.stringify(before.bounds) === JSON.stringify(after.bounds) && before.layout !== after.layout &&
    [...before.names].every(name => !after.names.has(name));
}

function validBounds(bounds) {
  return bounds && [bounds.left, bounds.top, bounds.right, bounds.bottom].every(Number.isFinite) &&
    bounds.left < bounds.right && bounds.top < bounds.bottom;
}

// 标题折叠时列表上沿上移，展开时下移。应用窗、左右边和下沿固定，才可用列表高度变化核实方向。
function headerScrolled(before, after, direction) {
  const a = before.bounds;
  const b = after.bounds;
  if (!validBounds(before.window) || !validBounds(a) || !validBounds(b)) return false;
  if (a.left !== b.left || a.right !== b.right || a.bottom !== b.bottom) return false;
  return direction === 'forward' ? b.top < a.top : b.top > a.top;
}

// 常规滚动核对同一项的相对位置，排除文字刷新与整窗平移。
function observedScroll(before, after, direction) {
  if (headerScrolled(before, after, direction)) return true;
  let moved = false;
  for (const [key, start] of before.rows) {
    const end = after.rows.get(key);
    if (start == null || end == null || start === end) continue;
    if (direction === 'forward' ? end > start : end < start) return false;
    moved = true;
  }
  return moved;
}

// 只对可辨识的设置首页列表调用无障碍滚动。每次从当前活动窗口重新获取目标。
function settingsList(tree, previous) {
  requireFact(tree.foregroundPackage === settings, 'NOT_SETTINGS', 'BLOCKED');
  const nodes = activeNodes(tree);
  const candidates = nodes.filter(n => n.scrollable && n.enabled && !n.editable &&
    /(?:RecyclerView|ListView|ScrollView)$/.test(n.className));
  requireFact(candidates.length === 1 && typeof candidates[0].nodeId === 'string', 'NO_UNIQUE_LIST', 'BLOCKED');
  const list = candidates[0];
  const window = tree.windows.find(item => item.id === tree.activeWindowId).bounds;
  const identity = JSON.stringify([tree.activeWindowId, window, tree.display, list.className, list.resourceId || list.nodeId]);
  if (previous) requireFact(identity === previous.identity, 'PAGE_CHANGED', 'BLOCKED');
  const home = nodes.some(n => /:id\/(?:homepage|top_level)/i.test(n.resourceId)) ||
    nodes.some(n => /^(设置|設定|設置|Settings)$/i.test(n.text));
  requireFact(home, 'SETTINGS_HOME_UNVERIFIED', 'BLOCKED');
  const content = nodes.filter(n => n.nodeId?.startsWith(list.nodeId + '.'));
  requireFact(content.length, 'LIST_CONTENT_UNAVAILABLE', 'BLOCKED');
  return { identity, nodeId: list.nodeId, bounds: list.bounds, window, ...listEvidence(content, list) };
}

async function observe(invoke) {
  const tree = (await invoke('ui.dump_tree', { maxNodes, maxDepth })).result;
  treeFields(tree);
  return tree;
}

// 每次动作都先复核授权和锁屏，然后立即读取独立快照。不沿用截图或上一步的回执。
async function freshTree(invoke, control) {
  const status = statusFields((await invoke('phone.status')).result);
  allowed(status, 'screen', 'accessibility');
  if (control) requireFact(status.policies.screen.mode === 'automatic', 'AUTOMATIC_MODE_REQUIRED', 'BLOCKED');
  return observe(invoke);
}

function sameWindow(before, after) {
  return Boolean(before.foregroundPackage && before.foregroundPackage === after.foregroundPackage &&
    Number.isInteger(before.activeWindowId) && before.activeWindowId === after.activeWindowId &&
    JSON.stringify(before.display) === JSON.stringify(after.display));
}

function activeContent(tree) {
  const nodes = tree.nodes.filter(item => item.windowId === tree.activeWindowId);
  requireFact(nodes.length > 0, 'ACTIVE_CONTENT_UNAVAILABLE', 'BLOCKED');
  return JSON.stringify(nodes.map(n => [n.nodeId, n.resourceId, n.text, n.description, n.bounds, n.enabled, n.focused]));
}

function confirmCapture(before, capture, after) {
  const stable = sameWindow(before, after) && (!capture || sameWindow(before, capture));
  requireFact(stable, 'CAPTURE_WINDOW_CHANGED', 'BLOCKED');
  const sameContent = activeContent(before) === activeContent(after);
  return { sameWindow: true, sameContent, revisionChanged: before.revision !== after.revision };
}

async function action(invoke, op, args) {
  const { result } = await invoke(op, args);
  requireFact(result?.performed === true, 'NOT_PERFORMED');
  return observe(invoke);
}

async function checkedList(invoke, last, roundTrip) {
  const tree = await freshTree(invoke, true);
  const list = settingsList(tree, last);
  if (roundTrip) requireFact(list.page === last.page, 'PAGE_CHANGED', 'BLOCKED');
  return { tree, list };
}

async function exerciseSettings(invoke, reference, steps) {
  const initial = await freshTree(invoke, true);
  activeNodes(initial);
  requireFact(sameWindow(reference, initial), 'SCREEN_CHANGED_BEFORE_LAUNCH', 'BLOCKED');
  const opened = await action(invoke, 'ui.launch_app', { packageName: settings, snapshotId: initial.snapshotId });
  let last = settingsList(opened);
  steps.push('opened');
  let origin;
  for (const direction of ['forward', 'backward']) {
    const { tree, list } = await checkedList(invoke, last, origin);
    const after = await action(invoke, 'ui.scroll', { snapshotId: tree.snapshotId, nodeId: list.nodeId, direction });
    last = settingsList(after, list);
    if (origin) {
      requireFact(last.page === origin, 'SCROLL_NOT_OBSERVED');
      steps.push('forward');
    } else if (!observedScroll(list, last, direction)) {
      requireFact(direction === 'forward' && replacedPage(list, last), 'SCROLL_NOT_OBSERVED');
      origin = list.page;
      continue;
    }
    steps.push(direction);
  }
  const { tree } = await checkedList(invoke, last, origin);
  const after = await action(invoke, 'ui.global_action', { snapshotId: tree.snapshotId, globalAction: 'back' });
  activeNodes(after);
  requireFact(after.foregroundPackage && after.foregroundPackage !== settings, 'BACK_NOT_OBSERVED');
  steps.push('back');
  return { leftSettings: true };
}

function boundPhone(command, options) {
  const path = join(homedir(), '.oai-phone-control', 'binding.json');
  const binding = lstatSync(path, { throwIfNoEntry: false });
  requireFact(binding?.isFile(), 'PHONE_STATUS_REQUIRED', 'BLOCKED');
  return runPhone(command, options);
}

function reportChecks(checks) {
  const verdicts = Object.values(checks).map(check => check.verdict);
  const verdict = verdicts.includes('FAILED') ? 'FAILED' : verdicts.includes('BLOCKED') ? 'BLOCKED' : 'VERIFIED';
  return { verdict, checks };
}

async function checkQueries(check, invoke, status) {
  for (const [op, policy, permission] of queryTypes) {
    await check(op, async () => {
      allowed(status, policy, permission);
      const { records, truncated } = (await invoke(op, { limit: 1 })).result ?? {};
      requireFact(Array.isArray(records) && records.length <= 1 && typeof truncated === 'boolean', 'INVALID_RECORDS');
      return { count: records.length, truncated };
    });
  }
}

async function checkScreen({ check, invoke, status, checks, temp, plain, control }) {
  let before, capture, after;
  await check('ui.dump_tree', async () => {
    allowed(status, 'screen', 'accessibility');
    before = await observe(invoke);
    return treeFields(before);
  });
  await check('ui.capture_som', async () => {
    requireFact(before, 'TREE_UNAVAILABLE', 'BLOCKED');
    const reply = await invoke('ui.capture_som', { annotate: !plain });
    capture = reply.result;
    return captureFields(reply, temp, !plain);
  });
  await check('afterCapture', async () => {
    const reason = checks['ui.capture_som'].reason;
    const redaction = ['SCREEN_REDACTION_UNPROVABLE', 'SCREEN_OVERLAY_EXCLUSION_UNSUPPORTED'].includes(reason);
    requireFact(before && (capture || redaction), 'CAPTURE_UNAVAILABLE', 'BLOCKED');
    after = await freshTree(invoke, false);
    return confirmCapture(before, capture, after);
  });
  if (!control) {
    checks.control = { verdict: 'SKIPPED' };
    return;
  }
  const steps = [];
  await check('control', async () => {
    requireFact(checks.afterCapture.verdict === 'VERIFIED', 'CAPTURE_CHECK_REQUIRED', 'BLOCKED');
    return exerciseSettings(invoke, after, steps);
  });
  checks.control.steps = steps;
}

export async function runSmoke({ deviceId, timeoutMs = 90_000, plain = false, control = false } = {}, call = boundPhone) {
  const checks = {};
  const snapshots = new Set();
  const temp = privateScratch();
  let stopped = false;
  async function invoke(op, args = {}) {
    const reply = completed(await call({ op, args, deviceId, timeoutMs }, { temp }));
    requireFact(typeof reply.deviceId === 'string' && (!deviceId || reply.deviceId === deviceId), 'DEVICE_MISMATCH');
    deviceId = reply.deviceId;
    const id = reply.result?.snapshotId;
    if (op.startsWith('ui.') && id) {
      requireFact(!snapshots.has(id), 'SNAPSHOT_REUSED', 'BLOCKED');
      snapshots.add(id);
    }
    return reply;
  }
  async function check(name, operation) {
    try {
      requireFact(!stopped, 'STOPPED', 'BLOCKED');
      checks[name] = { verdict: 'VERIFIED', ...await operation() };
    } catch (error) {
      const record = failureRecord(error);
      checks[name] = record;
      if (record.verdict === 'FAILED' || stopReasons.has(record.reason)) stopped = true;
    }
  }
  await check('phone.status', async () => statusFields((await invoke('phone.status')).result));
  const status = checks['phone.status'].verdict === 'VERIFIED' ? checks['phone.status'] : null;
  await checkQueries(check, invoke, status);
  await checkScreen({ check, invoke, status, checks, temp, plain, control });
  return reportChecks(checks);
}

async function main() {
  try {
    const { values } = parseArgs({ options: {
      device: { type: 'string' }, timeout: { type: 'string' }, control: { type: 'boolean' }, plain: { type: 'boolean' },
    } });
    const timeoutMs = Number(values.timeout ?? 90) * 1000;
    requireFact(Number.isSafeInteger(timeoutMs) && timeoutMs > 0 && timeoutMs <= 2147483647, 'INVALID_TIMEOUT');
    const report = await runSmoke({ deviceId: values.device, timeoutMs, control: values.control, plain: values.plain });
    process.stdout.write(JSON.stringify(report) + '\n');
    process.exitCode = { VERIFIED: 0, BLOCKED: 2, FAILED: 1 }[report.verdict];
  } catch (error) {
    process.stdout.write(JSON.stringify(failureRecord(error)) + '\n');
    process.exitCode = 1;
  }
}

if (import.meta.main) await main();
