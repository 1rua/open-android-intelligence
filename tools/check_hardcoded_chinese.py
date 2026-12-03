#!/usr/bin/env python3
"""
源码级硬编码中文扫描器 (Hardcoded Chinese Text Scanner)

功能:
  秒级扫描 Kotlin/Compose 源码中的硬编码中文，支持 4 级白名单/豁免体系:
    Level 1: 行内注释 // i18n-ignore 或 // i18n-exempt: <reason>
    Level 2: 注解 @file:Suppress("HardcodedChineseText") 或 @Suppress("HardcodedChineseText")
    Level 3: 语法模式自动豁免 (Log.*, GatewayLog.*, check, require, checkNotNull, throw, error)
    Level 4: 中央基线文件 (apps/android/ci/i18n-baseline.json)

退出码:
  0: 扫描通过 (无未豁免硬编码)
  1: 发现未豁免硬编码中文违规
  2: 无法读取 Kotlin 源码
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from collections import Counter
from collections.abc import Iterator
from pathlib import Path

# CLI 和按文件路径加载的调用者都从入口所在目录查找同级词法模块。
_TOOLS_DIR = str(Path(__file__).resolve().parent)
if _TOOLS_DIR not in sys.path:
    sys.path.insert(0, _TOOLS_DIR)

from kotlin_lex import iter_string_literals, kotlin_delimiter_pairs, kotlin_non_code_spans, mask_kotlin_non_code

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_SCAN_DIR = REPO_ROOT / "apps/android"
DEFAULT_BASELINE_PATH = REPO_ROOT / "apps/android/ci/i18n-baseline.json"

CHINESE_CHAR_PATTERN = re.compile(r"[\u4e00-\u9fa5]")

# Level 1: 行内/行首注释豁免标记
INLINE_EXEMPT_PATTERN = re.compile(r"//.*(?:i18n-ignore|i18n-exempt)")

# Level 2: 注解声明抑制标记
FILE_SUPPRESS_PATTERN = re.compile(r"@file:Suppress\([^)]*\"HardcodedChineseText\"[^)]*\)")
BLOCK_SUPPRESS_PATTERN = re.compile(r"@(?:kotlin\.)?Suppress\s*\(([^)]*\"HardcodedChineseText\"[^)]*)\)")

# Level 3: 语法模式自动豁免正则
SYNTAX_LOG_PATTERN = re.compile(r"\b(?:[A-Za-z0-9_]*Log|Timber)\.[a-zA-Z0-9_]+\s*\(")
SYNTAX_CHECK_REQUIRE_PATTERN = re.compile(r"\b(?:check|require|checkNotNull|requireNotNull|assert|error)\s*(?:\(|\{)")
SYNTAX_THROW_PATTERN = re.compile(r"\bthrow\s+[A-Za-z0-9_.]*(?:\(|\s+|$)")
SYNTAX_DEPRECATED_PATTERN = re.compile(r"@Deprecated\s*\(")

CONTINUATION_OPERATORS = (",", "=", "+", "-", "*", "/", "%", "&&", "||", "?:", "->", ".", "\\", "(")


class KotlinSourceReadError(RuntimeError):
    """无法完成 Kotlin 源码扫描。"""


class HardcodedFinding:
    def __init__(
        self,
        file_path: Path,
        line_number: int,
        content: str,
        is_exempt: bool = False,
        exempt_reason: str | None = None,
    ):
        self.file_path = file_path
        self.line_number = line_number
        self.content = content
        self.is_exempt = is_exempt
        self.exempt_reason = exempt_reason

    @property
    def relative_path(self) -> str:
        try:
            return str(self.file_path.relative_to(REPO_ROOT))
        except ValueError:
            return str(self.file_path)

    def __repr__(self) -> str:
        return f"[{self.relative_path}:{self.line_number}:{self.content}]"


def compute_suppression_spans(text: str) -> list[tuple[int, int]] | str:
    """按声明的字符区间计算注解抑制，避免把同行或下一行的其他声明一并豁免。"""
    code = mask_kotlin_non_code(text)
    for match in FILE_SUPPRESS_PATTERN.finditer(text):
        if code[match.start()] == "@":
            return "ALL"

    pairs = kotlin_delimiter_pairs(code)
    lexical_spans = {start: (kind, end) for kind, start, end in kotlin_non_code_spans(text)}
    declarations = re.compile(r"\b(?:val|var|fun|class|interface|object|typealias)\b")
    suppressed: list[tuple[int, int]] = []
    for annotation in BLOCK_SUPPRESS_PATTERN.finditer(text):
        if code[annotation.start()] != "@":
            continue
        declaration = declarations.search(code, annotation.end())
        if declaration is None or any(
            kind in {"string", "char"} and annotation.end() <= start < declaration.start()
            for start, (kind, _) in lexical_spans.items()
        ):
            continue
        end = _declaration_end(code, declaration, pairs, lexical_spans)
        suppressed.append((annotation.start(), end))
    return suppressed


def _declaration_end(
    code: str, declaration: re.Match[str], pairs: dict[int, int], lexical_spans: dict[int, tuple[str, int]],
) -> int:
    index, tail = declaration.start(), ""
    block_declaration = declaration.group() in {"fun", "class", "interface", "object"}
    while index < len(code):
        if index in lexical_spans:
            kind, index = lexical_spans[index]
            if kind in {"string", "char"}:
                tail += "字面量"
            continue
        char = code[index]
        if char in ";}":
            break
        if char in "([{":
            if index not in pairs:
                break
            end = pairs[index] + 1
            # 块声明在主体结束时终止，表达式声明继续扫描。
            if char == "{" and block_declaration and "=" not in tail:
                return end
            tail += code[end - 1]
            index = end
            continue
        if char == "\n":
            next_code = code[index + 1:].lstrip()
            if not (tail.rstrip().endswith(CONTINUATION_OPERATORS) or next_code.startswith(("{", ".", "?."))):
                break
            index += 1
            continue
        tail += char
        index += 1
    return index


def _message_argument_spans(
    code: str, pairs: dict[int, int], opening: int, function_name: str,
) -> Iterator[tuple[int, int]]:
    # 参数可以按名称换序，仅按真实归属豁免该参数。
    message_name = "message" if function_name == "error" else "lazyMessage"
    message_position = 0 if function_name == "error" else 1
    closing, argument_start = pairs[opening], opening + 1
    index, argument_index = argument_start, 0
    while index <= closing:
        if index == closing or code[index] == ",":
            named = re.match(r"\s*([A-Za-z_]\w*)\s*=(?!=)", code[argument_start:index])
            is_message = named.group(1) == message_name if named else argument_index == message_position
            if is_message:
                yield argument_start, index
            argument_start = index + 1
            argument_index += 1
        index = pairs[index] + 1 if index in pairs else index + 1


def _assertion_spans(code: str, pairs: dict[int, int]) -> Iterator[tuple[int, int, str]]:
    reason = "check/require/assert/error"
    for match in SYNTAX_CHECK_REQUIRE_PATTERN.finditer(code):
        opening = match.end() - 1
        if opening not in pairs:
            continue
        closing = pairs[opening]
        if code[opening] == "{":
            yield opening + 1, closing, reason
            continue
        function_name = match.group(0).split("(", 1)[0].strip()
        for start, end in _message_argument_spans(code, pairs, opening, function_name):
            yield start, end, reason
        trailing = closing + 1
        while trailing < len(code) and code[trailing].isspace():
            trailing += 1
        if function_name != "error" and trailing in pairs and code[trailing] == "{":
            yield trailing + 1, pairs[trailing], reason


def _call_spans(code: str, pairs: dict[int, int], patterns) -> Iterator[tuple[int, int, str]]:
    for pattern, reason in patterns:
        for match in pattern.finditer(code):
            opening = match.end() - 1
            if opening in pairs and code[opening] == "(":
                yield opening + 1, pairs[opening], reason


def syntax_exemption_spans(text: str) -> list[tuple[int, int, str]]:
    """只豁免实际调用参数或消息 lambda 内的文字，闭合后恢复界面文案检查。"""
    code = mask_kotlin_non_code(text)
    pairs = kotlin_delimiter_pairs(code)
    spans = list(_call_spans(code, pairs, ((SYNTAX_LOG_PATTERN, "Log.*"),)))
    spans.extend(_assertion_spans(code, pairs))
    spans.extend(_call_spans(code, pairs, ((SYNTAX_THROW_PATTERN, "throw"), (SYNTAX_DEPRECATED_PATTERN, "@Deprecated"))))
    return spans


def _inline_exempt_lines(text: str, spans: list[tuple[str, int, int]]) -> set[int]:
    # URL 或字符串中的标记不算豁免，整行标记也作用于下一行。
    lines = text.splitlines()
    exempt = set()
    for kind, start, end in spans:
        if kind != "line_comment" or not INLINE_EXEMPT_PATTERN.search(text[start:end]):
            continue
        line = text.count("\n", 0, start) + 1
        exempt.add(line)
        if lines[line - 1].strip().startswith("//"):
            exempt.add(line + 1)
    return exempt


def _exemption_reason(
    position: int, lines: range, suppression: list[tuple[int, int]], inline: set[int],
    syntax: list[tuple[int, int, str]],
) -> str | None:
    if any(start <= position < end for start, end in suppression):
        return "suppress"
    if any(line in inline for line in lines):
        return "inline_comment"
    return next((f"syntax_{reason}" for start, end, reason in syntax if start <= position < end), None)


def extract_strings_from_kotlin_file(file_path: Path) -> list[HardcodedFinding]:
    """分析文件内的字面量和豁免，读取失败时报告具体文件。"""
    try:
        text = file_path.read_text(encoding="utf-8")
    except (OSError, UnicodeError) as error:
        raise KotlinSourceReadError(f"无法读取文件 {file_path}: {error}") from error

    suppression = compute_suppression_spans(text)
    if suppression == "ALL":
        return []
    lexical_spans = kotlin_non_code_spans(text)
    inline = _inline_exempt_lines(text, lexical_spans)
    syntax = syntax_exemption_spans(text)
    findings = []
    for literal in iter_string_literals(text, lexical_spans):
        if not CHINESE_CHAR_PATTERN.search(literal.text):
            continue
        reason = _exemption_reason(literal.offset, literal.lines, suppression, inline, syntax)
        display = literal.source_text
        if literal.raw:
            display = display.strip().replace("\n", " ")[:60]
        findings.append(HardcodedFinding(file_path, literal.lines.start, display, reason is not None, reason))
    return findings


def load_baseline(baseline_file: Path) -> Counter[tuple[str, str]]:
    """加载 Level 4 基线并统计各 (file, text) 的已豁免出现次数配额。"""
    if not baseline_file.is_file():
        return Counter()

    try:
        data = json.loads(baseline_file.read_text(encoding="utf-8"))
        if not isinstance(data, dict) or not isinstance(entries := data.get("entries", []), list):
            raise ValueError("基线需包含 entries 列表")
        pool: Counter[tuple[str, str]] = Counter()
        for entry in entries:
            if not isinstance(entry, dict):
                raise ValueError("基线条目必须是对象")
            filename, text = entry.get("file", ""), entry.get("text", "")
            if not isinstance(filename, str) or not isinstance(text, str):
                raise ValueError("基线条目的 file 和 text 必须是字符串")
            filename = filename.strip().removeprefix("./")
            if filename and text:
                pool[(filename, text)] += 1
        return pool
    except (OSError, ValueError) as error:
        print(f"警告: 解析基线文件失败 ({error})，将不加载基线。", file=sys.stderr)
        return Counter()


def generate_baseline_file(findings: list[HardcodedFinding], target_file: Path):
    """基于当前未豁免的硬编码文案一键生成或更新中央基线文件。"""
    target_file.parent.mkdir(parents=True, exist_ok=True)
    entries = []
    for idx, f in enumerate(findings, 1):
        if not f.is_exempt:
            entries.append(
                {
                    "id": f"I18N-{idx:04d}",
                    "file": f.relative_path,
                    "line": f.line_number,
                    "text": f.content,
                    "action": "PENDING_MIGRATION",
                }
            )

    payload = {
        "$schema": "i18n-baseline-v1",
        "version": 1,
        "summary": {
            "total_entries": len(entries),
            "unique_texts": len(set(e["text"] for e in entries)),
        },
        "entries": entries,
    }
    target_file.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"✅ 已成功生成/更新基线文件: {target_file} (收录 {len(entries)} 条存量硬编码)")


def kotlin_source_files(paths: list[Path]) -> list[Path]:
    """枚举生产源码，并在进入目录前排除测试与派生产物。"""
    excluded = {"test", "androidTest", "build", ".gradle", "node_modules", "dist", ".git"}
    files: set[Path] = set()
    for path in paths:
        if path.is_file() and path.suffix == ".kt":
            files.add(path)
        elif path.is_dir():
            for directory, names, filenames in os.walk(path):
                names[:] = sorted(name for name in names if name not in excluded)
                files.update(Path(directory) / name for name in filenames if name.endswith(".kt"))
    return sorted(files)


def scan_codebase(
    target_paths: list[Path] | None = None,
    baseline_file: Path = DEFAULT_BASELINE_PATH,
    verbose: bool = False,
) -> tuple[list[HardcodedFinding], list[HardcodedFinding]]:
    """扫描指定路径或默认源码树，返回 (未豁免违规列表, 已豁免列表)。"""
    kt_files = kotlin_source_files(target_paths or [DEFAULT_SCAN_DIR])

    baseline_pool = load_baseline(baseline_file)
    violations: list[HardcodedFinding] = []
    exemptions: list[HardcodedFinding] = []

    for f_path in sorted(kt_files):
        file_findings = extract_strings_from_kotlin_file(f_path)
        for finding in file_findings:
            if finding.is_exempt:
                exemptions.append(finding)
                continue

            # 检查 Level 4: 基线池匹配
            key = (finding.relative_path, finding.content)
            if baseline_pool[key] > 0:
                baseline_pool[key] -= 1
                finding.is_exempt = True
                finding.exempt_reason = "baseline"
                exemptions.append(finding)
            else:
                violations.append(finding)

    return violations, exemptions


def main() -> int:
    parser = argparse.ArgumentParser(description="源码级硬编码中文扫描器与门禁工具")
    parser.add_argument("paths", nargs="*", help="指定扫描的文件或目录 (默认: apps/android)")
    parser.add_argument("--baseline", default=str(DEFAULT_BASELINE_PATH), help="指定中央基线文件路径")
    parser.add_argument("--generate-baseline", help="根据当前扫描结果直接输出到指定基线 JSON 文件")
    parser.add_argument("--verbose", "-v", action="store_true", help="输出详细豁免信息")
    args = parser.parse_args()
    try:
        return _run_scan(args)
    except KotlinSourceReadError as error:
        print(f"扫描失败: {error}", file=sys.stderr)
        return 2


def _run_scan(args: argparse.Namespace) -> int:
    targets = [Path(p).resolve() for p in args.paths] if args.paths else None
    baseline_path = Path(args.baseline).resolve()

    if args.generate_baseline:
        out_baseline = Path(args.generate_baseline).resolve()
        # 生成基线时忽略已有基线匹配，只应用 Level 1~3
        violations, _ = scan_codebase(targets, baseline_file=Path("/non_existent_baseline.json"))
        generate_baseline_file(violations, out_baseline)
        return 0

    violations, exemptions = scan_codebase(targets, baseline_file=baseline_path, verbose=args.verbose)

    if args.verbose:
        print(f"=== 硬编码中文豁免清单 (共 {len(exemptions)} 处) ===")
        for ex in exemptions[:30]:
            print(f"  [豁免: {ex.exempt_reason}] {ex.relative_path}:{ex.line_number}: {ex.content}")
        if len(exemptions) > 30:
            print(f"  ... 及其余 {len(exemptions) - 30} 处豁免")

    if violations:
        print(f"\n❌ [门禁阻断] 检出 {len(violations)} 处未豁免的硬编码中文违规:\n", file=sys.stderr)
        for v in violations:
            print(f"[{v.relative_path}:{v.line_number}:{v.content}]", file=sys.stderr)
        print(
            f"\n处置建议: 1. 迁移至 strings_*.xml; 2. 行内添加 // i18n-ignore; 3. 添加 @Suppress; 4. 登记基线。",
            file=sys.stderr,
        )
        return 1

    print(f"✅ 源码级硬编码中文扫描通过! (已豁免/基线承接: {len(exemptions)} 处, 新增违规: 0 处)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
