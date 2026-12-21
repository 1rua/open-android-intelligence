import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
import { test } from 'node:test';
import { marker, remote, settingsPage, target, writeOps } from './phone-device-smoke-fixtures.mjs';
import { runSmoke } from './phone-device-smoke.mjs';

async function check(options, alter) {
  const { invoke, calls } = remote(alter);
  const report = await runSmoke(options, invoke);
  const json = JSON.stringify(report);
  for (const sensitive of [marker, 'private-snapshot', 'screen.png', 'w17:', '设置']) {
    assert.equal(json.includes(sensitive), false);
  }
  assert.ok(calls.slice(1).every(call => call.deviceId === marker));
  assert.ok(!calls.some(call => ['sms.send', 'ui.input_text', 'ui.tap'].includes(call.op)));
  return { ...report, calls, effects: calls.filter(call => writeOps.includes(call.op)) };
}

test('默认只读并最小查询，能验证标注与未标注的完整 PNG，报告不包含隐私', async () => {
  for (const plain of [false, true]) {
    const report = await check({ plain });
    assert.equal(report.verdict, 'VERIFIED');
    assert.equal(report.checks.control.verdict, 'SKIPPED');
    assert.deepEqual(report.effects, []);
    assert.equal(report.checks['ui.capture_som'].annotated, !plain);
    assert.equal(report.checks['ui.capture_som'].width, 1);
    assert.equal(report.checks['ui.dump_tree'].count, 4);
    for (const op of ['notifications.query', 'sms.query', 'call_log.query']) {
      assert.deepEqual(report.checks[op], { verdict: 'VERIFIED', count: 1, truncated: false });
      assert.deepEqual(report.calls.find(call => call.op === op).args, { limit: 1 });
    }
  }
});

test('截图返回受字节限制时保留完整语义节点总数，允许对应未导出节点的标号', async () => {
  for (const plain of [true, false]) {
    const report = await check({ plain }, ({ op }, { result }) => {
      if (op !== 'ui.capture_som') return;
      result.truncated = true;
      result.semanticNodeCount = 151;
      if (!plain) result.mapping.push({ label: 2, nodeId: 'w8:0.147' });
      result.markedNodeCount = result.mapping.length;
    });
    const capture = report.checks['ui.capture_som'];
    assert.equal(report.verdict, 'VERIFIED');
    assert.equal(capture.semanticNodeCount, 151);
    assert.equal(capture.count, 4);
    assert.equal(capture.truncated, true);
    assert.equal(capture.marked, plain ? 0 : 2);
  }
});

test('系统边条遮蔽导致截断时总数可以等于导出数，遮蔽后无可公开节点也不伪造标号', async () => {
  for (const count of [0, 3]) {
    const report = await check({ plain: true }, ({ op }, { result }) => {
      if (op !== 'ui.capture_som') return;
      result.nodes = result.nodes.slice(0, count);
      result.truncated = true;
      result.semanticNodeCount = count;
    });
    const capture = report.checks['ui.capture_som'];
    assert.equal(report.verdict, 'VERIFIED');
    assert.equal(capture.semanticNodeCount, count);
    assert.equal(capture.count, count);
    assert.equal(capture.marked, 0);
  }
});

