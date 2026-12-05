package com.openandroidintelligence.conversation.model

/** Remote 实时连接底层实际承载的传输路由类型。 */
enum class RemoteTransportRoute {
    LAN,
    P2P,
    TURN,
    RELAY,
}
