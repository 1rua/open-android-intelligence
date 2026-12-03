"""验证断言消息的豁免及相邻控制块的隔离。"""

import tempfile
from pathlib import Path

import pytest
from check_hardcoded_chinese import extract_strings_from_kotlin_file

MULTILINE_ASSERTION_MESSAGES = """
    package com.test
    fun testTrailingLambdas() {
        // 1. requireNotNull 换行参数，闭合括号与大括号同行: ) {
        requireNotNull(
            account
        ) {
            "账户信息不能为空"
        }

        // 2. check 多行复杂复合条件
        check(
            user != null &&
            user.isActive
        ) {
            "用户必须处于激活状态"
        }

        // 3. checkNotNull 多行调用
        checkNotNull(
            sessionToken
        ) {
            "会话令牌无效或已过期"
        }

        // 4. require 多行调用
        require(
            amount > 0
        ) {
            "充值金额必须大于零"
        }

        // 5. 大括号独占一行换行: ) \n {
        requireNotNull(
            config
        )
        {
            "大括号独占一行配置错误"
        }

        // 6. 参数内含有嵌套函数调用
        check(
            verifySignature(
                token,
                timestamp
            )
        ) {
            "多层嵌套参数校验失败"
        }
    }
    """

NON_ASSERTION_BLOCKS = """
    package com.test
    fun testBlockBarriers() {
        // 1. 集合普通 lambda
        items.forEach {
            val itemLabel = "列表项普通文案"
        }
        items.map {
            val mapped = "映射普通文案"
        }

        // 2. UI 容器或组件尾随 lambda
        Button(
            onClick = { doSomething() }
        ) {
            Text("按钮文案")
        }
        Card(
            modifier = Modifier.padding(8)
        ) {
            Text("卡片文案")
        }

        // 3. Kotlin 作用域函数 let / run
        user?.let {
            val title = "let作用域文案"
        }
        settings.run {
            val desc = "run作用域文案"
        }

        // 4. 多行 if 判定内含 check 调用，但后续是 if 主体代码块，严禁将主体文案误判为 check 消息
        if (checkCondition(
            param
        )) {
            val ifBodyNotice = "if分支内文案"
        }

        // 5. 命名相似但非标准断言函数
        checkoutOrder(
            orderId
        ) {
            val checkoutPrompt = "结账普通文案"
        }
        requirePermissionAsync(
            perm
        ) {
            val callbackPrompt = "异步回调普通文案"
        }

        // 6. 前序为合法的多行 requireNotNull，后序为 catch 块中的兜底用户文案
        try {
            requireNotNull(
                account
            ) {
                "前置合法异常提示"
            }
        } catch (e: Exception) {
            val fallbackNotice = "后置兜底用户提示"
        }
    }
    """


def test_level_3_multiline_trailing_lambda_error_messages():
    """验证 check/require/requireNotNull/checkNotNull 的多行尾随 lambda 错误消息正常获得语法豁免。"""
    code = MULTILINE_ASSERTION_MESSAGES
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as tf:
        tf.write(code)
        tf.flush()
        findings = extract_strings_from_kotlin_file(Path(tf.name))

    exempt_map = {f.content: (f.is_exempt, f.exempt_reason) for f in findings}

    # 误报消除断言 (所有合法的标准库前置断言懒加载提示均应正确豁免)
    assert exempt_map["账户信息不能为空"] == (True, "syntax_check/require/assert/error")
    assert exempt_map["用户必须处于激活状态"] == (True, "syntax_check/require/assert/error")
    assert exempt_map["会话令牌无效或已过期"] == (True, "syntax_check/require/assert/error")
    assert exempt_map["充值金额必须大于零"] == (True, "syntax_check/require/assert/error")
    assert exempt_map["大括号独占一行配置错误"] == (True, "syntax_check/require/assert/error")
    assert exempt_map["多层嵌套参数校验失败"] == (True, "syntax_check/require/assert/error")


def test_level_3_block_barrier_negative_isolation():
    """验证块屏障防线：普通 lambda、UI 容器、多行 if 条件等非断言尾随 lambda 严禁被误豁免。"""
    code = NON_ASSERTION_BLOCKS
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as tf:
        tf.write(code)
        tf.flush()
        findings = extract_strings_from_kotlin_file(Path(tf.name))

    exempt_map = {f.content: (f.is_exempt, f.exempt_reason) for f in findings}

    # 负向严格断言：非断言 lambda 及后续控制块文案严禁豁免
    assert exempt_map["列表项普通文案"] == (False, None)
    assert exempt_map["映射普通文案"] == (False, None)
    assert exempt_map["按钮文案"] == (False, None)
    assert exempt_map["卡片文案"] == (False, None)
    assert exempt_map["let作用域文案"] == (False, None)
    assert exempt_map["run作用域文案"] == (False, None)
    assert exempt_map["if分支内文案"] == (False, None)
    assert exempt_map["结账普通文案"] == (False, None)
    assert exempt_map["异步回调普通文案"] == (False, None)
    assert exempt_map["后置兜底用户提示"] == (False, None)

    # 唯有合法的前置断言消息获得豁免
    assert exempt_map["前置合法异常提示"] == (True, "syntax_check/require/assert/error")


