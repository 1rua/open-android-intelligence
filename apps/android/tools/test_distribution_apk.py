"""使用真实 Android SDK 检查签名、压缩和上传前的失败边界。"""

import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

import distribution_apk as distribution
from app_release_metadata import REPOSITORY_ROOT, find_android_tool, signing_digest, verified_manifest

SCRIPT = Path(distribution.__file__)
WEBRTC = "lib/arm64-v8a/libjingle_peerconnection_so.so"
# 这里只检查架构字段，原生库运行由应用与设备测试验证。
ARM64_HEADER = b"\x7fELF\x02\x01".ljust(16, b"\0") + b"\x03\0\xb7\0" + bytes(44)


def workspace() -> Path:
    trash = REPOSITORY_ROOT / ".worktrees/trash"
    trash.mkdir(parents=True, exist_ok=True)
    return Path(tempfile.mkdtemp(prefix="test-distribution-", dir=trash))


class DistributionBoundaryTest(unittest.TestCase):
    def test_decimal_byte_limit_includes_exact_boundary(self):
        distribution.check_size(30_000_000)
        for size in (0, 30_000_001, 30 * 1024 * 1024):
            with self.subTest(size=size), self.assertRaises(ValueError):
                distribution.check_size(size)

    def test_a_single_filtered_output_is_still_a_split(self):
        for split in ({"filters": [{"filterType": "ABI", "value": "arm64-v8a"}]}, {"type": "ONE_OF_MANY"}):
            with self.subTest(split=split), self.assertRaisesRegex(ValueError, "单个完整"):
                verified_manifest({}, {"elements": [split]}, Path("app.apk"), "ab" * 32)

    def test_invalid_zip_is_rejected(self):
        root = workspace()
        path = root / "broken.apk"
        path.write_bytes(b"invalid-zip")
        with self.assertRaises(zipfile.BadZipFile):
            distribution.verify(path, "debug")

    def test_wrong_architecture_missing_webrtc_and_dex_corruption_stop_distribution(self):
        root = workspace()
        files = {
            "AndroidManifest.xml": b"manifest", "classes.dex": b"dex\n035\0",
            "resources.arsc": b"table", WEBRTC: ARM64_HEADER,
        }
        for i, (key, value, reason) in enumerate([
            ("lib/x86_64/libjingle_peerconnection_so.so", ARM64_HEADER, "arm64-v8a"),
            (WEBRTC, ARM64_HEADER[:18] + b"\x3e\0" + bytes(44), "ELF"),
            (WEBRTC, None, "libjingle"),
            ("classes.dex", b"corrupt", "DEX"),
            ("resources.arsc", None, "resources.arsc"),
        ]):
            path = root / f"invalid-{i}.apk"
            with zipfile.ZipFile(path, "x") as archive:
                for name, data in (files | {key: value}).items():
                    if data is not None:
                        archive.writestr(name, data)
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, reason):
                distribution.verify(path, "debug")


