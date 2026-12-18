import { createHash, randomBytes } from "node:crypto";
import { readdir, readFile } from "node:fs/promises";
import { join, normalize, relative } from "node:path";
import { fileURLToPath } from "node:url";
import JSZip from "jszip";
import canonicalize from "canonicalize";
import { ed25519 } from "@noble/curves/ed25519.js";
import type { PluginManifest } from "./manifest.js";

const FIXED_ZIP_DATE = new Date("1980-01-01T00:00:00Z");

export type BuildOptions = {
  manifest: PluginManifest;
  baseDirectory: string;
  privateKey: Uint8Array; // 32 bytes Ed25519 seed
};

export type FileEntry = {
  path: string;
  sha256: string;
  size: number;
};

export type BuiltPackage = {
  bytes: Uint8Array;
  sha256: string;
  manifest: PluginManifest;
  files: FileEntry[];
};

type StoredFile = { path: string; bytes: Uint8Array };

function validateInputs({ manifest, baseDirectory }: BuildOptions): void {
  const compatibility = manifest.compatibility;
  if (compatibility == null || typeof compatibility !== "object" ||
      Object.keys(compatibility).length !== 1 || typeof compatibility.androidHost !== "string" ||
      !compatibility.androidHost.trim()) throw new Error("MANIFEST_COMPATIBILITY_INVALID");
  validatePluginId(manifest.plugin.id);
  validatePaths(baseDirectory);
}

async function readPayload(root: string): Promise<StoredFile[]> {
  const reserved = new Set(["manifest.json", "files.json", "signature.ed25519"]);
  const paths = (await listFiles(root)).filter((path) => !reserved.has(path));
  const payload: StoredFile[] = [];
  for (const path of paths.sort(compareUtf8Bytes)) {
    validatePathSegments(path);
    const bytes = await readFile(join(root, path));
    if (bytes.length === 0 && path.endsWith("/")) throw new Error("DIRECTORY_ENTRY_NOT_ALLOWED:" + path);
    payload.push({ path, bytes });
  }
  return payload;
}

function canonicalBytes(value: PluginManifest | FileEntry[], error: string): Uint8Array {
  const text = canonicalize(value);
  if (text == null) throw new Error(error);
  return new TextEncoder().encode(text);
}

/** 按契约将清单与索引规范化，所有条目按 UTF-8 字节顺序以固定时间、不压缩方式写入。 */
export async function buildPackage(options: BuildOptions): Promise<BuiltPackage> {
  validateInputs(options);
  const { manifest, baseDirectory, privateKey } = options;
  const root = normalize(fileURLToPath(new URL(baseDirectory, import.meta.url)));
  // 只读一次，避免两次读取之间文件变化导致归档内容与签名索引不一致。
  const payload = await readPayload(root);
  const files = payload.map(({ path, bytes }) => ({ path, sha256: sha256Hex(bytes), size: bytes.length }));
  const manifestBytes = canonicalBytes(manifest, "MANIFEST_CANONICALIZATION_FAILED");
  const filesBytes = canonicalBytes(files, "FILES_CANONICALIZATION_FAILED");
  const signature = ed25519.sign(buildSignatureInput(manifestBytes, filesBytes), privateKey);
  const entries: StoredFile[] = [
    { path: "manifest.json", bytes: manifestBytes },
    { path: "files.json", bytes: filesBytes },
    { path: "signature.ed25519", bytes: new TextEncoder().encode(bytesToBase64url(signature) + "\n") },
    ...payload,
  ];
  const zip = new JSZip();
  for (const { path, bytes } of entries.sort((a, b) => compareUtf8Bytes(a.path, b.path))) {
    addStoredFile(zip, path, bytes);
  }
  const bytes = await zip.generateAsync({ type: "uint8array", compression: "STORE", platform: "UNIX" });
  return { bytes, sha256: sha256Hex(bytes), manifest, files };
}

export function buildSignatureInput(
  canonicalManifestBytes: Uint8Array,
  canonicalFilesBytes: Uint8Array,
): Uint8Array {
  const prefix = new TextEncoder().encode("OPEN-ANDROID-INTELLIGENCE-PLUGIN-PACKAGE-V1\n");
  const newline = new TextEncoder().encode("\n");
  const total = new Uint8Array(
    prefix.length + canonicalManifestBytes.length + newline.length + canonicalFilesBytes.length,
  );
  let offset = 0;
  total.set(prefix, offset);
  offset += prefix.length;
  total.set(canonicalManifestBytes, offset);
  offset += canonicalManifestBytes.length;
  total.set(newline, offset);
  offset += newline.length;
  total.set(canonicalFilesBytes, offset);
  return total;
}

function addStoredFile(zip: JSZip, path: string, bytes: Uint8Array): void {
  zip.file(path, bytes, {
    compression: "STORE",
    date: FIXED_ZIP_DATE,
    unixPermissions: null,
    createFolders: false,
  });
}

async function listFiles(root: string): Promise<string[]> {
  const entries: string[] = [];
  async function walk(dir: string): Promise<void> {
    const items = await readdir(dir, { withFileTypes: true });
    for (const item of items) {
      const full = join(dir, item.name);
      if (item.isDirectory()) {
        await walk(full);
      } else if (item.isFile()) {
        entries.push(relative(root, full));
      } else {
        throw new Error("NON_REGULAR_FILE:" + full);
      }
    }
  }
  await walk(root);
  return entries;
}

function validatePluginId(id: string): void {
  const re = /^[a-z][a-z0-9]*(\.[a-z][a-z0-9-]*)+$/;
  if (!re.test(id)) throw new Error("INVALID_PLUGIN_ID:" + id);
}

function validatePaths(root: string): void {
  if (typeof root !== "string" || root.length === 0) {
    throw new Error("INVALID_BASE_DIRECTORY");
  }
}

function validatePathSegments(relativePath: string): void {
  if (relativePath.startsWith("/")) throw new Error("ABSOLUTE_PATH:" + relativePath);
  for (const segment of relativePath.split("/")) {
    if (segment === "" || segment === "." || segment === "..") {
      throw new Error("INVALID_PATH_SEGMENT:" + relativePath);
    }
    if (/\\/.test(segment)) throw new Error("BACKSLASH_IN_PATH:" + relativePath);
  }
}

function compareUtf8Bytes(a: string, b: string): number {
  const ab = new TextEncoder().encode(a);
  const bb = new TextEncoder().encode(b);
  const len = Math.min(ab.length, bb.length);
  for (let i = 0; i < len; i++) {
    if (ab[i] !== bb[i]) return ab[i]! - bb[i]!;
  }
  return ab.length - bb.length;
}

export function sha256Hex(bytes: Uint8Array): string {
  return createHash("sha256").update(bytes).digest("hex");
}

export function bytesToBase64url(bytes: Uint8Array): string {
  const base64 = Buffer.from(bytes).toString("base64");
  return base64.replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function base64urlToBytes(text: string): Uint8Array {
  const padded = text.padEnd(text.length + ((4 - (text.length % 4)) % 4), "=");
  const base64 = padded.replace(/-/g, "+").replace(/_/g, "/");
  return new Uint8Array(Buffer.from(base64, "base64"));
}

export function randomPrivateKey(): Uint8Array {
  return randomBytes(32);
}
