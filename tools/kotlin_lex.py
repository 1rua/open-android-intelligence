"""Kotlin 字面量和注释的局部扫描，保留字符偏移及模板内的代码。"""

from collections.abc import Iterator
from typing import NamedTuple


def _line_end(text: str, start: int) -> int:
    end = text.find("\n", start)
    return len(text) if end < 0 else end


def _block_comment_end(text: str, start: int) -> int:
    depth, index = 1, start + 2
    while index < len(text) and depth:
        if text.startswith("/*", index):
            depth += 1
            index += 2
        elif text.startswith("*/", index):
            depth -= 1
            index += 2
        else:
            index += 1
    return index


def _char_end(text: str, start: int) -> int:
    index = start + 1
    while index < len(text) and text[index] != "\n":
        if text[index] == "'":
            return index + 1
        index += 2 if text[index] == "\\" else 1
    return min(index, len(text))


def _comment_or_char_span(text: str, index: int) -> tuple[str, int] | None:
    if text.startswith("//", index):
        return "line_comment", _line_end(text, index)
    if text.startswith("/*", index):
        return "block_comment", _block_comment_end(text, index)
    if text[index] == "'":
        return "char", _char_end(text, index)
    return None


def _scan_string(text: str, start: int, spans: list[tuple[str, int, int]]) -> int:
    raw = text.startswith('"""', start)
    delimiter = '"""' if raw else '"'
    index = start + len(delimiter)
    chunk_start = start
    while index < len(text):
        if text.startswith(delimiter, index):
            end = index + len(delimiter)
            spans.append(("string", chunk_start, end))
            return end
        if not raw and text[index] == "\\":
            index += 2
        elif text.startswith("${", index):
            spans.append(("string", chunk_start, index + 2))
            index = _scan_code(text, index + 2, spans, in_template=True)
            if index > 0 and text[index - 1] == "}":
                spans.append(("string", index - 1, index))
            chunk_start = index
        elif not raw and text[index] == "\n":
            break
        else:
            index += 1
    end = min(index, len(text))
    spans.append(("string", chunk_start, end))
    return end


def _scan_code(text: str, index: int, spans: list[tuple[str, int, int]], *, in_template: bool = False) -> int:
    brace_depth = 0
    while index < len(text):
        span = _comment_or_char_span(text, index)
        if span is not None:
            kind, end = span
            spans.append((kind, index, end))
            index = end
            continue
        char = text[index]
        if char == '"':
            index = _scan_string(text, index, spans)
            continue
        if in_template and char == "}":
            if brace_depth == 0:
                return index + 1
            brace_depth -= 1
        elif in_template and char == "{":
            brace_depth += 1
        index += 1
    return index


def kotlin_non_code_spans(text: str) -> list[tuple[str, int, int]]:
    """记录注释和字面量区间，保留字符串模板中的真实 Kotlin 表达式。"""
    spans: list[tuple[str, int, int]] = []
    _scan_code(text, 0, spans)
    return spans


def mask_kotlin_non_code(text: str) -> str:
    """将非代码字符替换为空格，保留字符偏移和换行供其他源码门禁复用。"""
    masked = list(text)
    for _, start, end in kotlin_non_code_spans(text):
        for index in range(start, end):
            if masked[index] not in "\r\n":
                masked[index] = " "
    return "".join(masked)


def kotlin_delimiter_pairs(code: str) -> dict[int, int]:
    """按词法视图匹配括号，记录真实调用和 lambda 的结束位置。"""
    stack: list[tuple[str, int]] = []
    pairs: dict[int, int] = {}
    closing_to_opening = {")": "(", "]": "[", "}": "{"}
    for index, char in enumerate(code):
        if char in "([{":
            stack.append((char, index))
        elif char in closing_to_opening and stack and stack[-1][0] == closing_to_opening[char]:
            _, opening = stack.pop()
            pairs[opening] = index
    return pairs


def _read_nested_string(text: str, start: int) -> tuple[int, str]:
    index = start + 1
    while index < len(text) and text[index] != "\n":
        if text[index] == '"':
            return index + 1, text[start + 1:index]
        index += 2 if text[index] == "\\" and index + 1 < len(text) else 1
    return index, text[start + 1:index]


def _read_template(text: str, index: int, nested: list[tuple[int, str]]) -> int:
    depth = 1
    while index < len(text) and text[index] != "\n" and depth:
        char = text[index]
        if char == "\\" and index + 1 < len(text):
            index += 2
            continue
        if char == '"':
            end, content = _read_nested_string(text, index)
            nested.append((index, content))
            index = end
            continue
        if char == "'":
            index = _char_end(text, index)
            continue
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
        index += 1
    return index


def _read_ordinary_string(text: str, start: int) -> tuple[int, str, list[tuple[int, str]]]:
    index = start + 1
    outer = []
    nested: list[tuple[int, str]] = []
    while index < len(text) and text[index] != "\n":
        if text[index] == '"':
            index += 1
            break
        if text[index] == "\\" and index + 1 < len(text):
            outer.append(text[index:index + 2])
            index += 2
        elif text.startswith("${", index):
            index = _read_template(text, index + 2, nested)
        else:
            outer.append(text[index])
            index += 1
    return index, "".join(outer), nested


def _raw_string(text: str, start: int) -> tuple[int, str]:
    end = text.find('"""', start + 3)
    end = len(text) if end < 0 else end
    return end + 3, text[start + 3:end]


class StringLiteral(NamedTuple):
    """记录字面量的源码位置，以及去除模板表达式后的文字。"""

    offset: int
    lines: range
    text: str
    source_text: str
    raw: bool = False


def iter_string_literals(text: str, spans: list[tuple[str, int, int]]) -> Iterator[StringLiteral]:
    """按源码顺序读取字符串，模板内部的字面量单独返回。"""
    char_ends = {start: end for kind, start, end in spans if kind == "char"}
    index, line = 0, 1
    while index < len(text):
        if text[index] == "\n":
            line += 1
            index += 1
            continue
        if text.startswith("/*", index):
            end = _block_comment_end(text, index)
            line += text.count("\n", index, end)
            index = end
            continue
        if text.startswith("//", index):
            index = _line_end(text, index)
            continue
        if index in char_ends:
            index = char_ends[index]
            continue
        if text.startswith('"""', index):
            end, content = _raw_string(text, index)
            last_line = line + content.count("\n")
            yield StringLiteral(index, range(line, last_line + 1), content, content, raw=True)
            line, index = last_line, end
            continue
        if text[index] != '"':
            index += 1
            continue
        end, outer, nested = _read_ordinary_string(text, index)
        single_line = range(line, line + 1)
        yield from (StringLiteral(position, single_line, content, content) for position, content in nested)
        yield StringLiteral(index, single_line, outer, text[index + 1:end - 1])
        index = end