test('截断不能掩盖不实总数、错位标号、跨窗口标注或密码节点标注', async () => {
  for (const changes of [
    { semanticNodeCount: 513 },
    { semanticNodeCount: 5, truncated: false },
    { semanticNodeCount: 3 }, { semanticNodeCount: 4.1 }, { semanticNodeCount: '4' },
    { markedNodeCount: 2 }, { mapping: [{ label: 2, nodeId: 'w8:0.1' }] },
    { mapping: [{ label: 1, nodeId: 'w8:0.3' }] },
    { semanticNodeCount: 5, mapping: [{ label: 1, nodeId: 'w29:0.1' }] },
    { semanticNodeCount: 5, mapping: [{ label: 1, nodeId: 'w8:0.2' }, { label: 2, nodeId: 'w8:0.3' }], markedNodeCount: 2 },
    { mapping: [{ label: 1, nodeId: 'w8:0.1' }, { label: 2, nodeId: 'w8:0.1' }], markedNodeCount: 2 },
    { password: true },
  ]) {
    const report = await check({ control: true }, ({ op }, { result }) => {
      if (op !== 'ui.capture_som') return;
      Object.assign(result, { truncated: true }, changes);
      if (changes.password) result.nodes[1].password = true;
    });
    assert.equal(report.verdict, 'FAILED');
    assert.equal(report.checks['ui.capture_som'].reason, 'INVALID_MAPPING');
    assert.deepEqual(report.effects, []);
  }
});

test('未导出的标号仍受真实遍历次数、深度和路径格式约束', async () => {
  for (const [path, valid] of [
    ['0.999999999999', false], ['0.2047', false], ['0.2046.0', false], ['0.01', false],
    ['0' + '.0'.repeat(33), false], ['0' + '.0'.repeat(32), true], ['0.2046', true],
  ]) {
    const report = await check({}, ({ op }, { result }) => {
      if (op !== 'ui.capture_som') return;
      result.truncated = true;
      result.semanticNodeCount = 512;
      result.nodes = [result.nodes[0]];
      result.mapping = [{ label: 1, nodeId: 'w8:' + path }];
    });
    const capture = report.checks['ui.capture_som'];
    assert.equal(capture.verdict, valid ? 'VERIFIED' : 'FAILED');
    if (!valid) assert.equal(capture.reason, 'INVALID_MAPPING');
  }
});

test('导出树和截图的节点标识必须唯一，且与自身窗口及遍历约束一致', async () => {
  for (const step of ['ui.dump_tree', 'ui.capture_som']) {
    for (const id of ['w8:0.1', 'w29:0.1', 'w8:0.2047']) {
      const report = await check({ control: true }, ({ op }, { result }) => {
        if (op === step) result.nodes[2].nodeId = id;
      });
      assert.equal(report.verdict, 'FAILED');
      assert.equal(report.checks[step].reason, 'INVALID_NODE_ID');
      assert.deepEqual(report.effects, []);
    }
  }
});

test('多窗口中的系统边条和后台按钮不参与设置列表判定，截断仍须有足够的活动页证据', async () => {
  for (const flag of ['normal', 'dialog', 'password', 'no_list_content']) {
    const report = await check({ control: true }, ({ op }, { result }) => {
      if (op !== 'ui.dump_tree' || result.foregroundPackage !== target) return;
      result.truncated = true;
      result.windows.unshift({ type: -1, id: 29, active: false, focused: false });
      result.windows.push({ type: 3, id: 30, active: false, focused: false });
      result.nodes[3].resourceId = 'android:id/button1';
      result.nodes[3].className = 'android.widget.ListView';
      result.nodes[1].className = 'androidx.recyclerview.widget.RecyclerView';
      if (flag === 'no_list_content') result.nodes.splice(2, 1);
      result.nodes.push({ windowId: 17, nodeId: 'w17:0.2', className: 'android.widget.ImageButton',
        resourceId: flag === 'dialog' ? 'android:id/button1' : 'com.android.settings:id/search_button',
        password: flag === 'password' });
    });
    if (flag === 'normal') {
      assert.equal(report.verdict, 'VERIFIED');
      assert.deepEqual(report.checks.control.steps, ['opened', 'forward', 'backward', 'back']);
    } else {
      assert.equal(report.verdict, 'BLOCKED');
      assert.deepEqual(report.effects.map(call => call.op), ['ui.launch_app']);
    }
  }
});

