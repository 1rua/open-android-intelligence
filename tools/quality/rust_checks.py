import json
import os
import subprocess

from quality.findings import Finding

RUST_LINTS = (
    "unused_imports",
    "non_snake_case",
    "non_camel_case_types",
    "non_upper_case_globals",
    "unused_must_use",
    "clippy::let_underscore_must_use",
    "clippy::map_err_ignore",
    "clippy::unused_result_ok",
    "clippy::excessive_nesting",
)


def cargo_diagnostics(root, config_dir, target):
    command = [
        "cargo", "+1.90.0", "clippy", "--manifest-path", "plugins/Cargo.toml",
        "--all-targets", "--locked", "--offline", "--message-format=json", "--", "-A", "clippy::all",
    ]
    for lint in RUST_LINTS:
        command.extend(("--force-warn", lint))
    env = {
        **os.environ,
        "CARGO_TARGET_DIR": str(root / ".toolchains/code-quality/rust-target"),
        "CLIPPY_CONF_DIR": str(config_dir / "tools/quality"),
    }
    result = subprocess.run(command, cwd=target, env=env, capture_output=True, text=True, check=False)
    messages = [json.loads(line) for line in result.stdout.splitlines()]
    if result.returncode and not any(item.get("reason") == "compiler-message" for item in messages):
        # 安装提示与构建错误直接给出，避免工具故障被当作无诊断。
        raise RuntimeError(f"Clippy 未能检查插件。请确认安装 Rust 1.90.0 的 clippy 组件。\n{result.stderr}")
    return (item["message"] for item in messages if item.get("reason") == "compiler-message")


def rust_findings(root, config_dir, target, paths):
    if not (target / "plugins/Cargo.toml").is_file():
        return
    for message in cargo_diagnostics(root, config_dir, target):
        data = message.get("code") or {}
        kind = message["level"]
        if kind != "error" and data.get("code") not in RUST_LINTS:
            continue
        span = next((span for span in message["spans"] if span["is_primary"]), None)
        path = f"plugins/{span['file_name']}" if span else "plugins/Cargo.toml"
        if path in paths or kind == "error":
            line = span["line_start"] if span else 1
            yield Finding(path, line, data.get("code", "rustc"), message["message"])
