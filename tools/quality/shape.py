import ast
import re
from dataclasses import dataclass, field

import lizard
import tree_sitter_bash
from quality.findings import MAX_COMPLEXITY, MAX_FUNCTION_LINES, MAX_NESTING, Finding
from tree_sitter import Language, Parser

PYTHON_BLOCKS = (ast.If, ast.For, ast.AsyncFor, ast.While, ast.Try, ast.TryStar, ast.With, ast.AsyncWith, ast.Match)
JAVA_BLOCKS = {
    "LITERAL_IF", "LITERAL_FOR", "LITERAL_WHILE", "LITERAL_DO", "LITERAL_SWITCH", "LITERAL_TRY", "LITERAL_SYNCHRONIZED",
}
JAVA_SCOPES = {"METHOD_DEF", "CTOR_DEF", "COMPACT_CTOR_DEF", "OBJBLOCK", "STATIC_INIT", "INSTANCE_INIT", "LAMBDA"}
JAVA_TREE_NODE = re.compile(r"((?:\|   |    )*)([|`]--)?([A-Z_0-9]+) -> (.*) \[(-?\d+):-?\d+\]")
JAVA_PLAIN_VALUES = {"LITERAL_NULL", "LITERAL_TRUE", "LITERAL_FALSE", "NUM_INT", "NUM_LONG", "NUM_FLOAT", "NUM_DOUBLE"}
JAVA_PARENS = {"LPAREN", "RPAREN"}
BASH_BLOCKS = {"if_statement", "for_statement", "c_style_for_statement", "while_statement", "case_statement"}


def over_limit(path, start, end, rule, value, maximum):
    if value > maximum:
        # 对超限的函数报告实际值和阈值。
        yield Finding(path, start, rule, f"实际为 {value}，上限为 {maximum}", end)


def python_depth(node):
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
        return 0
    return int(isinstance(node, PYTHON_BLOCKS)) + max(map(python_depth, ast.iter_child_nodes(node)), default=0)


def python_default(value):
    if value is None:
        return True
    if isinstance(value, ast.Constant):
        return type(value.value) in {int, float, complex, bool} or value.value in (None, "", b"")
    if isinstance(value, ast.UnaryOp) and isinstance(value.op, (ast.UAdd, ast.USub)):
        return isinstance(value.operand, ast.Constant) and python_default(value.operand)
    return isinstance(value, (ast.List, ast.Tuple, ast.Dict)) and not any(ast.iter_child_nodes(value))


def python_silent_return(statements):
    match statements:
        case [ast.Return(value=value) as action] if python_default(value):
            return action
        # 只匹配紧邻的简单赋值和对同一变量的返回。
        case [
            ast.Assign(targets=[ast.Name(id=target)], value=value),
            ast.Return(value=ast.Name(id=result)) as action,
        ] if target == result and python_default(value):
            return action
    return None


def exception_shape(path, handler):
    types = handler.type.elts if isinstance(handler.type, ast.Tuple) else [handler.type]
    broad = {"Exception", "BaseException", "builtins.Exception", "builtins.BaseException"}
    if any(error is None or ast.unparse(error) in broad for error in types):
        # 即使有日志，也不能用语言的顶层异常类型掩盖真正的错误边界。
        yield Finding(path, handler.lineno, "broad-except", "请捕获此操作可处理的具体异常")
    action = python_silent_return(handler.body)
    if action is not None:
        # 覆盖兜底值所在行，防止同一捕获块的新兜底继承旧诊断。
        message = "捕获异常后直接返回默认值会丢失失败原因"
        yield Finding(path, handler.lineno, "silent-except", message, action.end_lineno)


def python_shape(path, source):
    try:
        tree = ast.parse(source, filename=path)
    except SyntaxError as error:
        yield Finding(path, error.lineno or 1, "python-syntax", error.msg)
        return
    for node in ast.walk(tree):
        if isinstance(node, ast.ExceptHandler):
            yield from exception_shape(path, node)
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            start, end = node.lineno, node.end_lineno
            yield from over_limit(path, start, end, "function-length", end - start + 1, MAX_FUNCTION_LINES)
            depth = max(map(python_depth, node.body), default=0)
            yield from over_limit(path, start, end, "max-nesting", depth, MAX_NESTING)


def lizard_shape(path, source):
    for function in lizard.analyze_file.analyze_source_code(path, source).function_list:
        start, end = function.start_line, function.end_line
        yield from over_limit(path, start, end, "function-length", end - start + 1, MAX_FUNCTION_LINES)
        yield from over_limit(path, start, end, "complexity", function.cyclomatic_complexity, MAX_COMPLEXITY)


@dataclass
class JavaNode:
    token: str
    line: int
    text: str = ""
    children: list["JavaNode"] = field(default_factory=list)