test('截断后只剩后台节点时不得把空的前台内容当成截图前后相同', async () => {
  const report = await check({ control: true }, ({ op }, { result }) => {
    if (op !== 'ui.dump_tree') return;
    result.nodes = result.nodes.filter(node => node.windowId !== result.activeWindowId);
    result.truncated = true;
  });
  assert.equal(report.verdict, 'BLOCKED');
  assert.equal(report.checks.afterCapture.reason, 'ACTIVE_CONTENT_UNAVAILABLE');
  assert.deepEqual(report.effects, []);
});

test('仅显式控制才打开设置，逐次核对活动列表与新快照，返回后再次读树', async () => {
  const report = await check({ control: true });
  assert.equal(report.verdict, 'VERIFIED');
  assert.deepEqual(report.checks.control.steps, ['opened', 'forward', 'backward', 'back']);
  assert.deepEqual(report.effects.map(e => e.op), ['ui.launch_app', 'ui.scroll', 'ui.scroll', 'ui.global_action']);
  const [launch, forward, backward, back] = report.effects;
  assert.equal(launch.args.packageName, target);
  assert.equal(forward.args.direction, 'forward');
  assert.equal(backward.args.direction, 'backward');
  assert.equal(forward.args.nodeId, 'w17:0.1');
  assert.equal(backward.args.nodeId, forward.args.nodeId);
  assert.equal(back.args.globalAction, 'back');
  assert.equal(report.calls.at(-1).op, 'ui.dump_tree');
});

test('锁屏时由手机核对待命授权，只接受三项真实读取回执，屏幕始终禁用', async () => {
  const report = await check({ control: true }, ({ op }, { result }) => {
    if (op === 'phone.status') result.locked = true;
    if (op.endsWith('.query')) result.truncated = true;
  });
  const queries = ['notifications.query', 'sms.query', 'call_log.query'];
  assert.deepEqual(report.calls.map(call => call.op), ['phone.status', ...queries]);
  for (const op of queries) {
    assert.deepEqual(report.checks[op], { verdict: 'VERIFIED', count: 1, truncated: true });
  }
  assert.equal(report.checks['ui.dump_tree'].reason, 'SCREEN_DEVICE_LOCKED');
  assert.equal(report.checks.control.verdict, 'BLOCKED');
  assert.equal(report.verdict, 'BLOCKED');
});

test('手机未批准锁屏待命读取时立即停止，不能把拒绝当作空数据', async () => {
  const report = await check({}, ({ op }, reply) => {
    if (op === 'phone.status') reply.result.locked = true;
    if (op === 'notifications.query') Object.assign(reply, { state: 'denied', error: 'SCREEN_DEVICE_LOCKED' });
  });
  assert.deepEqual(report.calls.map(call => call.op), ['phone.status', 'notifications.query']);
  assert.equal(report.checks['notifications.query'].verdict, 'BLOCKED');
  assert.equal(report.checks['notifications.query'].count, undefined);
});

test('数据查询缺少布尔截断标志时不报告通过', async () => {
  for (const value of [undefined, 'false', null]) {
    const report = await check({}, ({ op }, { result }) => {
      if (op === 'sms.query') result.truncated = value;
    });
    assert.equal(report.checks['sms.query'].verdict, 'FAILED');
    assert.equal(report.calls.at(-1).op, 'sms.query');
  }
});

test('急停仅查状态，权限关闭时不读取对应数据，手动确认模式不触发写操作', async () => {
  const stopped = await check({ control: true }, ({ op }, reply) => {
    if (op === 'phone.status') reply.result.emergencyStopped = true;
  });
  assert.equal(stopped.verdict, 'BLOCKED');
  assert.deepEqual(stopped.calls.map(c => c.op), ['phone.status']);
  const report = await check({ control: true }, ({ op }, reply) => {
    if (op !== 'phone.status') return;
    reply.result.permissions.readSms = false;
    reply.result.policies.screen.mode = 'manual';
    reply.result.policies.call.enabled = false;
  });
  assert.equal(report.verdict, 'BLOCKED');
  assert.equal(report.checks['sms.query'].verdict, 'BLOCKED');
  assert.equal(report.checks['call_log.query'].verdict, 'BLOCKED');
  assert.equal(report.checks['notifications.query'].verdict, 'VERIFIED');
  assert.ok(!report.calls.some(c => c.op === 'sms.query' || c.op === 'call_log.query'));
  assert.deepEqual(report.effects, []);
});