class DistributionScriptTest(unittest.TestCase):
    def setUp(self):
        # 在独立目录运行原脚本，只替换耗时的 Gradle 及签名子进程，绝不使用外部凭据。
        self.root = Path(tempfile.mkdtemp(prefix="oai-build-script-"))
        self.runner = self.root / "runner"
        self.runner.mkdir()
        self.repo = self.root / "repo"
        self.android = self.repo / "apps/android"
        tools = self.android / "tools"
        tools.mkdir(parents=True)
        self.script = tools / "build_distribution_apk.sh"
        shutil.copy(SCRIPT.with_name(self.script.name), self.script)
        gradle = self.android / "gradlew"
        gradle.write_text(
            '#!/usr/bin/env bash\nset -eu\n'
            'test -z "${OAI_RELEASE_KEYSTORE_BASE64:-}"\n'
            'printf "%s" "${OAI_RELEASE_KEYSTORE:-}" > current-store\n'
            'if [[ -n "${OAI_RELEASE_KEYSTORE:-}" ]]; then test "$(cat "$OAI_RELEASE_KEYSTORE")" = test-key; fi\n'
            'if [[ -n "${REPLACE_STORE:-}" ]]; then\n'
            '  mv "$OAI_RELEASE_KEYSTORE" "$OAI_RELEASE_KEYSTORE.original"\n'
            '  printf "%s" replaced > "$OAI_RELEASE_KEYSTORE"\n'
            'fi\n'
            'mkdir -p app/build/outputs/apk/full/release\n'
            'echo "{}" > app/build/outputs/apk/full/release/output-metadata.json\n'
            'exit "${BUILD_EXIT:-0}"\n', encoding="utf-8",
        )
        gradle.chmod(0o700)
        (tools / "distribution_apk.py").write_text(
            'from pathlib import Path\nimport sys\n'
            'Path(sys.argv[-1]).parent.mkdir(parents=True)\n', encoding="utf-8",
        )

    def invoke(self, variant, **env):
        return subprocess.run(
            ["bash", self.script, variant], capture_output=True, text=True, timeout=10,
            env={"PATH": os.environ["PATH"], "TMPDIR": str(self.runner), **env},
        )

    def signed(self, encoded="dGVzdC1rZXk=", **env):
        return self.invoke(
            "release", RUNNER_TEMP=str(self.runner), OAI_RELEASE_KEYSTORE_BASE64=encoded,
            OAI_RELEASE_STORE_PASSWORD="fixture", OAI_RELEASE_KEY_ALIAS="fixture",
            OAI_RELEASE_KEY_PASSWORD="fixture", **env,
        )

    def test_local_debug_without_variables_reaches_gradle_and_release_requires_identity(self):
        result = self.invoke("debug", BUILD_EXIT="17")
        self.assertEqual(result.returncode, 17, result.stderr)
        self.assertEqual((self.android / "current-store").read_text(), "")
        result = self.invoke("release")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("OAI_RELEASE_KEYSTORE_BASE64", result.stderr)
        self.assertNotIn("unbound variable", result.stderr)

    def test_generated_identity_cleared_after_both_success_and_gradle_failure(self):
        for code in (0, 17):
            original = self.runner / f"caller-{code}.keystore"
            original.write_bytes(b"caller-owned")
            result = self.signed(BUILD_EXIT=str(code), OAI_RELEASE_KEYSTORE=str(original))
            self.assertEqual(result.returncode, code, result.stderr)
            current = Path((self.android / "current-store").read_text())
            self.assertTrue(current.is_relative_to(self.runner))
            self.assertEqual(original.read_bytes(), b"caller-owned")
            self.assertEqual(current.read_bytes(), b"")
            self.assertFalse(any(self.repo.glob(".worktrees/trash/*")))

    def test_incomplete_decoding_does_not_leave_secret_material_or_start_gradle(self):
        result = self.signed(encoded="dGVzdC1rZXk=!")
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.android / "current-store").exists())
        self.assertFalse(any(self.repo.glob(".worktrees/trash/*")))
        for file in self.runner.glob("**/*"):
            if file.is_file():
                self.assertEqual(file.stat().st_size, 0)

    def test_exit_keeps_file_replacing_its_temporary_name(self):
        result = self.signed(REPLACE_STORE="true", BUILD_EXIT="17")
        self.assertEqual(result.returncode, 17)
        current = Path((self.android / "current-store").read_text())
        self.assertEqual(current.read_bytes(), b"replaced")
        self.assertEqual(current.with_suffix(".keystore.original").read_bytes(), b"")

    def test_refuses_to_decode_in_workspace_or_symlinked_runner_directory(self):
        self.runner = self.root / "scratch-link"
        self.runner.symlink_to(self.repo, target_is_directory=True)
        result = self.signed()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("仓库之外", result.stderr)
        self.assertFalse((self.android / "current-store").exists())
        self.assertFalse(any(self.repo.glob("oai-release.*")))

    def test_signing_uses_same_relative_base_as_gradle(self):
        # 直接进入签名环境校验，使用仓库公开的调试证书。
        env = {
            "OAI_RELEASE_KEYSTORE": "keystore/debug.keystore", "OAI_RELEASE_KEY_ALIAS": "androiddebugkey",
            "OAI_RELEASE_STORE_PASSWORD": "android", "OAI_RELEASE_KEY_PASSWORD": "android",
        }
        with patch.dict(os.environ, env):
            resolved = distribution.signing_environment("debug", distribution.debug_fingerprint())
        self.assertEqual(Path(resolved["OAI_RELEASE_KEYSTORE"]), distribution.DEBUG_KEYSTORE)


