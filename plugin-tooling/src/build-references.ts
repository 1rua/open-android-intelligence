import { mkdir, mkdtemp, readFile, rename, writeFile } from "node:fs/promises";
import { basename, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { buildPackage, bytesToBase64url } from "./build-package.js";
import { ed25519 } from "@noble/curves/ed25519.js";
import type { PluginManifest } from "./manifest.js";
import { referenceSigningKey, validateReferenceWasm } from "./reference-build-policy.js";

const __dirname = fileURLToPath(new URL(".", import.meta.url));
const ROOT = resolve(__dirname, "../..");

interface PluginSpec {
  id: string;
  name: string;
  version: string;
  description: string;
  wasmName: string;
  provides: { id: string; version: string; schema: string }[];
  kernelPrimitives: { id: string; version: string; purpose: string }[];
}

const REFERENCE_PLUGINS: PluginSpec[] = [
  {
    id: "org.openandroidintelligence.notifications",
    name: "Notifications Query",
    version: "1.0.0",
    description: "Official reference plugin for querying notifications",
    wasmName: "notifications.wasm",
    provides: [
      {
        id: "org.openandroidintelligence.notifications.query",
        version: "1.0.0",
        schema: "schemas/notifications.json",
      },
    ],
    kernelPrimitives: [
      {
        id: "kernel.notifications.read",
        version: "1.0.0",
        purpose: "Read recent notifications under local policy",
      },
    ],
  },
  {
    id: "org.openandroidintelligence.sms",
    name: "SMS",
    version: "1.0.0",
    description: "Official reference plugin for querying and locally sending SMS messages",
    wasmName: "sms.wasm",
    provides: [
      {
        id: "org.openandroidintelligence.sms.query",
        version: "1.0.0",
        schema: "schemas/sms.json",
      },
      { id: "org.openandroidintelligence.sms.send", version: "1.0.0", schema: "schemas/sms-send.json" },
    ],
    kernelPrimitives: [
      {
        id: "kernel.sms.read",
        version: "1.0.0",
        purpose: "Read SMS inbox under local policy",
      },
      { id: "kernel.sms.send", version: "1.0.0", purpose: "Send one SMS through the selected subscription or the system default SMS subscription" },
    ],
  },
  {
    id: "org.openandroidintelligence.call-log",
    name: "Call Log Query",
    version: "1.0.0",
    description: "Official reference plugin for querying call logs",
    wasmName: "call_log.wasm",
    provides: [
      {
        id: "org.openandroidintelligence.call-log.query",
        version: "1.0.0",
        schema: "schemas/call-log.json",
      },
    ],
    kernelPrimitives: [
      {
        id: "kernel.call-log.read",
        version: "1.0.0",
        purpose: "Read call logs under local policy",
      },
    ],
  },
  {
    "id": "org.openandroidintelligence.screen-reader",
    "name": "Screen Reader",
    "version": "1.0.0",
    "description": "Locally authorized Android screen reader capability",
    "wasmName": "screen_reader.wasm",
    "provides": [
      {
        "id": "org.openandroidintelligence.screen-reader.read",
        "version": "1.0.0",
        "schema": "schemas/screen-read.json"
      }
    ],
    "kernelPrimitives": [
      {
        "id": "kernel.screen.read",
        "version": "1.0.0",
        "purpose": "Use Android screen read under an independent local grant"
      }
    ]
  },

  {
    "id": "org.openandroidintelligence.screen-capture",
    "name": "Screen Capture",
    "version": "1.0.0",
    "description": "Locally authorized Android screen capture capability",
    "wasmName": "screen_capture.wasm",
    "provides": [
      {
        "id": "org.openandroidintelligence.screen-capture.capture",
        "version": "1.0.0",
        "schema": "schemas/screen-capture.json"
      }
    ],
    "kernelPrimitives": [
      {
        "id": "kernel.screen.capture",
        "version": "1.0.0",
        "purpose": "Use Android screen capture under an independent local grant"
      }
    ]
  },

  {
    "id": "org.openandroidintelligence.screen-control",
    "name": "Screen Control",
    "version": "1.0.0",
    "description": "Locally authorized Android screen control capability",
    "wasmName": "screen_control.wasm",
    "provides": [
      {
        "id": "org.openandroidintelligence.screen-control.control",
        "version": "1.0.0",
        "schema": "schemas/screen-control.json"
      }
    ],
    "kernelPrimitives": [
      {
        "id": "kernel.screen.control",
        "version": "1.0.0",
        "purpose": "Use Android screen control under an independent local grant"
      }
    ]
  },
];

function referenceManifest(spec: PluginSpec, publicKey: string): PluginManifest {
  return {
    schemaVersion: "1.0",
    plugin: { id: spec.id, version: spec.version, name: spec.name, description: spec.description },
    author: { algorithm: "Ed25519", publicKey },
    runtime: {
      type: "protected-wasm", abiVersion: "1.0", entrypoint: "open_android_intelligence_plugin_main",
      payload: `payload/${spec.wasmName}`,
    },
    compatibility: { androidHost: ">=2.0.0 <3.0.0" },
    capabilities: { provides: spec.provides, depends: [], kernelPrimitives: spec.kernelPrimitives },
    security: {
      network: [],
      background: { requested: false, minimumIntervalSeconds: null },
      resources: {
        maxInvocationMillis: 5000, maxMemoryBytes: 16777216, maxStorageBytes: 10485760,
        maxConcurrentInvocations: 1, maxDailyNetworkBytes: 0,
      },
    },
    ui: { settings: [], cards: [] },
    state: { schemaVersion: 1, portableExport: false },
  };
}

async function loadReferenceWasm(root: string, wasmName: string, fixture: boolean): Promise<Uint8Array> {
  try {
    const bytes = await readFile(join(root, "plugins/target/wasm32-unknown-unknown/release", wasmName));
    if (!fixture) validateReferenceWasm(bytes);
    return bytes;
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
    if (!fixture) throw new Error(`PLUGIN_WASM_REQUIRED: compile ${wasmName} before packaging`, { cause: error });
    // 只有 fixture 模式允许使用空模块。
    return new Uint8Array([0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00]);
  }
}

async function stageReference(root: string, spec: PluginSpec, stagingDir: string, fixture: boolean): Promise<void> {
  if (spec.provides.length === 0) throw new Error("REFERENCE_CAPABILITY_MISSING");
  await mkdir(join(stagingDir, "payload"), { recursive: true });
  await mkdir(join(stagingDir, "schemas"), { recursive: true });
  for (const capability of spec.provides) {
    const schemaContent = await readFile(join(root, "plugins", capability.schema));
    await writeFile(join(stagingDir, capability.schema), schemaContent);
  }
  const wasm = await loadReferenceWasm(root, spec.wasmName, fixture);
  await writeFile(join(stagingDir, "payload", spec.wasmName), wasm);
}

export async function buildReferencePlugins(root: string, fixture: boolean, keyFile?: string): Promise<void> {
  const privateKey = await referenceSigningKey(fixture, keyFile);
  const outDir = join(root, fixture ? "plugins/dist/fixtures" : "plugins/dist");
  try {
    const publicKey = bytesToBase64url(ed25519.getPublicKey(privateKey));
    await mkdir(outDir, { recursive: true });
    // 每轮独立暂存，旧构建残留的文件不会进入签名包。
    const staging = await mkdtemp(join(outDir, ".reference-staging-"));
    try {
      for (const spec of REFERENCE_PLUGINS) {
        const baseDirectory = join(staging, spec.id);
        await stageReference(root, spec, baseDirectory, fixture);
        const options = { manifest: referenceManifest(spec, publicKey), baseDirectory, privateKey };
        const first = await buildPackage(options);
        const second = await buildPackage(options);
        if (first.sha256 !== second.sha256) throw new Error(`Non-deterministic build detected for ${spec.id}`);
        const alpPath = join(outDir, `${spec.id}-${spec.version}.alp`);
        await writeFile(alpPath, first.bytes);
        console.log(`[PASS] ${spec.id} -> ${alpPath} (sha256: ${first.sha256})`);
      }
    } finally {
      const trash = join(root, ".worktrees/trash/reference-builds");
      await mkdir(trash, { recursive: true });
      await rename(staging, join(trash, basename(staging)));
    }
  } finally {
    privateKey.fill(0);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const fixture = process.argv.includes("--fixtures");
  console.log("Building reference plugins...");
  buildReferencePlugins(ROOT, fixture, process.env["OPEN_ANDROID_INTELLIGENCE_PLUGIN_SIGNING_KEY_FILE"])
    .then(() => console.log("All reference plugins built deterministically."))
    .catch((error: unknown) => {
      console.error("Build failed:", error);
      process.exitCode = 1;
    });
}