test('暂停、撤权或关闭后台待命时只保留固定原因，立即停止查询、观察和控制', async () => {
  for (const [step, reason] of [
    ['phone.status', 'PHONE_BACKGROUND_DISABLED'],
    ['notifications.query', 'PHONE_BACKGROUND_DISABLED'],
    ['notifications.query', 'LOCAL_AUTHORIZATION_CHANGED'],
    ['notifications.query', 'PHONE_CONTROL_DISABLED'],
    ['notifications.query', 'LOCAL_USER_REJECTED'],
    ['notifications.query', 'SYSTEM_PERMISSION_REVOKED'],
    ['ui.dump_tree', 'LOCAL_CONTROL_PAUSED'],
    ['ui.capture_som', 'LOCAL_CONTROL_PAUSED'],
    ['ui.launch_app', 'LOCAL_CONTROL_PAUSED'],
  ]) {
    const report = await check({ control: true }, ({ op }, reply) => {
      if (op !== step) return;
      reply.state = 'denied';
      reply.error = reason;
      reply.details = marker;
    });
    const key = step === 'ui.launch_app' ? 'control' : step;
    assert.equal(report.verdict, 'BLOCKED');
    assert.equal(report.checks[key].reason, reason);
    assert.equal(report.checks[key].state, 'denied');
    assert.equal(report.calls.at(-1).op, step);
    assert.equal(report.calls.filter(call => call.op === step).length, 1);
    if (step !== 'ui.launch_app') assert.deepEqual(report.effects, []);
  }
});

test('启动动作派发后才暂停时保留未知结果，不能当成拒绝或重试', async () => {
  const report = await check({ control: true }, ({ op }, reply) => {
    if (op !== 'ui.launch_app') return;
    reply.state = 'outcome_unknown';
    reply.error = 'LOCAL_CONTROL_PAUSED';
  });
  assert.equal(report.verdict, 'FAILED');
  assert.equal(report.checks.control.state, 'outcome_unknown');
  assert.equal(report.checks.control.reason, 'LOCAL_CONTROL_PAUSED');
  assert.deepEqual(report.effects.map(call => call.op), ['ui.launch_app']);
  assert.equal(report.calls.at(-1).op, 'ui.launch_app');
});

test('前台窗口变化、确认弹窗、列表消失及未观察到滚动均禁止继续操作', async () => {
  for (const change of ['package', 'window', 'dialog', 'prompt', 'security', 'hidden', 'unchanged']) {
    const report = await check({ control: true }, ({ op }, { result }, calls) => {
      if (op !== 'ui.dump_tree' || calls.at(-2).op !== 'ui.scroll') return;
      if (change === 'package') result.foregroundPackage = marker;
      if (change === 'window') result.activeWindowId++;
      if (change === 'dialog') result.windows.push({ type: 2, focused: true });
      if (change === 'prompt') result.nodes[0].resourceId = 'android:id/alertTitle';
      if (change === 'security') result.nodes[0].text = '安全';
      if (change === 'hidden') result.nodes[1].scrollable = false;
      if (change === 'unchanged') result.nodes[2].bounds.top = 80;
    });
    assert.notEqual(report.verdict, 'VERIFIED');
    assert.deepEqual(report.effects.map(e => e.op), ['ui.launch_app', 'ui.scroll']);
    assert.deepEqual(report.checks.control.steps, ['opened']);
  }
});

