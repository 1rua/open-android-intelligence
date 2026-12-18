#!/usr/bin/env python3
"""在签名前压缩完整 APK，并核对最终可下载文件、签名和内置插件。"""

import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from collections import Counter
from pathlib import Path

from app_release_metadata import REPOSITORY_ROOT, apk_badging, find_android_tool, signing_digest
from verify_bundled_plugins import BUNDLED_PLUGINS
from verify_bundled_plugins import verify as verify_plugins

MAX_APK_BYTES = 30_000_000
# 历史预览版只作体积对照，发布上限按最终 APK 的实际字节数独立判断。
PREVIEW_018235E2_BYTES = 144_300_515
WEBRTC = "lib/arm64-v8a/libjingle_peerconnection_so.so"
DEBUG_KEYSTORE = REPOSITORY_ROOT / "apps/android/app/keystore/debug.keystore"
# 只剥离一级 JAR 签名文件，保留 META-INF 内的许可、服务注册与运行时元数据。
JAR_SIGNATURE = re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:SF|RSA|DSA|EC))", re.IGNORECASE)


def file_digest(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def check_size(size: int) -> None:
    # 下载限制按十进制字节计算，允许恰好达到上限。
    if not 0 < size <= MAX_APK_BYTES:
        raise ValueError(f"签名 APK 大小为 {size} 字节，必须大于零且不超过 {MAX_APK_BYTES} 字节")


def section(name: str) -> str:
    # 按实际压缩后大小统计，WebRTC 与其他原生库分别显示。
    if name.endswith(".dex"):
        return "DEX"
    if name == WEBRTC:
        return "WebRTC"
    if name.startswith("lib/"):
        return "其他原生库"
    if name.startswith("assets/bundled-plugins/"):
        return "内置插件"
    if name.startswith("res/") or name == "resources.arsc":
        return "资源"
    if name.startswith("assets/"):
        return "其他资产"
    return "其他内容"


def check_entry(entry: zipfile.ZipInfo, data: bytes) -> None:
    name = entry.filename
    # 资源表必须支持直接映射，代码与原生库须能被系统识别。
    if name == "resources.arsc" and entry.compress_type != zipfile.ZIP_STORED:
        raise ValueError("resources.arsc 必须保持不压缩")
    if name == "classes.dex" and not data.startswith(b"dex\n"):
        raise ValueError("主 DEX 无效")
    if name.startswith("lib/") or name.endswith(".so"):
        if not re.fullmatch(r"lib/arm64-v8a/[^/]+\.so", name):
            raise ValueError(f"不允许 arm64-v8a 以外的原生库路径 {name}")
        # 同时核对 ELF64、小端、动态库和 AArch64 机器类型，防止其他架构改名混入。
        if len(data) < 64 or data[:6] != b"\x7fELF\x02\x01" or data[16:20] != b"\x03\x00\xb7\x00":
            raise ValueError(f"原生库没有有效的 arm64-v8a ELF 头 {name}")


def inspect_contents(apk: Path, plugins: Path) -> dict[str, bytes]:
    payload = {}
    sizes = Counter()
    with zipfile.ZipFile(apk) as archive:
        # 逐项读取让 ZIP 校验每个条目的 CRC，重复名称不能掩盖损坏内容。
        if len(set(archive.namelist())) != len(archive.infolist()):
            raise ValueError("APK 包含重复文件名")
        for entry in archive.infolist():
            data = archive.read(entry)
            if JAR_SIGNATURE.fullmatch(entry.filename):
                continue
            check_entry(entry, data)
            payload[entry.filename] = hashlib.sha256(data).digest()
            sizes[section(entry.filename)] += entry.compress_size
    # 签名正常也不代表打入了所有必需组件。
    required = {"AndroidManifest.xml", "classes.dex", "resources.arsc", WEBRTC}
    if missing := required - payload.keys():
        raise ValueError(f"完整 APK 缺少 {sorted(missing)}")
    verify_plugins(apk, {name: plugins / f"{name}.alp" for name in BUNDLED_PLUGINS})
    size = apk.stat().st_size
    # 总大小与各文件之差包含目录、填充、签名块及签名文件。
    sizes["签名及 ZIP 结构"] = size - sum(sizes.values())
    print(f"{apk.name} 共 {size} 字节，SHA-256={file_digest(apk)}")
    print("包内字节数 " + "，".join(f"{name}={count}" for name, count in sorted(sizes.items())))
    return payload


def debug_fingerprint() -> str:
    # 与独立调试签名检查脚本共用仓库里的指纹。
    lines = DEBUG_KEYSTORE.with_name("debug.keystore.fingerprint").read_text(encoding="utf-8").splitlines()
    digest = next((s.replace(":", "").lower() for s in lines if s and not s.startswith("#")), "")
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ValueError("固定调试签名指纹无效")
    return digest


def verify_signer(apk: Path, variant: str) -> str:
    digest = signing_digest(apk)
    # 正式包始终拒绝公共调试身份。
    if variant == "release" and digest == debug_fingerprint():
        raise ValueError("正式包禁止使用公共调试证书")
    if variant == "debug":
        # 应用最低版本高于 Android 6，普通验签会跳过 JAR 签名，单独验证 JDK 回退路径。
        legacy = signing_digest(apk, "--min-sdk-version", "23", "--max-sdk-version", "23")
        if digest != legacy:
            raise ValueError("APK 的 v1 签名与当前证书不一致")
    return digest


def verify_manifest(apk: Path, variant: str) -> None:
    # 直接读取二进制清单，不能根据 APK 文件名推断构建类型。
    lines = apk_badging(apk).splitlines()
    if not any(line.startswith("package: name='com.openandroidintelligence.mobile' ") for line in lines):
        raise ValueError("APK 包名错误")
    if ("application-debuggable" in lines) != (variant == "debug"):
        raise ValueError(f"{variant} 的调试属性不符合发布要求")


def verify(apk: Path, plugins: Path, variant: str) -> tuple[str, dict[str, bytes]]:
    payload = inspect_contents(apk, plugins)
    size = apk.stat().st_size
    # 超限时先输出分项大小，便于定位体积增加的来源。
    print(f"相对 018235e2 预览版节省 {PREVIEW_018235E2_BYTES - size} 字节，距上限 {MAX_APK_BYTES - size} 字节")
    check_size(size)
    subprocess.run([find_android_tool("zipalign"), "-c", "-P", "16", "4", apk], check=True)
    verify_manifest(apk, variant)
    digest = verify_signer(apk, variant)
    print(f"验签通过，签名证书 SHA-256={digest}")
    return digest, payload


def signing_environment(variant: str, original_digest: str) -> dict[str, str]:
    env = os.environ.copy()
    # 无密钥配置时，仅允许用仓库固定密钥重新签署同一身份的调试包。
    if not env.get("OAI_RELEASE_KEYSTORE"):
        if variant == "release" or original_digest != debug_fingerprint():
            raise ValueError("需要原始 APK 的发行签名密钥")
        env.update(
            OAI_RELEASE_KEYSTORE=str(DEBUG_KEYSTORE), OAI_RELEASE_KEY_ALIAS="androiddebugkey",
            OAI_RELEASE_STORE_PASSWORD="android", OAI_RELEASE_KEY_PASSWORD="android",
        )
    for name in ("OAI_RELEASE_STORE_PASSWORD", "OAI_RELEASE_KEY_ALIAS", "OAI_RELEASE_KEY_PASSWORD"):
        if not env.get(name):
            raise ValueError(f"未提供签名参数 {name}")
    # 签名前先核对选定证书，口令只经环境变量传入，失败时不打印签名命令。
    cert = subprocess.run([
        "keytool", "-exportcert", "-keystore", env["OAI_RELEASE_KEYSTORE"],
        "-storepass:env", "OAI_RELEASE_STORE_PASSWORD", "-alias", env["OAI_RELEASE_KEY_ALIAS"],
    ], capture_output=True, env=env)
    if cert.returncode or hashlib.sha256(cert.stdout).hexdigest() != original_digest:
        raise ValueError("指定密钥库无法读取或与原始 APK 证书不匹配")
    return env


def unsigned_copy(apk: Path, output: Path) -> None:
    # 重建 ZIP 自然去掉 v2/v3 签名块及旧对齐填充，保留各项原始压缩方式。
    with zipfile.ZipFile(apk) as source, zipfile.ZipFile(output, "x", compresslevel=9) as target:
        for entry in source.infolist():
            if not JAR_SIGNATURE.fullmatch(entry.filename):
                clean = zipfile.ZipInfo(entry.filename, entry.date_time)
                target.writestr(clean, source.read(entry), compress_type=entry.compress_type, compresslevel=9)


def sign(aligned: Path, signed: Path, env: dict[str, str]) -> None:
    # 保留 v1 回退及现代签名，独立 APK 无需额外的 v4 签名文件。
    result = subprocess.run([
        find_android_tool("apksigner"), "sign", "--ks", env["OAI_RELEASE_KEYSTORE"],
        "--ks-key-alias", env["OAI_RELEASE_KEY_ALIAS"],
        "--ks-pass", "env:OAI_RELEASE_STORE_PASSWORD", "--key-pass", "env:OAI_RELEASE_KEY_PASSWORD",
        "--v1-signing-enabled", "true", "--v2-signing-enabled", "true", "--v3-signing-enabled", "true",
        "--v4-signing-enabled", "false", "--out", signed, aligned,
    ], capture_output=True, env=env)
    if result.returncode:
        raise ValueError(f"最终 APK 签名失败，退出码 {result.returncode}")


def optimize(apk: Path, plugins: Path, variant: str, output: Path) -> None:
    # 先验证原包的签名和内容，防止重新签署来源不一致的文件。
    if output.exists() or output.is_symlink():
        raise ValueError("输出路径已存在，请另选目录以保留原包")
    original = verify_signer(apk, variant)
    verify_manifest(apk, variant)
    env = signing_environment(variant, original)
    before = inspect_contents(apk, plugins)
    # 临时文件独立于上传目录，原始签名 APK 始终只读。
    trash = REPOSITORY_ROOT / ".worktrees/trash"
    trash.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="distribution-apk-", dir=trash))
    unsigned, aligned, signed = work / "unsigned.apk", work / "aligned.apk", work / "signed.apk"
    unsigned_copy(apk, unsigned)
    print("正在用 Zopfli 重压缩并进行 16 KiB 对齐", flush=True)
    subprocess.run([find_android_tool("zipalign"), "-z", "-P", "16", "4", unsigned, aligned], check=True)
    sign(aligned, signed, env)
    digest, after = verify(signed, plugins, variant)
    # 最终签名不得意外改变任意非签名条目的名称或内容。
    if original != digest or before != after:
        raise ValueError("重压缩前后签名身份或包内文件内容不一致")
    if variant == "debug" and not os.environ.get("OAI_RELEASE_KEYSTORE"):
        subprocess.run(["bash", Path(__file__).with_name("verify-debug-signing.sh"), signed], check=True)
    output.parent.mkdir(parents=True, exist_ok=True)
    with signed.open("rb") as source, output.open("xb") as destination:
        shutil.copyfileobj(source, destination)
    # CI 暂存目录可能位于不同的文件系统，核对实际交付的字节。
    if file_digest(output) != file_digest(signed):
        raise ValueError("发布目录 APK 与验签文件不一致")
    print(f"重压缩节省 {apk.stat().st_size - output.stat().st_size} 字节，最终产物 {output}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("optimize", "verify"):
        command = commands.add_parser(name)
        command.add_argument("--apk", type=Path, required=True)
        command.add_argument("--plugins", type=Path, required=True)
        command.add_argument("--variant", choices=("debug", "release"), required=True)
        if name == "optimize":
            command.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "optimize":
        optimize(args.apk, args.plugins, args.variant, args.output)
    else:
        verify(args.apk, args.plugins, args.variant)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        print(f"分发 APK 检查失败，{error}", file=sys.stderr)
        sys.exit(1)
