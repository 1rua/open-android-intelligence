"""验证文案扫描的词法、显式豁免和命令行入口。"""

import subprocess
import sys
import tempfile
from pathlib import Path

import pytest
from check_hardcoded_chinese import extract_strings_from_kotlin_file


def test_level_1_inline_comments(tmp_path):
    source = tmp_path / "Example.kt"
    source.write_text('''package com.test
    val a = "中文测试1" // i18n-ignore
    val b = "中文测试2" // i18n-exempt: 用于测试
    // i18n-ignore
    val c = "中文测试3"
    val d = "未豁免中文"
    ''', encoding="utf-8")
    assert [(f.content, f.is_exempt) for f in extract_strings_from_kotlin_file(source)] == [
        ("中文测试1", True), ("中文测试2", True), ("中文测试3", True), ("未豁免中文", False),
    ]


def test_level_2_suppress_annotation(tmp_path):
    source = tmp_path / "Example.kt"
    source.write_text('''package com.test
    @Suppress("HardcodedChineseText")
    fun myFunc() {
        val inside = "函数内豁免中文"
    }
    val outside = "函数外未豁免"
    ''', encoding="utf-8")
    assert {f.content: f.is_exempt for f in extract_strings_from_kotlin_file(source)} == {
        "函数内豁免中文": True, "函数外未豁免": False,
    }


def test_cli_reports_unreadable_kotlin_as_failed(tmp_path):
    source = tmp_path / "Unreadable.kt"
    source.write_bytes(b"\xff\n")
    script = Path(__file__).with_name("check_hardcoded_chinese.py")
    result = subprocess.run([sys.executable, "-B", str(script), str(source)], capture_output=True, text=True, check=False)
    assert result.returncode != 0
    assert "无法读取" in result.stderr and source.name in result.stderr
    assert "扫描通过" not in result.stdout


@pytest.mark.parametrize("declaration", [
    '@Suppress("HardcodedChineseText") val diagnostic = "诊断"',
    '@Suppress("HardcodedChineseText") fun diagnostic() = "诊断"',
    '@Suppress("HardcodedChineseText")\nval diagnostic = "诊断"',
    '@Suppress("HardcodedChineseText")\nfun diagnostic() =\n    "诊断"',
    '@Suppress("HardcodedChineseText") fun diagnostic(\n    code: Int\n)\n{\n    report("诊断")\n}',
])
def test_declaration_suppression_does_not_reach_next_declaration(declaration):
    """单行属性和表达式函数的抑制在声明结束时终止，不影响下一个界面声明。"""
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as source:
        source.write(declaration + '\nfun ui() { Text("界面") }\n')
        source.flush()
        findings = extract_strings_from_kotlin_file(Path(source.name))

    exempt_map = {finding.content: finding.is_exempt for finding in findings}
    assert exempt_map == {"诊断": True, "界面": False}


@pytest.mark.parametrize("declaration", [
    '@Suppress("HardcodedChineseText") val diagnostic = "诊断"',
    '@Suppress("HardcodedChineseText") fun diagnostic() = "诊断"',
    '@Suppress("HardcodedChineseText") fun diagnostic() { report("诊断") }',
])
def test_suppression_stops_before_another_statement_on_the_same_line(declaration):
    """即使下一声明写在同一行，声明注解也不能转成整行豁免。"""
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as source:
        source.write(declaration + '; fun ui() { Text("界面") }\n')
        source.flush()
        findings = extract_strings_from_kotlin_file(Path(source.name))

    assert {finding.content: finding.is_exempt for finding in findings} == {"诊断": True, "界面": False}


def test_comments_should_not_trigger():
    code = """
    package com.test
    // 这里是单行注释包含 "中文引号"
    /* 这里是多行注释包含 "中文引号" */
    /* 嵌套 /* 深度注释 */ 同样包含 "中文" */
    """
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as tf:
        tf.write(code)
        tf.flush()
        findings = extract_strings_from_kotlin_file(Path(tf.name))

    assert len(findings) == 0


def test_string_template_nested_url_double_slash_isolation():
    """用例组 1: 字符串模板 ${...} 内部嵌套 URL // 不得泄漏语法豁免至下一行。"""
    code = """
    package com.test
    fun testTemplateUrlIsolation() {
        Log.d(TAG, "url: ${\"http://example.com/api//v1\"}")
        val userNotice = "下一行独立用户文案"
        GatewayLog.e("TAG", "path: ${\"https://gateway.internal//auth?q=1\"}")
        showToast("网关日志后的用户提示")
    }
    """
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as tf:
        tf.write(code)
        tf.flush()
        findings = extract_strings_from_kotlin_file(Path(tf.name))

    exempt_map = {f.content: (f.is_exempt, f.exempt_reason) for f in findings}
    assert exempt_map["下一行独立用户文案"] == (False, None)
    assert exempt_map["网关日志后的用户提示"] == (False, None)


def test_string_template_inner_chinese_extraction():
    """用例组 2: 字符串模板 ${...} 内部表达式的中文硬编码必须被 100% 抽取到 findings 中。"""
    code = """
    package com.test
    fun testInnerTemplateChinese(cond: Boolean, name: String?) {
        val label = "Prefix: ${\"未豁免硬编码中文\"}"
        val branch = "Prefix: ${if (cond) \"单次请求\" else \"相同参数请求\"}"
        val fallback = "User: ${name ?: \"默认用户\"}"
    }
    """
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as tf:
        tf.write(code)
        tf.flush()
        findings = extract_strings_from_kotlin_file(Path(tf.name))

    contents = [f.content for f in findings]
    assert "未豁免硬编码中文" in contents
    assert "单次请求" in contents
    assert "相同参数请求" in contents
    assert "默认用户" in contents

    exempt_map = {f.content: (f.is_exempt, f.exempt_reason) for f in findings}
    assert exempt_map["未豁免硬编码中文"] == (False, None)
    assert exempt_map["单次请求"] == (False, None)
    assert exempt_map["相同参数请求"] == (False, None)
    assert exempt_map["默认用户"] == (False, None)


@pytest.mark.parametrize("code", [
    '''fun ui() { val quote = '\"'; Text("未迁移的提示") }''',
    '// @file:Suppress("HardcodedChineseText")\nfun ui() { Text("未迁移的提示") }',
    '/* @Suppress("HardcodedChineseText") */\nfun ui() { Text("未迁移的提示") }',
    'val example = """@file:Suppress("HardcodedChineseText")"""\nfun ui() { Text("未迁移的提示") }',
    'fun ui() { Text("未迁移的提示 https://example.com/i18n-ignore") }',
])
def test_non_code_tokens_do_not_hide_ui_text(code):
    """字符字面量和注释、示例中的抑制标记不得吞掉真实界面文字。"""
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as source:
        source.write(code)
        source.flush()
        findings = extract_strings_from_kotlin_file(Path(source.name))

    assert len(findings) == 1
    assert not findings[0].is_exempt