def test_control_flow_with_assertion_condition_not_exempt():
    """用例组 3: if/while 条件包含 checkNotNull/check 时，主体代码块首行文案必须判定为 is_exempt == False。"""
    code = """
    package com.test
    fun testControlFlowAssertionCondition(x: String?, items: List<String>) {
        if (checkNotNull(x)) {
            showToast("保存成功")
        }
        if (check(items.isNotEmpty())) {
            showSnackbar("列表加载完成")
        }
        while (requireNotNull(x).isNotEmpty()) {
            displayNotice("循环提示")
            break
        }
    }
    """
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as tf:
        tf.write(code)
        tf.flush()
        findings = extract_strings_from_kotlin_file(Path(tf.name))

    exempt_map = {f.content: (f.is_exempt, f.exempt_reason) for f in findings}
    assert exempt_map["保存成功"] == (False, None)
    assert exempt_map["列表加载完成"] == (False, None)
    assert exempt_map["循环提示"] == (False, None)


@pytest.mark.parametrize("expression", [
    'Text(if (checkNotNull(state).ready) "已连接" else "未连接")',
    'Text(checkNotNull(state).label ?: "未连接")',
    'render(checkNotNull(state), "未连接")',
    'Text(checkNotNull("未连接"))',
    'check(showDialog("未连接"))',
])
def test_completed_assertion_does_not_exempt_ui_expression(expression):
    """断言返回值参与界面表达式时，错误消息范围外的文字仍须资源化。"""
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as source:
        source.write(f"fun ui() {{ {expression} }}\n")
        source.flush()
        findings = extract_strings_from_kotlin_file(Path(source.name))

    assert findings
    assert all(not finding.is_exempt for finding in findings)


@pytest.mark.parametrize("expression", [
    'Text(if (checkNotNull(state) { "状态不能为空" }.ready) "已连接" else "未连接")',
    'render(checkNotNull(state) { "状态不能为空" }, "未连接")',
    'render(checkNotNull(state) { buildMessage { "状态不能为空" } }, "未连接")',
    '''render(
        checkNotNull(state) { "状态不能为空" },
        "未连接"
    )''',
    '''Text(if (checkNotNull(state) {
        "状态不能为空"
    }.ready) "已连接" else "未连接")''',
])
def test_closed_assertion_message_lambda_does_not_exempt_outer_text(expression):
    """消息 lambda 结束后，参数内、条件内和跨行的界面文字都恢复检查。"""
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as source:
        source.write(f"fun ui() {{ {expression} }}\n")
        source.flush()
        findings = extract_strings_from_kotlin_file(Path(source.name))

    exempt_map = {finding.content: finding.is_exempt for finding in findings}
    assert exempt_map["状态不能为空"] is True
    assert exempt_map["未连接"] is False
    if "已连接" in exempt_map:
        assert exempt_map["已连接"] is False


@pytest.mark.parametrize("function_name", ["check", "require", "checkNotNull", "requireNotNull", "assert"])
@pytest.mark.parametrize("arguments", [
    'lazyMessage = { "诊断" }, value = showDialog("界面")',
    'value = showDialog("界面"), lazyMessage = { "诊断" }',
    'showDialog("界面"), lazyMessage = { "诊断" }',
    'value = showDialog("界面"), { "诊断" }',
])
def test_assertion_named_arguments_exempt_only_the_message(function_name, arguments):
    """消息参数按名称识别，任意命名顺序或合法混用都不能豁免业务值中的界面文字。"""
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as source:
        source.write(f"fun validate() {{ {function_name}({arguments}) }}\n")
        source.flush()
        findings = extract_strings_from_kotlin_file(Path(source.name))

    assert {finding.content: finding.is_exempt for finding in findings} == {"诊断": True, "界面": False}


@pytest.mark.parametrize("argument", ['"诊断"', 'message = "诊断"'])
def test_error_positional_and_named_message_do_not_exempt_outer_text(argument):
    """error 的位置或命名消息均可豁免，但相邻普通文字仍须资源化。"""
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as source:
        source.write(f'fun validate() {{ render(error({argument}), "界面") }}\n')
        source.flush()
        findings = extract_strings_from_kotlin_file(Path(source.name))

    assert {finding.content: finding.is_exempt for finding in findings} == {"诊断": True, "界面": False}


def test_assertion_with_inline_lambda_condition_exempt():
    """用例组 4: check/require 条件内含有 lambda (如 any { it.isActive }) 时，必须判定为 is_exempt == True。"""
    code = """
    package com.test
    fun testAssertionWithLambdaCondition(users: List<String>, items: List<String>) {
        check(users.any { it.isNotEmpty() }) {
            "错误提示"
        }
        require(items.isNotEmpty() && items.all { it.isNotBlank() }) {
            "所有项必须有效"
        }
        checkNotNull(items.find { it == "target" }) {
            "找不到指定项"
        }
        requireNotNull(users.firstOrNull { it == "admin" }) {
            "找不到首个有效用户"
        }
    }
    """
    with tempfile.NamedTemporaryFile("w", suffix=".kt", encoding="utf-8", delete=False) as tf:
        tf.write(code)
        tf.flush()
        findings = extract_strings_from_kotlin_file(Path(tf.name))

    exempt_map = {f.content: (f.is_exempt, f.exempt_reason) for f in findings}
    assert exempt_map["错误提示"] == (True, "syntax_check/require/assert/error")
    assert exempt_map["所有项必须有效"] == (True, "syntax_check/require/assert/error")
    assert exempt_map["找不到指定项"] == (True, "syntax_check/require/assert/error")
    assert exempt_map["找不到首个有效用户"] == (True, "syntax_check/require/assert/error")
