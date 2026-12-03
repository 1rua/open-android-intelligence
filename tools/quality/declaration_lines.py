import ast
from collections import Counter, defaultdict
from copy import copy
from dataclasses import dataclass
from pathlib import Path

from pygments.lexers import get_lexer_by_name, get_lexer_for_filename
from pygments.token import Comment, Operator, Punctuation, String

BRACE_LANGUAGES = {".java", ".kt", ".kts", ".rs", ".js", ".mjs", ".cjs", ".jsx", ".ts", ".mts", ".cts", ".tsx"}
GROUP_DELTA = {"(": 1, ")": -1, "[": 1, "]": -1}
CONTINUATION = {"=", "=>", "->", ",", ".", ":"}


@dataclass(frozen=True)
class Lexeme:
    row: int
    text: str
    delimiter: str


@dataclass
class Block:
    start: int
    signature: tuple = ()
    groups: int = 0


@dataclass(frozen=True)
class SourceLayout:
    lines: list[str]
    scopes: list[tuple]
    declaration_headers: list[tuple[int, tuple]] | None = None


def source_lexer(path):
    suffix = Path(path).suffix
    if suffix in {".mts", ".cts"}:
        return get_lexer_by_name("typescript")
    if not suffix or path.startswith(".githooks/"):
        return get_lexer_by_name("bash")
    if suffix == ".lock":
        return get_lexer_by_name("toml")
    return get_lexer_for_filename(f"source{suffix}")


def lex_source(lexer, lines):
    code = []
    tokens = []
    row = 1
    for _, kind, text in lexer.get_tokens_unprocessed("\n".join(lines)):
        if kind in Comment:
            # 保留行列位置，只移除词法分析器确认的注释。
            code.append("".join("\n" if char == "\n" else " " for char in text))
        else:
            code.append(text)
            value = text if kind in String else text.strip()
            if value:
                delimiter = text if kind in Punctuation or kind in Operator or kind in String.Interpol else ""
                tokens.append(Lexeme(row, value, "{" if delimiter == "${" else delimiter))
        row += text.count("\n")
    return "".join(code).split("\n")[:len(lines)], tokens


def scope_key(blocks):
    return tuple(block.signature for block in blocks[1:])


def indentation(line):
    return len(line) - len(line.lstrip())


def starts_statement(lines, tokens, block, index):
    if block.start == index or block.groups:
        return False
    token, previous = tokens[index], tokens[index - 1]
    # 支持无分号的语句，同时保留换行的参数、赋值和左花括号。
    return (
        token.delimiter not in {"{", "("}
        and previous.delimiter not in CONTINUATION
        and indentation(lines[token.row - 1]) <= indentation(lines[tokens[block.start].row - 1])
    )


def open_block(tokens, index, blocks, headers):
    owner = blocks[-1]
    header = tokens[owner.start:index]
    signature = tuple(token.text for token in header)
    if headers is not None and header and not owner.groups:
        # Checkstyle 将方法长度诊断定位到声明起始行，可能先出现注解或修饰符。
        headers.append((header[0].row, (*scope_key(blocks), signature)))
    blocks.append(Block(index + 1, signature))


def advance_block(tokens, index, blocks, headers):
    delimiter = tokens[index].delimiter
    if delimiter == "{":
        open_block(tokens, index, blocks, headers)
        return
    if delimiter == "}" and len(blocks) > 1:
        blocks.pop()
    block = blocks[-1]
    block.groups = max(0, block.groups + GROUP_DELTA.get(delimiter, 0))
    if delimiter in {";", "}"} and not block.groups:
        block.start = index + 1


def brace_layout(lines, tokens, java):
    scopes = []
    headers = [] if java else None
    blocks = [Block(0)]
    index = 0
    for row in range(1, len(lines) + 1):
        enclosing = scope_key(blocks)
        continuation = ""
        opened = []
        if index < len(tokens) and tokens[index].row == row:
            block = blocks[-1]
            if not java and starts_statement(lines, tokens, block, index):
                block.start = index
            if block.start < index:
                continuation = lines[tokens[block.start].row - 1].strip()
            while index < len(tokens) and tokens[index].row == row:
                advance_block(tokens, index, blocks, headers)
                if tokens[index].delimiter == "{":
                    opened.append(blocks[-1].signature)
                index += 1
        # 换行赋值和同行开块都可能在诊断所在行之外提供声明身份。
        scopes.append((enclosing, continuation, tuple(opened)))
    return SourceLayout(lines, scopes, headers)


