from collections import Counter
from dataclasses import dataclass
from difflib import SequenceMatcher

FILE_LENGTH = "file-length"
MAX_FILE_LINES = 500
MAX_FUNCTION_LINES = 50
MAX_COMPLEXITY = 10
MAX_NESTING = 4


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


def added_findings(current, previous, old_lines, new_lines):
    if not previous:
        return current
    line_map = matching_lines(old_lines, new_lines)
    seen = Counter((f.line, f.end, f.rule, f.message) for f in previous)
    result = []
    for finding in current:
        if finding.rule == FILE_LENGTH and MAX_FILE_LINES < len(new_lines) <= len(old_lines):
            continue
        start, end = previous_location(finding, line_map)
        key = start, end, finding.rule, finding.message
        if seen[key]:
            seen[key] -= 1
        else:
            result.append(finding)
    return result