def temporary_identity(root: Path) -> dict[str, str]:
    # 仅在隔离的测试目录生成一次性身份，测试不依赖维护者配置的发行密钥。
    env = {
        **os.environ, "OAI_RELEASE_KEYSTORE": str(root / "test.keystore"),
        "OAI_RELEASE_KEY_ALIAS": "upload", "OAI_RELEASE_STORE_PASSWORD": "fixture",
        "OAI_RELEASE_KEY_PASSWORD": "fixture",
    }
    subprocess.run([
        "keytool", "-genkeypair", "-keystore", env["OAI_RELEASE_KEYSTORE"], "-alias", "upload",
        "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=Distribution test",
        "-storepass:env", "OAI_RELEASE_STORE_PASSWORD", "-keypass:env", "OAI_RELEASE_KEY_PASSWORD",
    ], check=True, env=env, capture_output=True)
    return env


def sign_fixture(base: Path, output: Path, identity: dict[str, str] | None, legacy: bool) -> None:
    env = identity or {
        **os.environ, "OAI_RELEASE_KEYSTORE": str(REPOSITORY_ROOT / "apps/android/app/keystore/debug.keystore"),
        "OAI_RELEASE_KEY_ALIAS": "androiddebugkey", "OAI_RELEASE_STORE_PASSWORD": "android",
        "OAI_RELEASE_KEY_PASSWORD": "android",
    }
    subprocess.run([
        find_android_tool("apksigner"), "sign", "--ks", env["OAI_RELEASE_KEYSTORE"],
        "--ks-key-alias", env["OAI_RELEASE_KEY_ALIAS"], "--ks-pass", "env:OAI_RELEASE_STORE_PASSWORD",
        "--key-pass", "env:OAI_RELEASE_KEY_PASSWORD", "--v1-signing-enabled", str(legacy).lower(),
        "--v4-signing-enabled", "false", "--out", output, base,
    ], check=True, env=env)


