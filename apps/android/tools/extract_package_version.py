#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import os
import plistlib
import re
import sys
import tomllib
from pathlib import Path

VERSION_PATTERN = re.compile(r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$")
IGNORED_PARTS = {".git", ".gradle", "build", "dist", "node_modules", "target", "third_party"}


def validate_version(value: object, source: Path) -> str:
    if not isinstance(value, str) or not VERSION_PATTERN.fullmatch(value.strip()):
        raise ValueError(f"{source} must contain an X.Y.Z version")
    return value.strip()


def _json_version(path: Path) -> str | None:
    payload = json.loads(path.read_text(encoding="utf-8"))
    value = payload.get("version") if isinstance(payload, dict) else None
    return validate_version(value, path) if value is not None else None


def _yaml_version(path: Path) -> str | None:
    for line in path.read_text(encoding="utf-8").splitlines():
        match = re.match(r"^version\s*:\s*['\"]?([^\s'\"#]+)", line)
        if match:
            value = match.group(1)
            flutter = re.fullmatch(
                r"((?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*))"
                r"(?:\+[0-9A-Za-z.-]+)?",
                value,
            )
            return validate_version(flutter.group(1) if flutter else value, path)
    return None


def _properties_version(path: Path) -> str | None:
    for line in path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith(("#", "!")) or "=" not in stripped:
            continue
        key, value = stripped.split("=", 1)
        if key.strip() in {"versionName", "version"}:
            return validate_version(value.strip(), path)
    return None


def _gradle_version(path: Path) -> str | None:
    source = path.read_text(encoding="utf-8")
    for line in source.splitlines():
        active_line = line.split("//", 1)[0]
        direct = re.search(r"\bversionName(?:\s*=\s*|\s+)['\"]([^'\"]+)['\"]", active_line)
        if direct:
            return validate_version(direct.group(1), path)

    # 兼容以 Gradle Properties 文件提供 versionName 的现有 Android 工程。
    for match in re.finditer(r"file\(\s*['\"]([^'\"]+\.properties)['\"]\s*\)", source):
        properties_path = (path.parent / match.group(1)).resolve()
        if properties_path.is_file():
            value = _properties_version(properties_path)
            if value is not None:
                return value
    return None


def _plist_version(path: Path) -> str | None:
    with path.open("rb") as source:
        payload = plistlib.load(source)
    value = payload.get("CFBundleShortVersionString") if isinstance(payload, dict) else None
    return validate_version(value, path) if value is not None else None


def _cargo_version(path: Path) -> str | None:
    payload = tomllib.loads(path.read_text(encoding="utf-8"))
    package = payload.get("package", {})
    value = package.get("version") if isinstance(package, dict) else None
    if isinstance(value, dict) and value.get("workspace") is True:
        for parent in path.parents:
            workspace_manifest = parent / "Cargo.toml"
            if workspace_manifest == path or not workspace_manifest.is_file():
                continue
            workspace_data = tomllib.loads(workspace_manifest.read_text(encoding="utf-8"))
            workspace = workspace_data.get("workspace", {})
            workspace_package = workspace.get("package", {}) if isinstance(workspace, dict) else {}
            inherited_version = workspace_package.get("version") if isinstance(workspace_package, dict) else None
            if isinstance(inherited_version, str):
                return validate_version(inherited_version, workspace_manifest)
    if value is None:
        workspace = payload.get("workspace", {})
        workspace_package = workspace.get("package", {}) if isinstance(workspace, dict) else {}
        value = workspace_package.get("version") if isinstance(workspace_package, dict) else None
    return validate_version(value, path) if isinstance(value, str) else None


def _usable_files(root: Path, pattern: str) -> list[Path]:
    # 在遍历前跳过产物目录和隐藏目录，避免为了找清单递归进入依赖缓存。
    found = []
    for directory, subdirs, names in os.walk(root):
        subdirs[:] = [name for name in subdirs if name not in IGNORED_PARTS and not name.startswith(".")]
        if pattern in names:
            found.append(Path(directory) / pattern)
    return sorted(found)


def _first_value(paths, reader) -> str | None:
    for path in paths:
        if path.is_file() and (value := reader(path)) is not None:
            return value
    return None


def _android_paths(root: Path):
    for directory in ("apps/android/app", "android/app", "app", ""):
        for filename in ("build.gradle.kts", "build.gradle"):
            yield root / directory / filename


def _plist_paths(root: Path):
    yield root / "Info.plist"
    ios = (root / "ios", root / "apps/ios")
    for directory in ios:
        yield directory / "Info.plist"
    for directory in ios:
        yield from _usable_files(directory, "Info.plist")


def _fallback_version(root: Path) -> str:
    # 支持把单个应用清单放在 apps/<name> 或包根目录的轻量仓库。
    for pattern, reader in (
        ("package.json", _json_version),
        ("pubspec.yaml", _yaml_version),
        ("Info.plist", _plist_version),
        ("Cargo.toml", _cargo_version),
    ):
        matches = [(path, value) for path in _usable_files(root, pattern) if (value := reader(path)) is not None]
        if len(matches) > 1:
            locations = ", ".join(str(path.relative_to(root)) for path, _ in matches)
            raise ValueError(f"Multiple application version files found: {locations}")
        if matches:
            return matches[0][1]
    raise ValueError("No supported application version file found")


def extract_package_version(root: Path, platform: str | None = None) -> str:
    root = root.resolve()
    if platform not in (None, "android"):
        raise ValueError(f"Unsupported application platform: {platform}")
    if platform == "android":
        android_version = _first_value(_android_paths(root), _gradle_version)
        if android_version is None:
            raise ValueError("No Android application version file found")
        return android_version

    # 自动检测优先级固定，不能让后续清单掩盖更高优先级清单中的非法版本。
    cargo = (root / directory / "Cargo.toml" for directory in ("src-tauri", "tauri", "app/src-tauri", ""))
    for paths, reader in (
        ([root / "package.json"], _json_version),
        (_android_paths(root), _gradle_version),
        ([root / "pubspec.yaml"], _yaml_version),
        (_plist_paths(root), _plist_version),
        (cargo, _cargo_version),
    ):
        if (value := _first_value(paths, reader)) is not None:
            return value
    return _fallback_version(root)


def main() -> None:
    parser = argparse.ArgumentParser(description="Extract the application package X.Y.Z version")
    parser.add_argument("--platform", choices=("android",), help="Select an application platform in a multi-app repository")
    parser.add_argument("project_root", nargs="?", type=Path, default=Path.cwd())
    args = parser.parse_args()
    print(extract_package_version(args.project_root, args.platform))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, json.JSONDecodeError, tomllib.TOMLDecodeError, plistlib.InvalidFileException) as error:
        print(str(error), file=sys.stderr)
        raise SystemExit(1)
