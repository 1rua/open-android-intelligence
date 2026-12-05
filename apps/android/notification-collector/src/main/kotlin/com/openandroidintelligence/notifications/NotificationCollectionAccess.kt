package com.openandroidintelligence.notifications

/** 共享被动读取的生命周期门槛，默认在读取系统快照或正文之前拒绝。 */
object NotificationCollectionAccess {
    @Volatile private var access: () -> Boolean = { false }

    fun install(allowed: () -> Boolean) { access = allowed }

    fun isAllowed(): Boolean = allows(access)

    /** 延迟提取前和交付前均使用同一条已安装的读取门槛。 */
    internal fun <T> capture(read: () -> T): T? {
        val current = access
        if (!allows(current)) return null
        val value = read()
        return value.takeIf { access === current && allows(current) }
    }

    private fun allows(current: () -> Boolean): Boolean = try { current() } catch (_: Exception) { false }
}
