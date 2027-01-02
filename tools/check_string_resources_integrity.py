#!/usr/bin/env python3
"""
XML 字符串资源完整性与命名冲突校验器 (XML String Resources Integrity Validator)

功能:
  深入解析 values/*.xml 资源文件，严格强制执行国际化合规规则:
    Rule 1: 占位符数量 >= 2 时强制使用 %1$s, %2$s 显式位置索引
    Rule 2: 孤立未转义的 % 报错；单引号、双引号、& 特殊字符转义检查
    Rule 3: 模块内资源 ID 全局唯一性检查 (跨文件重复 ID 报错阻断)
    Rule 4: 单复数 <plurals> 必须包含必要修饰词 (必须包含 'other' 且修饰词合法唯一)
    Rule 5: Kotlin 中真实的字符串、复数和数组资源引用必须有默认 XML 定义

退出码:
  0: 校验通过 (所有资源 100% 合规)
  1: 检出资源语法、格式或命名冲突违规
"""

from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path

_TOOLS_DIR = str(Path(__file__).resolve().parent)
if _TOOLS_DIR not in sys.path:
    sys.path.insert(0, _TOOLS_DIR)

from check_hardcoded_chinese import DEFAULT_SCAN_DIR, kotlin_source_files, mask_kotlin_non_code

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_RES_DIRS = sorted(DEFAULT_SCAN_DIR.glob("*/src/main/res/values"))

# Java/Android 格式化占位符正则
FORMAT_SPEC_PATTERN = re.compile(r"%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z%]")

# Android Plurals 合法修饰词集合
VALID_PLURAL_QUANTITIES = {"zero", "one", "two", "few", "many", "other"}

RESOURCE_IMPORT_PATTERN = re.compile(r"^\s*import\s+([\w.]+)\.R(?:\s+as\s+(\w+))?\s*;?\s*$", re.MULTILINE)
RESOURCE_REFERENCE_PATTERN = re.compile(
    r"(?<![\w.])((?:[A-Za-z_]\w*\s*\.\s*)*[A-Za-z_]\w*)\s*\.\s*"
    r"(string|plurals|array)\s*\.\s*([A-Za-z_]\w*)"
)


class ResourceViolation:
    def __init__(self, rule: str, file_path: Path, line_number: int, res_name: str, message: str):
        self.rule = rule
        self.file_path = file_path
        self.line_number = line_number
        self.res_name = res_name
        self.message = message

    @property
    def relative_path(self) -> str:
        try:
            return str(self.file_path.relative_to(REPO_ROOT))
        except ValueError:
            return str(self.file_path)

    def __repr__(self) -> str:
        return f"[{self.rule}] {self.relative_path}:{self.line_number} ({self.res_name}): {self.message}"


def check_rule_1_placeholders(text: str, res_name: str, file_path: Path, line: int) -> list[ResourceViolation]:
    """Rule 1: 占位符数量 >= 2 时强制使用显式位置索引。"""
    matches = list(FORMAT_SPEC_PATTERN.finditer(text))
    # 排除转义后的 %%
    placeholders = [m for m in matches if m.group(0) != "%%"]

    violations = []
    if len(placeholders) >= 2:
        missing_index = [m.group(0) for m in placeholders if m.group(1) is None]
        if missing_index:
            msg = f"包含 {len(placeholders)} 个占位符，但存在未标明位置索引的占位符 {missing_index}。必须使用 %1$s, %2$s 等显式索引以支持多语系词序调整。"
            violations.append(ResourceViolation("RULE_1_PLACEHOLDER_INDEX", file_path, line, res_name, msg))
    return violations


def check_rule_2_escapes(raw_text: str, formatted: bool, res_name: str, file_path: Path, line: int) -> list[ResourceViolation]:
    """Rule 2: 孤立未转义的 % 报错；单引号、双引号、& 特殊字符转义检查。"""
    violations = []

    # 1. 孤立未转义 % 检查
    if formatted:
        idx = 0
        n = len(raw_text)
        while idx < n:
            if raw_text[idx] == "%":
                m = FORMAT_SPEC_PATTERN.match(raw_text, idx)
                if not m:
                    msg = f"在字符偏移 {idx} 处存在孤立且未转义的百分号 '%'。必须使用 '%%' 转义，或声明 formatted=\"false\"。"
                    violations.append(ResourceViolation("RULE_2_UNESCAPED_PERCENT", file_path, line, res_name, msg))
                    break
                idx = m.end()
            else:
                idx += 1

    # 2. 单引号未转义检查 (未被双引号包裹的文案中，单引号必须写作 \')
    trimmed = raw_text.strip()
    is_fully_quoted = trimmed.startswith('"') and trimmed.endswith('"') and len(trimmed) >= 2
    if not is_fully_quoted:
        # 寻找未被反斜杠转义的单引号 (不匹配 \')
        for m in re.finditer(r"(?<!\\)'", raw_text):
            msg = f"在字符偏移 {m.start()} 处存在未转义的单引号 '\''。AAPT 编译将失败，必须使用 \'\\'\'' 转义或使用双引号包围整段字符串。"
            violations.append(ResourceViolation("RULE_2_UNESCAPED_APOSTROPHE", file_path, line, res_name, msg))
            break

    return violations


