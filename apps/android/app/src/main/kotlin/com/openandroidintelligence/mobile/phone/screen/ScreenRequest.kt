package com.openandroidintelligence.screen

import com.openandroidintelligence.control.ScreenAction
import com.openandroidintelligence.control.ScreenEffectConfirmation
import com.openandroidintelligence.control.ScreenReadQuery

/** 主体只由认证连接提供，参数不能替换。 */
data class ScreenRequest(
    val owner: String,
    val requestId: String,
    val beforeDispatch: () -> Unit,
    val confirmScreenEffect: () -> Unit = {},
    val screenEffectConfirmation: ScreenEffectConfirmation = ScreenEffectConfirmation(),
)

sealed interface ScreenCommand {
    data class DumpTree(val query: ScreenReadQuery) : ScreenCommand
    data class CaptureSom(val annotate: Boolean = true) : ScreenCommand
    data class Screen(val snapshotId: String, val action: ScreenAction) : ScreenCommand
}

data class ScreenResponse(
    val result: Map<String, Any?>,
    val image: ByteArray? = null,
    val ui: Map<String, Any?>? = null,
)

object NativePhoneScreenRegistry {
    @Volatile var current: NativePhoneScreen? = null
        internal set
}
