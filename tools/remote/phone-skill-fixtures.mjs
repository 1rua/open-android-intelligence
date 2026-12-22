import assert from 'node:assert/strict';
import { createHmac, randomUUID } from 'node:crypto';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { runPhone } from '../../integrations/skills/oai-phone-control/scripts/phone.mjs';

export function fixture() {
  const temp = mkdtempSync(join(tmpdir(), 'oai-skill-test-'));
  return { temp, directory: join(temp, 'binding'), port: 0, deviceId: randomUUID() };
}

export function sign(key, value) {
  return createHmac('sha256', key).update(value).digest('hex');
}

export async function start(runtime, op, args = {}, timeoutMs = 2500) {
  let ready;
  const bound = new Promise(resolve => { ready = resolve; });
  const { all, deviceId, rebind } = runtime;
  const result = runPhone({ op, args, timeoutMs, all, deviceId, rebind }, { ...runtime, onReady: ready });
  const port = await Promise.race([bound, result]);
  assert.equal(typeof port, 'number', JSON.stringify(port));
  const post = async (path, body, headers = {}) => {
    const response = await fetch(`http://127.0.0.1:${port}/oai/${path}`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body),
    });
    const text = await response.text();
    return { status: response.status, body: text && JSON.parse(text) };
  };
  return { port, post, result };
}

export async function challenge(session, deviceId, key) {
  const nonce = randomUUID();
  const first = await session.post('claim', { deviceId, nonce, ...(!key && { bindingMissing: true }) });
  assert.equal(first.status, 200);
  const { challenge, bindingKey } = first.body;
  if (key) assert.equal(bindingKey, undefined);
  else key = Buffer.from(bindingKey, 'base64');
  const proof = sign(key, `claim:${deviceId}:${nonce}:${challenge}`);
  return { key, input: { deviceId, nonce, challenge, proof } };
}

export async function claim(session, client) {
  const reply = await session.post('claim', client.input);
  assert.equal(reply.status, 200);
  const { payload, proof } = reply.body;
  const { nonce, challenge } = client.input;
  assert.equal(proof, sign(client.key, `job:${nonce}:${challenge}:${payload}`));
  return JSON.parse(Buffer.from(payload, 'base64'));
}

export function chunks(receipt, key) {
  const data = Buffer.from(JSON.stringify(receipt));
  const size = 96 * 1024;
  const total = Math.ceil(data.length / size);
  const { requestId } = receipt;
  return Array.from({ length: total }, (_, index) => {
    const chunk = data.subarray(index * size, (index + 1) * size).toString('base64');
    const proof = sign(key, `result:${requestId}:${index}:${total}:${chunk}`);
    return { requestId, chunk, index, total, proof };
  });
}

export async function finish(session, receipt, key) {
  for (const chunk of chunks(receipt, key)) {
    const ack = await session.post('result', chunk);
    assert.deepEqual(ack, { status: 200, body: {} });
  }
  return session.result;
}

export async function bind(runtime) {
  const session = await start(runtime, 'phone.status');
  const client = await challenge(session, runtime.deviceId);
  const job = await claim(session, client);
  assert.equal(job.op, 'phone.status');
  assert.deepEqual(job.args, {});
  assert.ok(job.expiresAtMs > Date.now());
  const receipt = { requestId: job.requestId, state: 'completed', result: { enabled: true } };
  const result = await finish(session, receipt, client.key);
  assert.deepEqual(result, { ...receipt, deviceId: runtime.deviceId });
  await assert.rejects(session.post('claim', client.input), /fetch failed/);
  return client;
}
