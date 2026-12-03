import re
from collections import Counter
from dataclasses import dataclass
from difflib import SequenceMatcher

from quality.declaration_lines import previous_declarations, source_layout

FILE_LENGTH = "file-length"
MAX_FILE_LINES = 500
MAX_FUNCTION_LINES = 50
MAX_COMPLEXITY = 10
MAX_NESTING = 4

# 不同检查器的行数口径不同，从已固定版本的诊断中读取它们各自的实测值。
FUNCTION_LENGTH = {
    "function-length": re.compile(r"^实际为 (\d+)，上限为 \d+$"),
    "LongMethod": re.compile(r"^The function .+ is too long \((\d+)\)\. The maximum length is \d+\.$"),
    "MethodLengthCheck": re.compile(r"^Method .+ length is (\d+) lines \(max allowed is \d+\)\.$"),
    "max-lines-per-function": re.compile(r"^.+ has too many lines \((\d+)\)\. Maximum allowed is \d+\.$"),
}


@dataclass(frozen=True, order=True)
class Finding:
    path: str
    line: int
    rule: str
    message: str
    end: int = 0


def file_length(path, lines):
    if len(lines) <= MAX_FILE_LINES:
        return []
    # 说明实际行数和统一上限，文件缩短时可与原版本比较。
    message = f"文件有 {len(lines)} 行，上限为 {MAX_FILE_LINES} 行"
    return [Finding(path, 1, FILE_LENGTH, message)]


def matching_lines(old_lines, new_lines):
    blocks = SequenceMatcher(None, old_lines, new_lines, autojunk=False).get_matching_blocks()
    return {
        new + delta + 1: old + delta + 1
        for old, new, size in blocks
        for delta in range(size)
    }


def previous_location(finding, line_map):
    first = line_map.get(finding.line)
    if first is None or finding.end == 0:
        return first, 0
    last = first + finding.end - finding.line
    contiguous = all(
        line_map.get(line) == first + line - finding.line
        for line in range(finding.line, finding.end + 1)
    )
    return (first, last) if contiguous else (None, 0)


def length_measurement(rule, message):
    pattern = FUNCTION_LENGTH.get(rule)
    match = pattern.fullmatch(message) if pattern else None
    if match is None:
        return None
    start, end = match.span(1)
    return (message[:start], message[end:]), int(match[1])


def previous_length_key(finding, start, seen):
    current = length_measurement(finding.rule, finding.message)
    if current is None or start is None:
        return None
    signature, size = current
    matches = []
    for key, available in seen.items():
        line, _, rule, message = key
        if not available or line != start or rule != finding.rule:
            continue
        previous = length_measurement(rule, message)
        if previous and previous[0] == signature and size <= previous[1]:
            matches.append((previous[1], key))
    return min(matches)[1] if matches else None


def compared_key(finding, line_map, declarations, seen):
    if finding.rule == "cyclic-import":
        # 循环诊断定位到模块，不依赖文件首行是否改变。
        return finding.line, finding.end, finding.rule, finding.message
    if length_measurement(finding.rule, finding.message) is not None:
        return previous_length_key(finding, declarations.get(finding.line), seen)
    start, end = previous_location(finding, line_map)
    return start, end, finding.rule, finding.message


def function_lines(findings):
    return {finding.line for finding in findings if finding.rule in FUNCTION_LENGTH}


def baseline_locations(current, previous, old_lines, new_lines):
    if old_lines == new_lines:
        positions = {row: row for row in range(1, len(new_lines) + 1)}
        return positions, positions
    path = current[0].path
    old, new = source_layout(path, old_lines), source_layout(path, new_lines)
    # 行内容相同且外层作用域一致时，通用诊断才能沿用历史基线。
    line_map = matching_lines(
        list(zip(old_lines, old.scopes, strict=True)),
        list(zip(new_lines, new.scopes, strict=True)),
    )
    declarations = previous_declarations(old, new, function_lines(previous), function_lines(current))
    return line_map, declarations


def added_findings(current, previous, old_lines, new_lines):
    if not current or not previous:
        return current
    line_map, declarations = baseline_locations(current, previous, old_lines, new_lines)
    seen = Counter((f.line, f.end, f.rule, f.message) for f in previous)
    result = []
    for finding in current:
        if finding.rule == FILE_LENGTH and MAX_FILE_LINES < len(new_lines) <= len(old_lines):
            continue
        key = compared_key(finding, line_map, declarations, seen)
        if seen[key]:
            seen[key] -= 1
        else:
            result.append(finding)
    return result
