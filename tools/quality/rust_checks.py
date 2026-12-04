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


def cargo_diagnostics(root, config_dir, target, cargo_args):
    command = [
        "cargo", "+1.90.0", "clippy", "--manifest-path", "plugins/Cargo.toml",
        "--locked", "--offline", "--message-format=json", *cargo_args, "--", "-A", "clippy::all",
    ]
    for lint in RUST_LINTS:
        command.extend(("--force-warn", lint))
    env = {
        **os.environ,
        "CARGO_TARGET_DIR": str(root / ".toolchains/code-quality/rust-target"),
        "CLIPPY_CONF_DIR": str(config_dir / "tools/quality"),
    }
    result = subprocess.run(command, cwd=target, env=env, capture_output=True, text=True, check=False)
    output = [json.loads(line) for line in result.stdout.splitlines()]
    messages = [item["message"] for item in output if item.get("reason") == "compiler-message"]
    if result.returncode and not any(item["level"] == "error" for item in messages):
        # 构建脚本失败时 Cargo 可能只在标准错误流给出原因。
        raise RuntimeError(f"Clippy 未能检查插件。请确认 Rust 1.90.0 的 clippy 与 WASM 目标已安装。\n{result.stderr}")
    return messages


def plugin_diagnostics(root, config_dir, target):
    # 本地测试与 WASM 生产构建会编译不同的条件分支。
    yield from cargo_diagnostics(root, config_dir, target, ("--all-targets",))
    yield from cargo_diagnostics(root, config_dir, target, ("--target", "wasm32-unknown-unknown", "--release"))


def rust_findings(root, config_dir, target, paths):
    if not (target / "plugins/Cargo.toml").is_file():
        return
    findings = set()
    for message in plugin_diagnostics(root, config_dir, target):
        data = message.get("code") or {}
        kind = message["level"]
        if kind != "error" and data.get("code") not in RUST_LINTS:
            continue
        span = next((span for span in message["spans"] if span["is_primary"]), None)
        path = f"plugins/{span['file_name']}" if span else "plugins/Cargo.toml"
        if path in paths or kind == "error":
            line = span["line_start"] if span else 1
            findings.add(Finding(path, line, data.get("code", "rustc"), message["message"]))
    yield from sorted(findings)
