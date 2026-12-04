package com.openandroidintelligence.gateway.remote.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteTransportTypeTest {
    @Test fun 解析四种协议路由且保留其标准表示() {
        val expected = mapOf(
            "lan" to RemoteTransportType.LAN,
            "p2p" to RemoteTransportType.P2P,
            "turn" to RemoteTransportType.TURN,
            "relay" to RemoteTransportType.RELAY,
        )
        for ((wire, transport) in expected) {
            assertEquals(wire, transport.wireValue)
            assertEquals(transport, RemoteTransportType.fromWireValue(wire))
            assertEquals(transport, RemoteTransportType.fromWireValue(" ${wire.uppercase()}\t"))
        }
    }

    @Test fun 未知或空路由没有对应枚举() {
        for (wire in listOf(null, "", " \t", "unknown")) {
            assertNull(RemoteTransportType.fromWireValue(wire))
        }
    }
}
