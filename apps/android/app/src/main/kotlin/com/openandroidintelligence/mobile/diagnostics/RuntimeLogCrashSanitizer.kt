package com.openandroidintelligence.mobile.diagnostics

internal object RuntimeLogCrashSanitizer {
    const val MAX_FRAMES = 12
    private const val REDACTED = "redacted"
    private val trustedNamespaces = listOf(
        "com.openandroidintelligence.", "com.android.", "android.", "androidx.", "dalvik.", "libcore.",
        "java.", "javax.", "jdk.internal.", "kotlin.", "kotlinx.coroutines.", "okhttp3.", "okio.",
    )
    private val classPattern = Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+")
    private val methodPattern = Regex("[A-Za-z_$][A-Za-z0-9_$-]*")
    private val appLoader = RuntimeLogCrashSanitizer::class.java.classLoader
    private val platformLoader = Throwable::class.java.classLoader

    fun capture(cause: Throwable): RuntimeCrashDetails = RuntimeCrashDetails(
        exceptionClass = cause.javaClass.takeIf(::isTrusted)?.name ?: REDACTED,
        // 只读取顶层异常的定位字段，消息、原始文件名和原因链不会进入记录。
        frames = cause.stackTrace.take(MAX_FRAMES).map { frame ->
            frame(frame.className, frame.methodName, frame.lineNumber)
        },
    )

    fun exceptionClass(name: String): String = resolve(name)
        ?.takeIf(Throwable::class.java::isAssignableFrom)?.name ?: REDACTED

    fun frame(className: String, methodName: String, lineNumber: Int?): RuntimeStackFrame {
        val type = resolve(className) ?: return RuntimeStackFrame(REDACTED, REDACTED, null)
        val safeMethod = methodName.takeIf { isDeclaredMethod(type, it) }
            ?: return RuntimeStackFrame(type.name, REDACTED, null)
        return RuntimeStackFrame(type.name, safeMethod, lineNumber?.takeIf { it in 1..65_535 })
    }

    private fun resolve(name: String): Class<*>? {
        if (!isAllowedName(name)) return null
        // 只查找已安装的代码符号，关闭类初始化，也不使用当前线程可变的类加载器。
        return resolveSymbol { Class.forName(name, false, appLoader).takeIf(::isTrusted) }
    }

    private fun isTrusted(type: Class<*>): Boolean = isAllowedName(type.name) &&
        (type.classLoader === appLoader || type.classLoader === platformLoader)

    private fun isAllowedName(name: String): Boolean = name.length <= 192 &&
        trustedNamespaces.any(name::startsWith) && classPattern.matches(name)

    private fun isDeclaredMethod(type: Class<*>, name: String): Boolean {
        if (name == "<init>" || name == "<clinit>") return true
        if (name.length > 96 || !methodPattern.matches(name)) return false
        return resolveSymbol { type.declaredMethods.any { it.name == name } } == true
    }

    // 查不到安全符号时只返回空值，由调用方替换为固定标记。原异常可能含输入符号。
    private inline fun <T> resolveSymbol(block: () -> T): T? = runCatching(block).getOrElse { failure ->
        when (failure) {
            is ClassNotFoundException, is LinkageError, is SecurityException -> null
            else -> throw failure
        }
    }
}