def continuation_deltas(tokens):
    deltas = Counter()
    groups = GROUP_DELTA | {"{": 1, "}": -1}
    for token in tokens:
        if token.delimiter in groups:
            deltas[token.row] += groups[token.delimiter]
    return deltas


def indentation_scopes(lines, deltas, signatures=None, header_continuations=()):
    enclosing = []
    groups = 0
    signatures = signatures or {}
    for row, raw in enumerate(lines, 1):
        continuation = groups > 0 or row in header_continuations
        groups = max(0, groups + deltas.get(row, 0))
        if continuation:
            # 参数续行与右括号都属于原声明，不应替换其作用域身份。
            yield tuple(owner for _, owner in enclosing)
            continue
        text = raw.strip()
        indent = indentation(raw)
        while text and enclosing and indent <= enclosing[-1][0]:
            enclosing.pop()
        yield tuple(owner for _, owner in enclosing)
        if text:
            enclosing.append((indent, signatures.get(row, text)))


def python_layout(lines, source, tokens):
    deltas = continuation_deltas(tokens)
    try:
        tree = ast.parse("\n".join(lines))
    except SyntaxError:
        # 语法错误由已有检查器报告，此处保留普通诊断的行匹配。
        return SourceLayout(source, list(indentation_scopes(source, deltas)), [])

    signatures = {}
    continuations = set()
    for node in ast.walk(tree):
        if not isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            continue
        # 只序列化声明，忽略位置及函数体，为作用域和长度诊断共用同一签名。
        header = copy(node)
        header.body = []
        signatures[node.lineno] = (ast.dump(header),)
        first = node.body[0]
        start = min((item.lineno for item in getattr(first, "decorator_list", ())), default=first.lineno)
        continuations.update(range(node.lineno + 1, start))

    scopes = list(indentation_scopes(source, deltas, signatures, continuations))
    headers = [(row, (*scopes[row - 1], signature)) for row, signature in signatures.items()]
    return SourceLayout(source, scopes, headers)


def source_layout(path, lines):
    suffix = Path(path).suffix
    source, tokens = lex_source(source_lexer(path), lines)
    if suffix in BRACE_LANGUAGES:
        return brace_layout(source, tokens, java=suffix == ".java")
    if suffix in {".py", ".pyi"}:
        return python_layout(lines, source, tokens)
    return SourceLayout(source, list(indentation_scopes(source, {})))


def unique_header_positions(headers, candidates):
    signatures = Counter(key for _, key in headers)
    occurrences = Counter(row for row, _ in headers if row in candidates)
    # 报告只保留行号，多个声明共享同一行时无法唯一定位。
    return {key: row for row, key in headers if signatures[key] == occurrences[row] == 1}


def declaration_positions(layout, candidates):
    if layout.declaration_headers is not None:
        return unique_header_positions(layout.declaration_headers, candidates)
    declarations = {layout.lines[row - 1].strip() for row in candidates if 0 < row <= len(layout.lines)}
    positions = defaultdict(list)
    for row, (line, scope) in enumerate(zip(layout.lines, layout.scopes, strict=True), 1):
        text = line.strip()
        if text and text in declarations:
            positions[(*scope, text)].append(row)
    # 同一上下文出现多次的声明不能被用作历史额度的锚点。
    return {key: rows[0] for key, rows in positions.items() if len(rows) == 1}


def previous_declarations(old, new, old_candidates, new_candidates):
    if not old_candidates or not new_candidates:
        return {}
    old_positions = declaration_positions(old, old_candidates)
    new_positions = declaration_positions(new, new_candidates)
    return {current: old_positions[key] for key, current in new_positions.items() if key in old_positions}
