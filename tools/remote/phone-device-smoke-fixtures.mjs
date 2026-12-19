// 仅用于模拟真机边界，所有画面、窗口和敏感信息均为合成数据。
import { mkdtempSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { crc32, deflateSync } from 'node:zlib';

export const marker = 'PRIVATE_USER_CONTENT_123456789';
export const target = 'com.android.settings';

function chunk(name, content) {
  const block = Buffer.alloc(content.length + 12);
  block.writeUInt32BE(content.length);
  block.write(name, 4);
  content.copy(block, 8);
  block.writeUInt32BE(crc32(block.subarray(4, -4)), block.length - 4);
  return block;
}

export function png(temp) {
  const dir = mkdtempSync(join(temp, 'oai-phone-'));
  const path = join(dir, 'screen.png');
  const header = Buffer.from('00000001000000010806000000', 'hex');
  const pixels = deflateSync(Buffer.from('00ffffffff', 'hex'));
  const data = Buffer.concat([
    Buffer.from('89504e470d0a1a0a', 'hex'), chunk('IHDR', header), chunk('IDAT', pixels), chunk('IEND', Buffer.alloc(0)),
  ]);
  writeFileSync(path, data, { mode: 0o600, flag: 'wx' });
  return path;
}

export function status() {
  const policies = {};
  for (const key of ['screen', 'notification', 'sms', 'call']) policies[key] = { enabled: true, mode: 'automatic', marker };
  return {
    locked: false, emergencyStopped: false, policies, marker,
    permissions: {
      accessibility: true, notifications: true, readSms: true, readCallLog: true,
      readPhoneState: false, sendSms: false, marker,
    },
  };
}

export function screen(id, isSettings, scrolled) {
  const win = isSettings ? 17 : 8;
  const list = 'w' + win + ':0.1';
  return {
    display: { widthPixels: 1, heightPixels: 1 }, imageOffsetX: 0, imageOffsetY: 0,
    snapshotId: 'private-snapshot-' + id, activeWindowId: win, truncated: false,
    foregroundPackage: isSettings ? target : marker, windows: [{ id: win, type: 1, active: true, focused: true }],
    nodes: [
      { nodeId: 'w' + win + ':0', windowId: win, text: '设置' },
      { nodeId: list, windowId: win, className: 'android.widget.ListView', enabled: true, scrollable: true, bounds: { top: 10 } },
      { nodeId: list + '.0', windowId: win, text: marker, bounds: { top: scrolled ? 20 : 80 } },
      { nodeId: 'w29:0', windowId: 29, text: marker, enabled: true, scrollable: true },
    ],
  };
}

// 一组完整可辨认的设置行。标题位于每个直接子项下方，换页可复用原节点路径。
export function settingsPage(tree, names, height) {
  const frame = { left: 0, top: 0, right: 400, bottom: 900 };
  tree.display = { widthPixels: frame.right, heightPixels: frame.bottom };
  tree.windows[0].bounds = frame;
  tree.truncated = true;
  const list = tree.nodes[1];
  list.className = 'androidx.recyclerview.widget.RecyclerView';
  list.bounds = { ...frame, top: 100 };
  tree.nodes = tree.nodes.slice(0, 2);
  for (const [index, text] of names.entries()) {
    const top = list.bounds.top + index * height;
    const bounds = { ...frame, top, bottom: top + height };
    const nodeId = list.nodeId + '.' + index;
    tree.nodes.push({ nodeId, parentId: list.nodeId, windowId: 17, bounds, className: 'android.widget.LinearLayout' });
    tree.nodes.push({ nodeId: nodeId + '.0', parentId: nodeId, windowId: 17, bounds, text });
  }
}
