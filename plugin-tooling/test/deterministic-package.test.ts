import { retainTestDirectory } from "./safe-test-files.js";
import { mkdir, mkdtemp, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import {
  buildPackage,
  buildSignatureInput,
  bytesToBase64url,
} from "../src/build-package.js";
import { MINIMAL_MANIFEST } from "../src/manifest.js";
import JSZip from "jszip";
import canonicalize from "canonicalize";
import { ed25519 } from "@noble/curves/ed25519.js";

let dir: string;
let privateKey: Uint8Array;

beforeEach(async () => {
  dir = await mkdtemp(join(tmpdir(), "alp-test-"));
  // 固定种子保证黄金向量跨次运行可复现。
  privateKey = new Uint8Array(32).fill(0xab);
});

afterEach(async () => {
  await retainTestDirectory(dir);
});

function fixtureManifest(id: string) {
  return {
    ...MINIMAL_MANIFEST,
    plugin: { ...MINIMAL_MANIFEST.plugin, id },
    author: { algorithm: "Ed25519" as const, publicKey: bytesToBase64url(ed25519.getPublicKey(privateKey)) },
  };
}

async function writeFixture() {
  await mkdir(join(dir, "payload"), { recursive: true });
  await writeFile(join(dir, "payload", "plugin.wasm"), new Uint8Array([0x00, 0x61, 0x73, 0x6d]));
  const manifest = fixtureManifest("org.example.test");
  await writeFile(join(dir, "manifest.json"), canonicalize(manifest)!);
  return manifest;
}

describe("buildPackage determinism", () => {
  it("produces identical sha256 for identical inputs", async () => {
    const manifest = await writeFixture();
    const first = await buildPackage({ manifest, baseDirectory: dir, privateKey });
    const second = await buildPackage({ manifest, baseDirectory: dir, privateKey });

    expect(first.sha256).toBe(second.sha256);
    expect(first.sha256).toBe(FIXTURE_ALP_SHA256);
  });

  it("fails when a payload byte changes", async () => {
    const manifest = await writeFixture();
    const first = await buildPackage({ manifest, baseDirectory: dir, privateKey });

    await writeFile(join(dir, "payload", "plugin.wasm"), new Uint8Array([0x01]));
    const second = await buildPackage({ manifest, baseDirectory: dir, privateKey });

    expect(second.sha256).not.toBe(first.sha256);
  });
});

describe("buildPackage 输入约束", () => {
  it("rejects retired or invented transport compatibility fields before signing", async () => {
    await writeFixture();
    for (const extra of [{ gatewayProtocol: ">=2.0 <3.0" }, { remoteProtocol: "1.0" }]) {
      const manifest = { ...MINIMAL_MANIFEST, compatibility: { ...MINIMAL_MANIFEST.compatibility, ...extra } };
      await expect(buildPackage({ manifest, baseDirectory: dir, privateKey })).rejects.toThrow("MANIFEST_COMPATIBILITY_INVALID");
    }
  });

  it("rejects path traversal in base directory", async () => {
    await mkdir(join(dir, "payload"), { recursive: true });
    await writeFile(join(dir, "payload", "plugin.wasm"), new Uint8Array([0x00]));
    // 模拟目录跳转。
    const manifest = fixtureManifest("org.example.traversal");
    await expect(
      buildPackage({ manifest, baseDirectory: dir + "/../traversal", privateKey }),
    ).rejects.toThrow();
  });
});

describe("buildPackage 签名与排序", () => {
  it("builds a verifyable signature input", async () => {
    const manifest = await writeFixture();
    const pkg = await buildPackage({ manifest, baseDirectory: dir, privateKey });
    const zip = await JSZip.loadAsync(pkg.bytes);
    const manifestBytes = await zip.file("manifest.json")!.async("uint8array");
    const filesBytes = await zip.file("files.json")!.async("uint8array");
    const signatureText = await zip.file("signature.ed25519")!.async("text");
    const signature = Buffer.from(signatureText.trim(), "base64url");

    const input = buildSignatureInput(manifestBytes, filesBytes);
    const publicKey = ed25519.getPublicKey(privateKey);
    expect(ed25519.verify(signature, input, publicKey)).toBe(true);
  });

  it("orders entries by UTF-8 path bytes", async () => {
    await mkdir(join(dir, "payload"), { recursive: true });
    await mkdir(join(dir, "ui"), { recursive: true });
    await writeFile(join(dir, "payload", "plugin.wasm"), new Uint8Array([0x00]));
    await writeFile(join(dir, "ui", "card.json"), new TextEncoder().encode('{"type":"text"}'));

    const manifest = {
      ...fixtureManifest("org.example.order"),
      ui: { settings: [], cards: [{ type: "text" }] },
    };
    const pkg = await buildPackage({ manifest, baseDirectory: dir, privateKey });
    const zip = await JSZip.loadAsync(pkg.bytes);
    const names = Object.keys(zip.files);
    const sorted = [...names].sort((a, b) => {
      const ab = new TextEncoder().encode(a);
      const bb = new TextEncoder().encode(b);
      const len = Math.min(ab.length, bb.length);
      for (let i = 0; i < len; i++) {
        if (ab[i] !== bb[i]) return ab[i]! - bb[i]!;
      }
      return ab.length - bb.length;
    });
    expect(names).toEqual(sorted);
  });
});

/**
 * 黄金向量（契约 §11「相同输入产生相同 .alp SHA-256」）。
 *
 * 历史锚点 0272109b… 生成于品牌更名提交 22fc40d 之前：该提交把签名输入前缀从
 * "AGENT-LIFE-PLUGIN-PACKAGE-V1" 改为 "OPEN-ANDROID-INTELLIGENCE-PLUGIN-PACKAGE-V1"
 * （契约 §4:79 规定的新前缀），ZIP 字节随之变化但锚点未同步重锚。
 * 当前值由仅含 androidHost 的中性兼容声明重新生成；签名域与作者种子保持不变。
 */
const FIXTURE_ALP_SHA256 =
  "556e4bb92990ccb7943919cac2bd6a1133880fff26747afe77d85cf4588773d7";