test('没有成功回执、返回未执行或返回结果不明均不重做动作', async () => {
  for (const state of ['awaiting_confirmation', 'running', 'outcome_unknown', 'failed', 'denied', 'completed']) {
    const report = await check({ control: true }, ({ op }, reply) => {
      if (op !== 'ui.launch_app') return;
      reply.state = state;
      reply.result.performed = false;
      reply.error = marker;
    });
    assert.notEqual(report.verdict, 'VERIFIED');
    if (state === 'running') assert.equal(report.checks.control.state, 'running');
    assert.deepEqual(report.effects.map(e => e.op), ['ui.launch_app']);
    assert.equal(report.calls.at(-1).op, 'ui.launch_app');
  }
});

test('损坏截图、设备切换、异常或缺失真实数据均不能冒充通过', async () => {
  for (const issue of ['png', 'geometry', 'identity', 'exception', 'no_data']) {
    const report = await check({ control: true }, ({ op }, reply) => {
      if (op !== 'ui.capture_som') return;
      if (issue === 'geometry') reply.result.display.widthPixels = 20;
      if (issue === 'identity') reply.deviceId = 'different';
      if (issue === 'exception') throw Error(marker);
      if (issue === 'no_data') reply.result = {};
      if (issue === 'png') writeFileSync(reply.imagePath, Buffer.from('89504e470d0a1a0a', 'hex'));
    });
    assert.equal(report.verdict, 'FAILED');
    assert.deepEqual(report.effects, []);
  }
});

test('截图遮蔽无法证明时清楚标记阻断，重新核对界面后每个动作都用独立新快照', async () => {
  const report = await check({ control: true }, ({ op }, reply) => {
    if (op === 'ui.capture_som') {
      reply.state = 'failed';
      reply.error = 'SCREEN_REDACTION_UNPROVABLE';
    }
  });
  assert.equal(report.verdict, 'BLOCKED');
  assert.equal(report.checks['ui.capture_som'].verdict, 'BLOCKED');
  assert.equal(report.checks.afterCapture.sameWindow, true);
  assert.equal(report.checks.control.verdict, 'VERIFIED');
  assert.equal(report.effects.length, 4);
  for (const effect of report.effects) {
    const i = report.calls.indexOf(effect);
    assert.equal(report.calls[i - 2].op, 'phone.status');
    assert.equal(report.calls[i - 1].op, 'ui.dump_tree');
    assert.equal(effect.args.snapshotId, 'private-snapshot-' + i);
    assert.equal(report.calls[i + 1].op, 'ui.dump_tree');
  }
  assert.equal(new Set(report.effects.map(e => e.args.snapshotId)).size, 4);
});

test('截图期间或截图后切换应用、锁屏、重复快照均阻止启动设置', async () => {
  for (const change of ['capture', 'window', 'locked', 'repeated']) {
    const report = await check({ control: true }, ({ op }, reply, calls) => {
      const offset = calls.length - calls.findIndex(call => call.op === 'ui.capture_som');
      if (op === 'ui.capture_som' && change === 'capture') reply.result.foregroundPackage = 'other';
      if (offset === 2 && change === 'locked') reply.result.locked = true;
      if (op !== 'ui.dump_tree' || offset !== 3) return;
      if (change === 'window') reply.result.activeWindowId = 10;
      if (change === 'repeated') reply.result.snapshotId = 'private-snapshot-5';
    });
    assert.equal(report.checks.afterCapture.verdict, 'BLOCKED');
    assert.equal(report.checks.control.verdict, 'BLOCKED');
    assert.deepEqual(report.effects, []);
  }
});