def build_fixture(root: Path, debug: bool, dex: Path) -> Path:
    # aapt2 生成真实二进制清单与资源表，保留非签名的 META-INF 条目。
    manifest = root / "AndroidManifest.xml"
    manifest.write_text(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
        'package="com.openandroidintelligence.mobile" android:versionCode="1" android:versionName="1.0">'
        '<uses-sdk android:minSdkVersion="31" android:targetSdkVersion="35"/>'
        f'<application android:debuggable="{str(debug).lower()}" android:extractNativeLibs="true"/>'
        '</manifest>', encoding="utf-8",
    )
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"])
    platform = sdk / "platforms/android-37.1/android.jar"
    unsigned = root / "unsigned.apk"
    subprocess.run([
        find_android_tool("aapt2"), "link", "-I", platform, "--manifest", manifest, "-o", unsigned,
    ], check=True)
    with zipfile.ZipFile(unsigned, "a", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("META-INF/services/example.Service", b"example.Provider")
        archive.write(dex, "classes.dex")
        archive.writestr(WEBRTC, ARM64_HEADER)
    aligned = root / "aligned.apk"
    subprocess.run([find_android_tool("zipalign"), "-P", "16", "4", unsigned, aligned], check=True)
    return aligned


class DistributionSigningTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        root = workspace()
        source = root / "Example.java"
        source.write_text("public class Example {}", encoding="utf-8")
        subprocess.run(["javac", "--release", "8", source], check=True)
        subprocess.run([find_android_tool("d8"), "--output", root, root / "Example.class"], check=True)
        cls.release = temporary_identity(Path(tempfile.mkdtemp(prefix="test-distribution-identity-")))
        cls.debug_base = build_fixture(workspace(), True, root / "classes.dex")
        cls.stable_base = build_fixture(workspace(), False, root / "classes.dex")
        cls.debug_apk = cls.debug_base.parent / "app-full-debug.apk"
        sign_fixture(cls.debug_base, cls.debug_apk, None, True)

    def optimize(self, apk: Path, variant: str, identity=None, success=True):
        output = workspace() / apk.name
        env = identity or {key: value for key, value in os.environ.items() if not key.startswith("OAI_RELEASE_")}
        result = subprocess.run([
            sys.executable, SCRIPT, "optimize", "--variant", variant,
            "--apk", apk, "--output", output,
        ], env=env, capture_output=True, text=True, timeout=60)
        self.assertEqual(success, result.returncode == 0, result.stdout + result.stderr)
        self.assertEqual(output.is_file(), success)
        if success:
            self.assertIn("SHA-256=", result.stdout)
            self.assertIn("WebRTC=", result.stdout)
            self.assertIn("018235e2", result.stdout)
        return output

    def test_debug_keeps_original_content_and_legacy_signatures(self):
        original = self.debug_apk.read_bytes()
        output = self.optimize(self.debug_apk, "debug")
        self.assertEqual(original, self.debug_apk.read_bytes())
        signer = signing_digest(self.debug_apk)
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(archive.read("META-INF/services/example.Service"), b"example.Provider")
            self.assertEqual(archive.getinfo("resources.arsc").compress_type, zipfile.ZIP_STORED)
        for api in ("23", "24", "31"):
            with self.subTest(api=api):
                self.assertEqual(signer, signing_digest(output, "--min-sdk-version", api, "--max-sdk-version", api))
        distribution.verify(output, "debug")

    def test_preview_and_release_keep_unified_signing_identity(self):
        for variant, base in (("debug", self.debug_base), ("release", self.stable_base)):
            apk = base.parent / f"private-{variant}.apk"
            sign_fixture(base, apk, self.release, variant == "debug")
            with self.subTest(variant=variant):
                output = self.optimize(apk, variant, self.release)
                self.assertEqual(signing_digest(apk), signing_digest(output))
                self.optimize(apk, variant, success=False)

    def test_wrong_variant_or_key_cannot_create_output(self):
        self.optimize(self.debug_apk, "release", self.release, False)
        self.optimize(self.debug_apk, "debug", self.release, False)
        apk = self.stable_base.parent / "wrong-key.apk"
        sign_fixture(self.stable_base, apk, None, True)
        self.optimize(apk, "release", self.release, False)
        self.optimize(apk, "debug", success=False)

    def test_a_valid_modern_signature_cannot_mask_a_missing_debug_jar_signature(self):
        apk = self.debug_base.parent / "no-jar.apk"
        sign_fixture(self.debug_base, apk, None, False)
        self.assertEqual(signing_digest(apk), signing_digest(self.debug_apk))
        self.optimize(apk, "debug", success=False)

    def test_invalid_signature_is_not_replaced(self):
        apk = self.debug_base.parent / "tampered.apk"
        apk.write_bytes(self.debug_apk.read_bytes())
        with zipfile.ZipFile(apk, "a") as archive:
            archive.writestr("assets/tampered", b"modified")
        self.optimize(apk, "debug", success=False)