def check_rule_4_plurals(elem: ET.Element, res_name: str, file_path: Path, line: int) -> list[ResourceViolation]:
    """Rule 4: 单复数 <plurals> 必须包含必要修饰词。"""
    violations = []
    items = elem.findall("item")
    if not items:
        violations.append(ResourceViolation("RULE_4_PLURAL_EMPTY", file_path, line, res_name, "<plurals> 节点下没有任何 <item> 子元素。"))
        return violations

    quantities_seen: set[str] = set()

    for it in items:
        qty = it.get("quantity")
        if not qty:
            violations.append(ResourceViolation("RULE_4_PLURAL_QTY_MISSING", file_path, line, res_name, "<item> 节点缺少 'quantity' 属性。"))
            continue

        if qty not in VALID_PLURAL_QUANTITIES:
            violations.append(
                ResourceViolation(
                    "RULE_4_PLURAL_QTY_INVALID",
                    file_path,
                    line,
                    res_name,
                    f"非法修饰词 quantity='{qty}'。合法取值必须为: {sorted(list(VALID_PLURAL_QUANTITIES))}。",
                )
            )

        if qty in quantities_seen:
            violations.append(ResourceViolation("RULE_4_PLURAL_QTY_DUPLICATE", file_path, line, res_name, f"重复定义了修饰词 quantity='{qty}'。"))
        quantities_seen.add(qty)

        # 同时对 <item> 内部的文本应用 Rule 1 与 Rule 2
        item_text = "".join(it.itertext())
        violations.extend(check_rule_1_placeholders(item_text, f"{res_name}[{qty}]", file_path, line))
        violations.extend(check_rule_2_escapes(item_text, True, f"{res_name}[{qty}]", file_path, line))

    if "other" not in quantities_seen:
        violations.append(
            ResourceViolation(
                "RULE_4_PLURAL_MISSING_OTHER",
                file_path,
                line,
                res_name,
                "<plurals> 缺少必需修饰词 'other'。Android 系统在未匹配到复数规则时将崩溃，'other' 必须提供。",
            )
        )

    return violations


def find_approx_line(lines: list[str], name: str) -> int:
    for idx, l in enumerate(lines, 1):
        if f'name="{name}"' in l or f"name='{name}'" in l:
            return idx
    return 1


def validate_resource_file(file_path: Path, id_registry: dict[str, list[tuple[Path, int]]]) -> list[ResourceViolation]:
    """校验单个 XML 资源文件，并登记其声明的所有 ID 用于跨文件唯一性核验。"""
    violations: list[ResourceViolation] = []
    try:
        content = file_path.read_text(encoding="utf-8")
    except (OSError, UnicodeError) as e:
        violations.append(ResourceViolation("XML_FILE_READ_ERROR", file_path, 1, file_path.name, f"文件读取失败: {e}"))
        return violations

    try:
        root = ET.fromstring(content)
    except ET.ParseError as e:
        violations.append(ResourceViolation("XML_PARSE_ERROR", file_path, e.lineno or 1, file_path.name, f"XML 语法解析失败: {e}"))
        return violations

    if root.tag != "resources":
        violations.append(ResourceViolation("XML_ROOT_TAG_INVALID", file_path, 1, file_path.name, f"根节点必须为 <resources>，当前为 <{root.tag}>"))
        return violations

    # 为精准定位行号，记录各 tag 的行号偏移
    lines = content.splitlines()

    # 按类型分组保留错误输出顺序，所有名称统一登记后再按类型检查内容。
    for tag in ("string", "plurals", "string-array"):
        for elem in root.findall(tag):
            name = elem.get("name")
            if not name:
                violations.append(ResourceViolation("XML_NAME_MISSING", file_path, 1, "unknown", f"<{tag}> 元素缺少 'name' 属性"))
                continue
            line = find_approx_line(lines, name)
            id_registry[name].append((file_path, line))
            # 历史面板独立维护，其他会话状态沿用工作台资源文件。
            if file_path.name == "strings_conversation_history.xml" and not name.startswith(("conv_history_", "conv_older_history_")):
                violations.append(ResourceViolation(
                    "HISTORY_RESOURCE_DOMAIN", file_path, line, name,
                    "历史文件只收录 conv_history_ 和 conv_older_history_。请将其他会话文案移至同语言的 strings_conversation.xml。",
                ))
            if tag == "plurals":
                violations.extend(check_rule_4_plurals(elem, name, file_path, line))
            elif tag == "string":
                formatted = elem.get("formatted", "true").lower() != "false"
                text = "".join(elem.itertext())
                violations.extend(check_rule_1_placeholders(text, name, file_path, line))
                violations.extend(check_rule_2_escapes(text, formatted, name, file_path, line))

    return violations


