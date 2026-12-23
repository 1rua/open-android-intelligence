import { randomUUID } from 'node:crypto';
import { isBindingReadError, readBindings } from './bindings.mjs';
import { Discovery } from './discovery.mjs';
import { Exchange, exchangeFailure, safeError } from './exchange.mjs';

/** 多台已绑定手机共用一个监听，各自完成状态查询的挑战、派发和回执。 */
export class PhoneStatusBatch {
  #byDevice = new Map();
  #byRequest = new Map();
  #receipts = new Map();
  #localRows = new Map();
  #bindingError;
  #discovery;

  constructor(job, options) {
    this.job = job;
    this.#discovery = new Discovery({ ...job, op: 'devices' }, options);
    const bindings = readBindings(options.directory, undefined, reason => { this.#bindingError ??= reason; });
    for (const [deviceId, binding] of bindings) {
      if (!binding.active) {
        this.#localRows.set(deviceId, { binding: 'pending', error: 'PHONE_STATUS_REQUIRED' });
        continue;
      }
      this.#register(deviceId, options);
    }
    for (const requestId of this.#byRequest.keys()) options.onRequest?.(requestId);
  }

  #register(deviceId, options) {
    const request = { ...this.job, args: {}, requestId: randomUUID() };
    try {
      const exchange = new Exchange(request, { ...options, deviceId, boundOnly: true, ignoreUnverifiedBindingFailure: true });
      this.#byDevice.set(deviceId, exchange);
      this.#byRequest.set(request.requestId, exchange);
    } catch (failure) {
      const error = failure.message;
      if (isBindingReadError(error)) this.#localRows.set(deviceId, { binding: 'invalid', error });
      else if (failure.message === 'PHONE_STATUS_REQUIRED') this.#localRows.set(deviceId, { binding: 'unbound', error: failure.message });
      else throw failure;
    }
  }

  readHost(hostControl, signal) {
    return this.#discovery.readHost(hostControl, signal);
  }

  claim(input) {
    const exchange = this.#byDevice.get(input.deviceId);
    if (!exchange) return this.#discovery.claim(input);
    if (this.#receipts.has(input.deviceId)) return { status: 204 };
    try {
      return this.#route(exchange, exchange.claim(input));
    } catch (failure) {
      if (!isBindingReadError(failure.message)) throw failure;
      this.#receipts.set(exchange.deviceId, exchangeFailure(exchange, failure));
      return { status: 204 };
    }
  }

  result(input) {
    const exchange = this.#byRequest.get(input.requestId);
    return exchange ? this.#route(exchange, exchange.result(input)) : { status: 403 };
  }

  #route(exchange, output) {
    if (!output.receipt && !output.error) return output;
    return { ...output, acknowledge: () => this.#acknowledge(exchange, output) };
  }

  #acknowledge(exchange, output) {
    const { deviceId } = exchange;
    if (this.#receipts.has(deviceId)) return;
    try {
      this.#receipts.set(deviceId, exchange.complete(output));
    } catch (error) {
      this.#receipts.set(deviceId, exchangeFailure(exchange, error));
    }
  }

  // 监听中断仍返回逐机结果，已确认结果与原请求编号不会被整体错误覆盖。
  fail(error) {
    const code = error.code === 'EADDRINUSE' ? 'PORT_BUSY' : safeError(error.message);
    return { ...this.#summary(code), state: 'failed', error: code };
  }

  complete() { return this.#summary('PHONE_TIMEOUT'); }

  #summary(incompleteReason) {
    const { scope, devices, ...result } = this.#discovery.complete();
    const rows = new Map(devices.map(row => [row.deviceId, row]));
    for (const [deviceId, local] of this.#localRows) {
      const row = rows.get(deviceId);
      rows.set(deviceId, { deviceId, responded: false, ...row, ...(row?.binding !== 'invalid' && local) });
    }
    // 派发及回执优先。未派发时仍保留监听期间发现的绑定读取错误。
    for (const [deviceId, exchange] of this.#byDevice) {
      const { error, ...device } = rows.get(deviceId) ?? {};
      rows.set(deviceId, {
        ...device,
        ...statusRow(exchange, this.#receipts.get(deviceId), incompleteReason, error),
      });
    }
    return { ...result, scope: scope === 'host_and_phone_probes' ? 'host_bindings_and_phone_probes' : 'bindings_and_phone_probes',
      ...(this.#bindingError && { bindingError: this.#bindingError }),
      devices: Array.from(rows.values(), row => row.state ? row : withoutStatus(row)) };
  }
}

function statusRow(exchange, receipt, incompleteReason, bindingError) {
  if (!receipt && !exchange.claimed && isBindingReadError(bindingError)) {
    return { ...exchangeFailure(exchange, Error(bindingError)), binding: 'invalid', responded: false };
  }
  const reason = exchange.claimProofRejected ? 'PHONE_PROOF_REJECTED' : incompleteReason;
  return {
    ...(receipt ?? exchangeFailure(exchange, Error(reason))),
    binding: statusBinding(exchange, receipt?.error),
    responded: exchange.claimed || receipt !== undefined || exchange.claimProofRejected,
  };
}

function withoutStatus(row) {
  const error = row.error ?? 'PHONE_STATUS_REQUIRED';
  return { ...row, state: 'not_dispatched', error };
}

function statusBinding(exchange, error) {
  if (exchange.claimed) return 'verified';
  if (isBindingReadError(error)) return 'invalid';
  if (error === 'PHONE_REBIND_REQUIRED') return 'rebind_required';
  if (error === 'PHONE_REAUTHORIZATION_REQUIRED') return 'reauthorization_required';
  return 'saved';
}
