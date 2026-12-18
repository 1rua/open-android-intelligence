"""验证停止任务时只能重新读取当前运行时的 Kotlin 正反例。"""

SERVICE = "class CallLogSyncJobService"
SIGNATURE = "override fun onStopJob(params: JobParameters): Boolean"
LOOKUP = "retryCallLogJobAfterStop { CallLogRuntimeFactoryRegistry.create(applicationContext) }"
DENY = "retryCallLogJobAfterStop { CallLogRuntime.denyFirst() }"
CONSTRUCTOR = '(val decoy: Object = object : Object() { override fun toString() = "decoy" })'


def service(member: str, constructor="") -> str:
    return f"{SERVICE}{constructor} {{\n{member}\n}}"


def block(body: str) -> str:
    return f"{SIGNATURE} {{\n{body}\n}}"


def accepted_overrides() -> dict[str, str]:
    direct = block(f"return {LOOKUP}")
    return {
        "直接返回": service(direct),
        "expression": service(f"{SIGNATURE} = {LOOKUP}"),
        "构造器匿名对象": service(direct, CONSTRUCTOR),
        "参数允许合法改名": service(direct.replace("params:", "job:")),
    }


def rejected_overrides() -> dict[str, str]:
    overload = block(f"return {LOOKUP}").replace("JobParameters)", "JobParameters, extra: Int)")
    return {
        "返回表达式后追加条件": service(block(f"return {LOOKUP} == true")),
        "单表达式后追加条件": service(f"{SIGNATURE} = {LOOKUP} == true"),
        "多个返回值": service(block(f"if (ready) {{ return {LOOKUP} }}\nreturn {LOOKUP}")),
        "构造器匿名对象掩盖错误返回值": service(block(f"return {DENY}"), CONSTRUCTOR),
        "仅错误重载": service(overload),
        "错误重载与实际方法并存": service(overload + "\n" + block(f"return {DENY}")),
    }


def retry_decoys() -> dict[str, str]:
    fake = f"{SIGNATURE} {{ return {LOOKUP} }}"
    bad = block(f"return {DENY}")
    cases = {
        "行注释": f"// {fake}",
        "块注释": f"/* {fake} */",
        "嵌套块注释": f"/* 外层 /* {fake} */ */",
        "普通字符串": f'val decoy = "{fake}"',
        "转义字符串": f'val decoy = "prefix \\"{fake}\\" suffix"',
        "原始字符串": f'val decoy = """{fake}"""',
    }
    decoys = {name: service(f"{text}\n{bad}") for name, text in cases.items()}
    for name, body in {
        "局部变量": f"val decoy = {LOOKUP}",
        "局部函数": f"fun decoy() = {LOOKUP}",
        "嵌套函数": f"val decoy = {{ {LOOKUP} }}",
        "不可达分支": f"if (false) {{ return {LOOKUP} }}",
    }.items():
        decoys[name] = service(block(f"{body}\nreturn {DENY}"))
    return decoys
