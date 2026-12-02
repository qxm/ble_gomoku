package com.qxm.ble_gomoku.ble

import org.junit.Assert.assertEquals
import org.junit.Test

class RematchProtocolTest {

    @Test
    fun rematchMessagesRoundTrip() {
        for (msg in listOf(Message.RematchRequest, Message.RematchAccept, Message.RematchDecline)) {
            val p = Packet.decode(msg.encode(9))!!
            assertEquals(9, p.seq)
            assertEquals(msg, p.message)
        }
    }

    @Test
    fun rematchTypesAreDistinctFromOtherMessages() {
        val types = listOf(
            MsgType.INVITE, MsgType.ACCEPT, MsgType.REJECT, MsgType.MOVE, MsgType.RESIGN,
            MsgType.ACK, MsgType.RESUME, MsgType.REMATCH_REQ, MsgType.REMATCH_YES, MsgType.REMATCH_NO
        )
        assertEquals(types.size, types.toSet().size)
    }
}