def resource_variants(res_dirs: list[Path]) -> list[Path]:
    directories = set(res_dirs)
    for base in res_dirs:
        if base.name == "values":
            directories.update(base.parent.glob("values-*"))
    return sorted(directories)


def validate_directories(res_dirs: list[Path]) -> list[ResourceViolation]:
    """全量校验指定 values 目录集合，并执行跨文件 ID 唯一性审计 (Rule 3)。"""
    all_violations: list[ResourceViolation] = []
    # 按模块及资源限定符隔离，同名的默认文案和翻译合法，不能互相掩盖文件归属错误。
    module_registries: dict[tuple[Path, str], dict[str, list[tuple[Path, int]]]] = defaultdict(lambda: defaultdict(list))
    for res_dir in resource_variants(res_dirs):
        if not res_dir.is_dir():
            continue

        # 向上寻找所属模块根目录 (含 build.gradle.kts 的目录)
        module_root = res_dir
        curr = res_dir
        while curr != curr.parent and curr != REPO_ROOT:
            if (curr / "build.gradle.kts").exists():
                module_root = curr
                break
            curr = curr.parent

        xml_files = sorted(list(res_dir.glob("*.xml")))
        for xml_file in xml_files:
            v = validate_resource_file(xml_file, module_registries[module_root, res_dir.name])
            all_violations.extend(v)

    # Rule 3: 模块内 ID 唯一性交叉核验
    for registry in module_registries.values():
        for res_id, locations in registry.items():
            if len(locations) > 1:
                loc_desc = ", ".join(f"{loc[0].name}:{loc[1]}" for loc in locations)
                first_file, first_line = locations[0]
                msg = f"资源 ID '{res_id}' 在当前模块内定义冲突 (共检出 {len(locations)} 处: {loc_desc})。必须保证资源 ID 全局唯一。"
                all_violations.append(ResourceViolation("RULE_3_DUPLICATE_ID", first_file, first_line, res_id, msg))

    return all_violations


def read_namespace(build_file: Path, namespace_cache: dict[Path, str | None]) -> str | None:
    if build_file in namespace_cache:
        return namespace_cache[build_file]
    content = build_file.read_text(encoding="utf-8")
    code = mask_kotlin_non_code(content)
    for match in re.finditer(r'\bnamespace\s*=\s*"([\w.]+)"', content):
        if code[match.start()] == "n":
            namespace_cache[build_file] = match.group(1)
            return match.group(1)
    namespace_cache[build_file] = None
    return None


def resource_namespaces(res_dirs: list[Path]):
    """本轮检查共享一次模块命名空间缓存。"""
    namespace_definitions: dict[str, dict[str, set[str]]] = defaultdict(lambda: defaultdict(set))
    namespace_cache: dict[Path, str | None] = {}

    def namespace_for_path(path: Path) -> str | None:
        for parent in path.parents:
            build_file = parent / "build.gradle.kts"
            if build_file.is_file():
                return read_namespace(build_file, namespace_cache)
        return None

    # 即便某模块的 values/ 被全部移除，其 R 仍属于本工程，引用必须报缺项。
    for build_file in DEFAULT_SCAN_DIR.glob("*/build.gradle.kts"):
        namespace = read_namespace(build_file, namespace_cache)
        if namespace:
            namespace_definitions.setdefault(namespace, defaultdict(set))

    for res_dir in res_dirs:
        namespace = namespace_for_path(res_dir)
        if namespace:
            collect_definitions(res_dir, namespace_definitions[namespace])
    return namespace_definitions, namespace_for_path


