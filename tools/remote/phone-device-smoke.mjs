// 仅供已绑定的真机验收。每次请求走仓库中的原始 Skill，永不重放动作，也不自动授权。
import { lstatSync, mkdtempSync, readFileSync, realpathSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { isAbsolute, join, relative, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { crc32, inflateSync } from 'node:zlib';
import { phoneDiscoveryTimeoutMs, runPhone } from '../../integrations/skills/oai-phone-control/scripts/phone.mjs';
import {
  batchStatusReport, checkRecorder, completed, failureRecord, requireFact, requireMatchingDevice, statusFields, withEvidence,
} from './phone-device-smoke-report.mjs';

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
  const { requestId, result } = await invoke(op, args);
  requireFact(result?.performed === true, 'NOT_PERFORMED');
  return { requestId, tree: await observe(invoke) };
}

async function checkedList(invoke, last, roundTrip) {
  const tree = await freshTree(invoke, true);
  const list = settingsList(tree, last);
  if (roundTrip) requireFact(list.page === last.page, 'PAGE_CHANGED', 'BLOCKED');
  return { tree, list };
}

async function exerciseSettings(invoke, reference, observed) {
  const initial = await freshTree(invoke, true);
  activeNodes(initial);
  requireFact(sameWindow(reference, initial), 'SCREEN_CHANGED_BEFORE_LAUNCH', 'BLOCKED');
  const opened = await action(invoke, 'ui.launch_app', { packageName: settings, snapshotId: initial.snapshotId });
  let last = settingsList(opened.tree);
  observed('opened', opened.requestId);
  let origin;
  for (const direction of ['forward', 'backward']) {
    const { tree, list } = await checkedList(invoke, last, origin);
    const after = await action(invoke, 'ui.scroll', { snapshotId: tree.snapshotId, nodeId: list.nodeId, direction });
    last = settingsList(after.tree, list);
    if (origin) {
      requireFact(last.page === origin.page, 'SCROLL_NOT_OBSERVED');
      observed('forward', origin.requestId);
    } else if (!observedScroll(list, last, direction)) {
      requireFact(direction === 'forward' && replacedPage(list, last), 'SCROLL_NOT_OBSERVED');
      // 整页更换时，必须等往返验证后才能确认原先的前向滚动。
      origin = { page: list.page, requestId: after.requestId };
      continue;
    }
    observed(direction, after.requestId);
  }
  const { tree } = await checkedList(invoke, last, origin);
  const after = await action(invoke, 'ui.global_action', { snapshotId: tree.snapshotId, globalAction: 'back' });
  activeNodes(after.tree);
  requireFact(after.tree.foregroundPackage && after.tree.foregroundPackage !== settings, 'BACK_NOT_OBSERVED');
  observed('back', after.requestId);
  return { leftSettings: true };
}

function boundPhone(command, options) {
  return runPhone(command, { ...options, boundOnly: true });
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

async function checkScreen({ check, invoke, status, checks, temp, plain, control, evidence }) {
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
    evidence?.check('control', checks.control);
    return;
  }
  const steps = [];
  await check('control', async () => {
    requireFact(checks.afterCapture.verdict === 'VERIFIED', 'CAPTURE_CHECK_REQUIRED', 'BLOCKED');
    return exerciseSettings(invoke, after, (step, requestId) => {
      steps.push(step);
      evidence?.write({ event: 'observed', step, requestId });
    });
  });
  checks.control.steps = steps;
}

export async function runSmoke(options = {}, call = boundPhone) {
  const { scenario = 'all', control = false } = options;
  requireFact(['status', 'data', 'screen', 'all'].includes(scenario), 'INVALID_SCENARIO');
  if (options.all) return runBatchStatus({ ...options, scenario, control }, call);
  const screen = scenario === 'all' || scenario === 'screen';
  requireFact(!control || screen, 'CONTROL_REQUIRES_SCREEN');
  return withEvidence(options.evidence, evidence => runChecks({ ...options, scenario, screen, evidence }, call));
}

async function runBatchStatus(options, call) {
  const { scenario, control, plain, deviceId, evidence, hostSnapshot = {}, hostControl, timeoutMs = phoneDiscoveryTimeoutMs } = options;
  requireFact(scenario === 'status' && !control && !plain && deviceId === undefined && evidence === undefined, 'INVALID_STATUS_ALL');
  try {
    const result = await call({ op: 'phone.status', all: true, args: hostSnapshot, timeoutMs }, { hostControl });
    return batchStatusReport(result);
  } catch (error) {
    return failureRecord(error);
  }
}

async function runChecks({ deviceId, timeoutMs = 90_000, plain = false, control, scenario, screen, evidence }, call) {
  const checks = {};
  const check = checkRecorder(checks, evidence);
  const snapshots = new Set();
  const temp = screen ? privateScratch() : undefined;
  async function invoke(op, args = {}) {
    const command = { op, args, deviceId, timeoutMs };
    const reply = completed(await (evidence ? evidence.request(call, command, { temp }) : call(command, { temp })));
    if (!evidence) requireMatchingDevice(reply, deviceId);
    deviceId = reply.deviceId;
    const id = reply.result?.snapshotId;
    if (op.startsWith('ui.') && id) {
      requireFact(!snapshots.has(id), 'SNAPSHOT_REUSED', 'BLOCKED');
      snapshots.add(id);
    }
    return reply;
  }
  await check('phone.status', async () => statusFields((await invoke('phone.status')).result));
  const status = checks['phone.status'].verdict === 'VERIFIED' ? checks['phone.status'] : null;
  if (scenario === 'all' || scenario === 'data') await checkQueries(check, invoke, status);
  if (screen) await checkScreen({ check, invoke, status, checks, temp, plain, control, evidence });
  return reportChecks(checks);
}

const help = `用法：node tools/remote/phone-device-smoke.mjs [选项]
  --scenario status|data|screen|all
    status 只查状态。data 另查通知、短信、通话记录各最多一条。
    screen 另查界面树和截图。all 为默认值，包含全部只读检查。
  --device <完整设备 ID>  指定已绑定手机
  --all [-]             只限 status，核对所有已绑定手机。加 - 从标准输入读主机目录
  --timeout <秒数>       单机请求默认 90 秒，多机状态查询默认 4 秒
  --plain               截图不带编号
  --control             仅限 screen 或 all，另行打开设置、前后滚动并返回
  --evidence <新文件>    逐步保存脱敏 JSONL 回执，不覆盖已有文件
  --help                显示帮助
仅在用户授权范围内执行。结果不明时禁止重做动作。
`;

function readHostSnapshot(positionals, all) {
  if (!positionals.length) return undefined;
  requireFact(all && positionals.length === 1 && positionals[0] === '-', 'INVALID_STATUS_ALL');
  return JSON.parse(readFileSync(0, 'utf8'));
}

function smokeOptions(values, positionals) {
  // 状态预检不能被后加的场景选项扩大范围。
  requireFact(!values.scenario || values.scenario.length === 1, 'INVALID_SCENARIO');
  const timeoutMs = values.timeout === undefined ? values.all ? phoneDiscoveryTimeoutMs : 90_000 : Number(values.timeout) * 1000;
  requireFact(Number.isSafeInteger(timeoutMs) && timeoutMs > 0 && timeoutMs <= 2147483647, 'INVALID_TIMEOUT');
  return {
    deviceId: values.device, timeoutMs, control: values.control, plain: values.plain,
    scenario: values.scenario?.[0], evidence: values.evidence, all: values.all, hostSnapshot: readHostSnapshot(positionals, values.all),
  };
}

async function main() {
  try {
    const { values, positionals } = parseArgs({ allowPositionals: true, options: {
      device: { type: 'string' }, timeout: { type: 'string' }, control: { type: 'boolean' }, plain: { type: 'boolean' },
      all: { type: 'boolean' }, scenario: { type: 'string', multiple: true }, evidence: { type: 'string' }, help: { type: 'boolean' },
    } });
    if (values.help) return process.stdout.write(help);
    const report = await runSmoke(smokeOptions(values, positionals));
    process.stdout.write(JSON.stringify(report) + '\n');
    process.exitCode = { VERIFIED: 0, BLOCKED: 2, FAILED: 1 }[report.verdict];
  } catch (error) {
    process.stdout.write(JSON.stringify(failureRecord(error)) + '\n');
    process.exitCode = 1;
  }
}

if (import.meta.main) await main();
