from collections import defaultdict
from pathlib import Path

from pygments.lexers import get_lexer_by_name, get_lexer_for_filename
from pygments.token import Comment, Punctuation, String

BRACE_LANGUAGES = {".java", ".kt", ".kts", ".rs", ".js", ".mjs", ".cjs", ".jsx", ".ts", ".mts", ".cts", ".tsx"}


def source_lexer(suffix):
    if suffix in {".mts", ".cts"}:
        return get_lexer_by_name("typescript")
    if suffix == "":
        return get_lexer_by_name("bash")
    return get_lexer_for_filename(f"source{suffix}")


def source_structure(lexer, lines):
    code = []
    braces = defaultdict(list)
    row, start = 1, 0
    for offset, kind, text in lexer.get_tokens_unprocessed("\n".join(lines)):
        if (kind in Punctuation or kind in String.Interpol) and text in {"{", "}", "${"}:
            braces[row].append((offset - start, text[-1]))
        # 保留行列位置，只移除词法分析器确认的注释。
        code.append("".join("\n" if char == "\n" else " " for char in text) if kind in Comment else text)
        if "\n" in text:
            row += text.count("\n")
            start = offset + text.rfind("\n") + 1
    return "".join(code).split("\n"), braces


def brace_scopes(lines, braces):
    scopes = []
    previous = ""
    for row, line in enumerate(lines, 1):
        yield tuple(scopes)
        for column, brace in braces.get(row, ()):
            if brace == "{":
                scopes.append(line[:column].strip() or previous)
            elif scopes:
                scopes.pop()
        if line.strip():
            previous = line.strip()


def indentation_scopes(lines):
    enclosing = []
    for raw in lines:
        text = raw.strip()
        indent = len(raw) - len(raw.lstrip())
        while text and enclosing and indent <= enclosing[-1][0]:
            enclosing.pop()
        yield tuple(owner for _, owner in enclosing)
        if text:
            enclosing.append((indent, text))


def declaration_positions(path, lines, candidates):
    suffix = Path(path).suffix
    source, braces = source_structure(source_lexer(suffix), lines)
    scopes = brace_scopes(source, braces) if suffix in BRACE_LANGUAGES else indentation_scopes(source)
    declarations = {source[row - 1].strip() for row in candidates if 0 < row <= len(source)}
    positions = defaultdict(list)
    for row, (line, scope) in enumerate(zip(source, scopes, strict=True), 1):
        text = line.strip()
        if text and text in declarations:
            positions[(*scope, text)].append(row)
    # 同一上下文出现多次的声明不能被用作历史额度的锚点。
    return {key: rows[0] for key, rows in positions.items() if len(rows) == 1}


def previous_declarations(path, old_lines, new_lines, old_candidates, new_candidates):
    if not old_candidates or not new_candidates:
        return {}
    if old_lines == new_lines:
        return {row: row for row in new_candidates}
    old = declaration_positions(path, old_lines, old_candidates)
    new = declaration_positions(path, new_lines, new_candidates)
    return {current: old[key] for key, current in new.items() if key in old}