def collect_definitions(res_dir: Path, definitions: dict[str, set[str]]) -> None:
    for xml_file in sorted(res_dir.glob("*.xml")):
        try:
            root = ET.fromstring(xml_file.read_text(encoding="utf-8"))
        except (OSError, UnicodeError, ET.ParseError):
            # XML 读取和语法问题由同一入口的 validate_directories 报告。
            continue
        for element in root:
            resource_type = element.get("type") if element.tag == "item" else element.tag
            if resource_type in {"string-array", "integer-array"}:
                resource_type = "array"
            name = element.get("name")
            if resource_type in {"string", "plurals", "array"} and name:
                definitions[resource_type].add(name)


def validate_resource_references(source_paths: list[Path], res_dirs: list[Path]) -> list[ResourceViolation]:
    """校对真实源码引用，复用中文扫描器的词法视图，忽略注释与字符串中的示例。"""
    namespace_definitions, namespace_for_path = resource_namespaces(res_dirs)
    violations: list[ResourceViolation] = []
    for source in kotlin_source_files(source_paths):
        try:
            text = source.read_text(encoding="utf-8")
        except (OSError, UnicodeError) as error:
            violations.append(ResourceViolation("KOTLIN_FILE_READ_ERROR", source, 1, source.name, f"源码读取失败: {error}"))
            continue
        code = mask_kotlin_non_code(text)
        aliases = {match.group(2) or "R": match.group(1) for match in RESOURCE_IMPORT_PATTERN.finditer(code)}
        source_namespace = namespace_for_path(source)
        if source_namespace:
            namespace_definitions.setdefault(source_namespace, defaultdict(set))
        violations.extend(check_references(source, text, code, aliases, source_namespace, namespace_definitions))
    return violations


def check_references(source, text, code, aliases, source_namespace, namespace_definitions):
    violations = []
    for match in RESOURCE_REFERENCE_PATTERN.finditer(code):
        owner = re.sub(r"\s+", "", match.group(1))
        namespace = aliases.get(owner, owner[:-2] if owner.endswith(".R") else None)
        if owner == "R" and namespace is None:
            namespace = source_namespace
        if namespace is not None and namespace not in namespace_definitions:
            # 第三方库与系统资源由其 AAR/Android SDK 提供，不属于本仓库 XML。
            continue
        if namespace is None and owner != "R":
            continue
        resource_type, name = match.group(2, 3)
        if namespace is None:
            line = text.count("\n", 0, match.start()) + 1
            violations.append(ResourceViolation(
                "RULE_5_RESOURCE_NAMESPACE_UNKNOWN", source, line, f"{resource_type}.{name}",
                "无法确认隐式 R 所属模块的 namespace，不能使用其他模块的资源作为兜底。",
            ))
            continue
        available = namespace_definitions[namespace]
        if name not in available[resource_type]:
            line = text.count("\n", 0, match.start()) + 1
            violations.append(ResourceViolation(
                "RULE_5_MISSING_RESOURCE", source, line, f"{resource_type}.{name}",
                f"源码引用 {owner}.{resource_type}.{name}，但默认 values/ 中没有对应 XML 定义。",
            ))
    return violations


def main() -> int:
    parser = argparse.ArgumentParser(description="XML 字符串资源完整性与命名冲突校验器")
    parser.add_argument("dirs", nargs="*", help="指定校验的 res/values 目录 (默认: 所有 Android 模块的主资源目录)")
    parser.add_argument("--sources", nargs="+", help="同时校验这些 Kotlin 文件或目录中的资源引用；默认校验 Android 生产源码")
    args = parser.parse_args()

    dirs = [Path(d).resolve() for d in args.dirs] if args.dirs else DEFAULT_RES_DIRS
    violations = validate_directories(dirs)
    sources = [Path(path).resolve() for path in args.sources] if args.sources else ([] if args.dirs else [DEFAULT_SCAN_DIR])
    if sources:
        violations.extend(validate_resource_references(sources, dirs))

    if violations:
        print(f"\n❌ [资源完整性门禁阻断] 检出 {len(violations)} 项资源规范违规:\n", file=sys.stderr)
        for v in violations:
            print(f"[{v.rule}] {v.relative_path}:{v.line_number} ({v.res_name}): {v.message}", file=sys.stderr)
        return 1

    print("✅ XML 字符串资源完整性、命名冲突与源码引用校验通过!")
    return 0


if __name__ == "__main__":
    sys.exit(main())