def java_tree(output):
    root = JavaNode("", 1)
    parents = [root]
    for line in output.split("\n"):
        match = JAVA_TREE_NODE.fullmatch(line)
        if not match:
            continue
        indent, branch, token, text, row = match.groups()
        # Checkstyle 的语法树每级缩进占四列，分支符号表示末一级。
        level = len(indent) // 4 + int(bool(branch))
        node = JavaNode(token, int(row), text)
        del parents[level + 1:]
        parents[-1].children.append(node)
        parents.append(node)
    return root


def java_control(token, parent):
    # 同一条 else if 链只占一层，方法的 synchronized 修饰符也不是控制块。
    return token in JAVA_BLOCKS and (token, parent) not in {
        ("LITERAL_IF", "LITERAL_ELSE"), ("LITERAL_SYNCHRONIZED", "MODIFIERS"),
    }


def java_metrics(node, parent):
    metrics = [java_metrics(child, node.token) for child in node.children]
    end = max(node.line, max((item[0] for item in metrics), default=node.line))
    if node.token in JAVA_SCOPES:
        return end, 0
    depth = max((item[1] for item in metrics), default=0)
    return end, depth + int(java_control(node.token, parent))


def java_nesting(path, node, parent="", in_control=False):
    in_control = in_control and node.token not in JAVA_SCOPES
    if not in_control and java_control(node.token, parent):
        # 诊断覆盖完整的最外层控制块，便于区分块内改动和无关行移动。
        end, depth = java_metrics(node, parent)
        yield from over_limit(path, node.line, end, "max-nesting", depth, MAX_NESTING)
        in_control = True
    for child in node.children:
        yield from java_nesting(path, child, node.token, in_control)


def java_plain_value(node):
    if node.token in JAVA_PLAIN_VALUES:
        return True
    if node.token == "STRING_LITERAL":
        return node.text == '""'
    if node.token not in {"EXPR", "UNARY_PLUS", "UNARY_MINUS"}:
        return False
    values = [child for child in node.children if child.token not in JAVA_PARENS]
    return len(values) == 1 and java_plain_value(values[0])


def java_default_return(node):
    if node.token != "LITERAL_RETURN":
        return False
    value = next((child for child in node.children if child.token == "EXPR"), None)
    return value is None or java_plain_value(value)


def java_exceptions(path, node):
    if node.token == "LITERAL_CATCH":
        block = next(child for child in node.children if child.token == "SLIST")
        statements = [child for child in block.children if child.token != "RCURLY"]
        if len(statements) == 1 and java_default_return(statements[0]):
            # 仅诊断直接返回普通值的捕获块，保留已有日志和类型化失败。
            message = "捕获异常后直接返回默认值会丢失失败原因"
            yield Finding(path, node.line, "silent-except", message, block.children[-1].line)
    for child in node.children:
        yield from java_exceptions(path, child)


def java_shape(path, output):
    tree = java_tree(output)
    yield from java_nesting(path, tree)
    yield from java_exceptions(path, tree)


def bash_functions(node):
    if node.type == "function_definition":
        yield node
    for child in node.named_children:
        yield from bash_functions(child)


def bash_metrics(node):
    if node.type == "function_definition":
        return 0, 0
    children = [bash_metrics(child) for child in node.named_children]
    branches = node.type in (BASH_BLOCKS - {"case_statement"}) | {"case_item", "elif_clause"}
    branches += sum(child.type in {"&&", "||"} for child in node.children)
    depth = int(node.type in BASH_BLOCKS) + max((item[1] for item in children), default=0)
    return branches + sum(item[0] for item in children), depth


def bash_script_nesting(path, node):
    if node.type == "function_definition":
        return
    if node.type in BASH_BLOCKS:
        # 顶层控制块独立报告，函数体仍按原有的函数范围检查。
        start, end = node.start_point.row + 1, node.end_point.row + 1
        _, depth = bash_metrics(node)
        yield from over_limit(path, start, end, "max-nesting", depth, MAX_NESTING)
        return
    for child in node.named_children:
        yield from bash_script_nesting(path, child)


def bash_shape(path, source):
    parser = Parser(Language(tree_sitter_bash.language()))
    tree = parser.parse(source.encode("utf-8"))
    yield from bash_script_nesting(path, tree.root_node)
    for function in bash_functions(tree.root_node):
        start, end = function.start_point.row + 1, function.end_point.row + 1
        branches, depth = bash_metrics(function.child_by_field_name("body"))
        yield from over_limit(path, start, end, "function-length", end - start + 1, MAX_FUNCTION_LINES)
        yield from over_limit(path, start, end, "complexity", branches + 1, MAX_COMPLEXITY)
        yield from over_limit(path, start, end, "max-nesting", depth, MAX_NESTING)
