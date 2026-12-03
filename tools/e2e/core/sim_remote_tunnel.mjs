// 每条仿真隧道独立维护 Noise、DSHF 分片、计数器和发送顺序。
import { randomUUID } from 'node:crypto';
import { fromBase64Url, toBase64Url } from './sim_remote_keys.mjs';

export function createProtocolFrame(type, payload) {
  return { v: 1, id: randomUUID(), type, timestamp: Date.now(), payload };
}

export class SimRemoteTunnel {
  constructor(deps, identity, { connectionId, clientDeviceId, clientIdentityKey }, callbacks) {
    this.connectionId = connectionId;
    this.clientDeviceId = clientDeviceId;
    this.hostDeviceId = identity.deviceId;
    this.WebSocket = deps.WebSocket;
    this.sendControl = callbacks.sendControl;
    this.onRpcRequest = callbacks.onRpcRequest;
    this.isShuttingDown = callbacks.isShuttingDown;
    const prologue = deps.createNoisePrologue(connectionId, identity.deviceId, clientDeviceId);
    this.noise = new deps.NoiseIkSession({
      role: 'responder',
      localPrivateKey: identity.privateKey,
      localPublicKey: identity.publicKey,
      remotePublicKey: clientIdentityKey,
      prologue,
    });
    this.incomingCodec = new deps.SecureMessageCodec();
    this.outgoingCodec = new deps.SecureMessageCodec();
    this.incomingCounter = 0;
    this.outgoingCounter = 0;
    this.eventSeq = 0;
    this.streams = new Map();
    this.sendChain = Promise.resolve();
    this.dataWs = null;
  }

  sendMessage(message) {
    this.sendChain = this.sendChain.then(() => {
      if (!this.noise || !this.noise.complete || this.isShuttingDown()) return;
      const bytes = new TextEncoder().encode(JSON.stringify(message));
      for (const plainChunk of this.outgoingCodec.encode(bytes)) {
        this.sendRelayChunk(plainChunk);
      }
    }).catch((err) => {
      process.stderr.write(`[sim_remote_host] 发送加密报文异常: ${err.message}\n`);
    });
    return this.sendChain;
  }

  sendRelayChunk(plainChunk) {
    const cipher = this.noise.encrypt(plainChunk);
    const payload = {
      connectionId: this.connectionId,
      targetDeviceId: this.clientDeviceId,
      counter: this.outgoingCounter++,
      ciphertext: toBase64Url(cipher),
    };
    if (this.dataWs && this.dataWs.readyState === 1) {
      this.dataWs.send(JSON.stringify(createProtocolFrame('relay', payload)));
    } else {
      this.sendControl('relay', payload);
    }
  }

  handleRelayCiphertext(payload) {
    if (
      payload.connectionId !== this.connectionId ||
      payload.targetDeviceId !== this.hostDeviceId ||
      payload.counter !== this.incomingCounter
    ) {
      throw new Error('RELAY_BINDING_OR_COUNTER_MISMATCH');
    }
    this.incomingCounter += 1;
    const cipher = fromBase64Url(payload.ciphertext);
    const plainChunk = this.noise.decrypt(cipher);
    const messageBytes = this.incomingCodec.decode(plainChunk);
    if (!messageBytes) return;
    const msg = JSON.parse(new TextDecoder().decode(messageBytes));
    if (msg.type === 'rpc.request') {
      void this.onRpcRequest(this, msg);
    }
  }

  handleSecureHandshake(payload) {
    if (payload.step !== 1 || payload.targetDeviceId !== this.hostDeviceId) {
      throw new Error('HANDSHAKE_BINDING_MISMATCH');
    }
    this.noise.readHandshake(fromBase64Url(payload.data));
    const replyBytes = this.noise.writeHandshake(new Uint8Array(0));
    this.sendControl('secure.handshake', {
      connectionId: this.connectionId,
      targetDeviceId: this.clientDeviceId,
      step: 2,
      data: toBase64Url(replyBytes),
    });
  }

  attachIndependentRelay(relayEndpoint, relayTicket) {
    const dataWs = new this.WebSocket(relayEndpoint);
    this.dataWs = dataWs;
    const onOpen = () => {
      dataWs.send(JSON.stringify(createProtocolFrame('relay.attach', {
        connectionId: this.connectionId,
        deviceId: this.hostDeviceId,
        peerDeviceId: this.clientDeviceId,
        ticket: relayTicket,
      })));
    };
    if (typeof dataWs.on === 'function') {
      dataWs.on('open', onOpen);
      dataWs.on('message', (bytes) => this.onRelayMessage(dataWs, bytes.toString()));
    } else {
      dataWs.onopen = onOpen;
      dataWs.onmessage = (ev) => this.onRelayMessage(dataWs, ev.data);
    }
  }

  onRelayMessage(dataWs, rawData) {
    const text = typeof rawData === 'string'
      ? rawData
      : Buffer.from(rawData.data ?? rawData).toString('utf8');
    const frame = JSON.parse(text);
    if (frame.type === 'ping') {
      dataWs.send(JSON.stringify(createProtocolFrame('pong', frame.payload)));
    } else if (frame.type === 'relay') {
      this.handleRelayCiphertext(frame.payload);
    } else if (frame.type === 'secure.handshake') {
      this.handleSecureHandshake(frame.payload);
    }
  }

  destroyNoise() {
    this.noise?.destroy();
  }

  close() {
    this.destroyNoise();
    this.dataWs?.close();
  }
}