test('操作前锁屏或设置列表发生变化时，不沿用上次观察结果滚动', async () => {
  for (const change of ['locked', 'page', 'repeat']) {
    const report = await check({ control: true }, ({ op }, reply, calls) => {
      if (!calls.some(c => c.op === 'ui.launch_app')) return;
      if (op === 'phone.status' && change === 'locked') reply.result.locked = true;
      if (op !== 'ui.dump_tree' || calls.at(-2).op !== 'phone.status') return;
      if (change === 'page') reply.result.nodes[1].resourceId = 'com.android.settings:id/other_list';
      if (change === 'repeat') reply.result.snapshotId = 'private-snapshot-' + (calls.length - 2);
    });
    assert.deepEqual(report.effects.map(e => e.op), ['ui.launch_app']);
    assert.equal(report.checks.control.verdict, 'BLOCKED');
  }
});

test('同窗文字、系统栏和列表摘要刷新后，仍按当前快照和最新列表位置滚动', async () => {
  const report = await check({ control: true }, ({ op }, { result }, calls) => {
    if (op !== 'ui.dump_tree') return;
    result.nodes[3].text = marker + calls.length;
    result.revision = marker + calls.length;
    if (result.foregroundPackage !== target) {
      result.nodes[2].text = marker + calls.length;
      return;
    }
    const list = result.nodes[1];
    list.resourceId = 'com.android.settings:id/settings_list';
    list.nodeId = 'w17:0.' + calls.length;
    result.nodes[2].nodeId = list.nodeId + '.0';
    result.nodes.push({ nodeId: list.nodeId + '.1', windowId: 17, text: marker + calls.length, bounds: { top: 30 } });
  });
  assert.equal(report.verdict, 'VERIFIED');
  assert.equal(report.checks.afterCapture.sameContent, false);
  assert.equal(report.checks.afterCapture.revisionChanged, true);
  assert.deepEqual(report.checks.control.steps, ['opened', 'forward', 'backward', 'back']);
  for (const action of report.effects.filter(call => call.op === 'ui.scroll')) {
    assert.equal(action.args.nodeId, 'w17:0.' + report.calls.indexOf(action));
  }
});

test('文字变化、整窗平移、反向移动或无法辨识同一行时不认定滚动成功', async () => {
  for (const change of ['text', 'shift', 'reverse', 'duplicate', 'missing']) {
    const report = await check({ control: true }, ({ op }, { result }, calls) => {
      if (op !== 'ui.dump_tree' || calls.at(-2).op !== 'ui.scroll') return;
      const node = result.nodes[2];
      if (change === 'text') Object.assign(node, { text: marker + calls.length, bounds: { top: 80 } });
      if (change === 'shift') Object.assign(result.nodes[1].bounds, { top: -50 });
      if (change === 'reverse') node.bounds.top = 100;
      if (change === 'duplicate') result.nodes.push({ ...node, nodeId: 'w17:0.1.1' });
      if (change === 'missing') node.bounds = null;
    });
    assert.equal(report.checks.control.reason, 'SCROLL_NOT_OBSERVED');
    assert.deepEqual(report.checks.control.steps, ['opened']);
    assert.deepEqual(report.effects.map(call => call.op), ['ui.launch_app', 'ui.scroll']);
  }
});

test('同一窗口的列表上沿可因标题收起和展开而移动，排除整窗变化、列表平移和错误方向', async () => {
  for (const mode of ['collapse', 'resize', 'shift', 'wrong', 'width']) {
    const report = await check({ control: true }, ({ op }, { result }, calls) => {
      if (op !== 'ui.dump_tree' || result.foregroundPackage !== target) return;
      const forward = calls.filter(call => call.op === 'ui.scroll').length === 1;
      const frame = { left: 0, right: 400, top: 0, bottom: 900 };
      result.display = { widthPixels: 400, heightPixels: 900 };
      result.windows[0].bounds = { ...frame };
      result.truncated = true;
      const bounds = { ...frame, top: forward ? 100 : 350 };
      if (forward) {
        if (mode === 'resize') result.windows[0].bounds.bottom = 950;
        if (mode === 'shift') bounds.bottom -= 250;
        if (mode === 'wrong') bounds.top = 400;
        if (mode === 'width') bounds.right = 300;
      }
      result.nodes[1].bounds = bounds;
      result.nodes[2].bounds = { top: bounds.top + 10 };
    });
    const steps = mode === 'collapse' ? ['opened', 'forward', 'backward', 'back'] : ['opened'];
    assert.deepEqual(report.checks.control.steps, steps);
    assert.equal(report.verdict === 'VERIFIED', mode === 'collapse');
  }
});

