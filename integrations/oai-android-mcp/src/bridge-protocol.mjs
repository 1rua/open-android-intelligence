import { z } from 'zod';

export const MAX_RESULT_ARTIFACT_BYTES = 50 * 1024 * 1024;

const id = z.string().min(1).max(256);
const requestId = z.string().regex(/^[A-Za-z0-9_-]{16,128}$/u);
const target = z.object({ hostId: id, backend: z.literal('harness'), workspaceId: z.literal('phone-capabilities') }).strict();
const binding = target.extend({ taskSessionId: id });
const envelope = z.object({ request_id: requestId, op: z.string(), args: z.record(z.string(), z.unknown()) }).strict();
export const scopedFileIdentity = z.object({
  absolutePath: z.string().min(1),
  version: z.string().min(1),
  bytes: z.number().int().min(0).max(MAX_RESULT_ARTIFACT_BYTES),
});
export const scopedFileChunk = scopedFileIdentity.extend({
  offset: z.number().int().min(0),
  data: z.instanceof(Uint8Array),
  eof: z.boolean(),
});
const completedReceipt = z.object({
  request_id: requestId,
  taskSessionId: id,
  state: z.literal('completed'),
  execution: z.object({ status: z.literal('succeeded') }).strict(),
  error: z.null().optional(),
}).strict();
export const receiptWithoutOldContent = z.discriminatedUnion('resultAvailable', [
  completedReceipt.extend({ resultAvailable: z.literal(false) }),
  completedReceipt.extend({
    resultAvailable: z.literal(true),
    result: z.object({ performed: z.boolean() }).strict(),
    ui: z.object({
      snapshotId: z.null(), nodes: z.tuple([]).optional(), packageName: z.null().optional(), foregroundPackage: z.null().optional(),
      observationError: z.literal('LOCAL_AUTHORIZATION_CHANGED'),
      settled: z.boolean().optional(), reason: z.enum(['quiet', 'timeout']).optional(),
    }).strict(),
    artifacts: z.tuple([]),
  }),
]);
export const inputs = {
  status: z.object({}).strict(),
  list_devices: z.object({}).strict(),
  capabilities: target,
  start: target.extend({ taskSessionId: id.optional(), request: envelope }),
  request_status: binding.extend({ targetRequestId: requestId, request_id: requestId }),
  cancel: binding.extend({ targetRequestId: requestId, request_id: requestId }),
  read_artifact: binding.extend({ artifactId: z.string().regex(/^[A-Za-z0-9_-]+$/u) }),
  request_result: binding.extend({ targetRequestId: requestId }),
  delivery: target.extend({ taskSessionId: id.optional(), resume: z.boolean().optional(), request_id: requestId, deliveryId: z.string().regex(/^delivery_[0-9a-f]{32}$/u), eventId: z.string().regex(/^push_[0-9a-f]{64}$/u), payloadDigest: z.string().regex(/^sha256:[0-9a-f]{64}$/u), acknowledge: z.boolean() }),
};
