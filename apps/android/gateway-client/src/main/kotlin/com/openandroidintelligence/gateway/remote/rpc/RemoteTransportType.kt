package com.openandroidintelligence.gateway.remote.rpc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Remote 数据隧道实际承载的传输路由类型。 */
enum class RemoteTransportType(val wireValue: String) {
    LAN("lan"),
    P2P("p2p"),
    TURN("turn"),
    RELAY("relay");

    companion object {
        /** 将协议层路由标识解析为领域传输路由枚举，未知值返回 null。 */
        fun fromWireValue(raw: String?): RemoteTransportType? = when (raw?.trim()?.lowercase()) {
            "lan" -> LAN
            "p2p" -> P2P
            "turn" -> TURN
            "relay" -> RELAY
            else -> null
        }
    }
}

internal val EmptyActiveTransport: StateFlow<RemoteTransportType?> = MutableStateFlow(null)