function pageAfterScroll(tree, mode, turns, fresh) {
  const names = turns === 1 ? ['D', 'E', 'F', 'G'] : ['A', 'B', 'C'];
  const returned = turns === 2 ? mode : null;
  if (returned === 'wrongReturn') names[2] = 'Z';
  const height = turns === 1 || returned === 'wrongLayout' ? 200 : 250;
  settingsPage(tree, names, height);
  if (turns !== 1 || !fresh) return;
  if (mode === 'changed') tree.nodes[3].text = 'Z';
  if (mode === 'dialog') tree.nodes[3].resourceId = 'android:id/button1';
}

test('整页切换只在后向一次回到原行和布局时确认往返，中途换页、弹窗或结果不明立即停止', async () => {
  for (const mode of ['roundtrip', 'changed', 'dialog', 'wrongReturn', 'wrongLayout', 'unknown']) {
    const report = await check({ control: true }, ({ op, args }, reply, calls) => {
      if (op === 'ui.scroll' && args.direction === 'backward' && mode === 'unknown') reply.state = 'outcome_unknown';
      const tree = reply.result;
      if (op !== 'ui.dump_tree' || tree.foregroundPackage !== target) return;
      const turns = calls.filter(c => c.op === 'ui.scroll').length;
      pageAfterScroll(tree, mode, turns, calls.at(-2).op === 'phone.status');
    });
    const success = mode === 'roundtrip';
    const expected = ['ui.launch_app', 'ui.scroll'];
    if (!['changed', 'dialog'].includes(mode)) expected.push('ui.scroll');
    if (success) expected.push('ui.global_action');
    assert.equal(report.verdict === 'VERIFIED', success);
    assert.deepEqual(report.effects.map(call => call.op), expected);
    const scrolls = report.effects.filter(call => call.op === 'ui.scroll');
    assert.deepEqual(scrolls.map(call => call.args.direction), ['forward', 'backward'].slice(0, scrolls.length));
    assert.deepEqual(report.checks.control.steps, success ? ['opened', 'forward', 'backward', 'back'] : ['opened']);
  }
});

test('文字单独刷新、单行、重复名称或锚点仍有交集时，不能据整页切换继续操作', async () => {
  for (const [names, height] of [[['D', 'E'], 300], [['D'], 250], [['D', 'D'], 250], [['A', 'D'], 250]]) {
    const report = await check({ control: true }, ({ op }, { result }, calls) => {
      if (op !== 'ui.dump_tree' || result.foregroundPackage !== target) return;
      if (calls.some(c => c.op === 'ui.scroll')) settingsPage(result, names, height);
      else settingsPage(result, ['A', 'B'], 300);
    });
    assert.equal(report.checks.control.reason, 'SCROLL_NOT_OBSERVED');
    assert.deepEqual(report.effects.map(call => call.op), ['ui.launch_app', 'ui.scroll']);
  }
});

test('手机明确拒绝过期快照时只记录一次失败，不以新快照重做启动', async () => {
  const report = await check({ control: true }, ({ op }, reply) => {
    if (op === 'ui.launch_app') {
      reply.state = 'failed';
      reply.error = 'SNAPSHOT_STALE';
    }
  });
  assert.equal(report.checks.control.reason, 'SNAPSHOT_STALE');
  assert.deepEqual(report.effects.map(e => e.op), ['ui.launch_app']);
  assert.equal(report.calls.at(-1).op, 'ui.launch_app');
});
