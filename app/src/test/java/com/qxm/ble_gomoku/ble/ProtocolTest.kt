package com.qxm.ble_gomoku.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    @Test
    fun moveRoundTrip() {
        val p = Packet.decode(Message.Move(7, 9).encode(42))
        assertNotNull(p)
        assertEquals(42, p!!.seq)
        assertEquals(Message.Move(7, 9), p.message)
    }

    @Test
    fun highSequenceNumberIsUnsigned() {
        val p = Packet.decode(Message.Resign.encode(200))!!
        assertEquals(200, p.seq)
        assertEquals(Message.Resign, p.message)
    }

    @Test
    fun inviteRoundTripKeepsSessionId() {
        val p = Packet.decode(Message.Invite(0x12345678, "小明").encode(0))!!
        assertEquals(Message.Invite(0x12345678, "小明"), p.message)
    }

    @Test
    fun inviteFitsDefaultMtu() {
        // 默认 MTU 23，单次写入最多 20 字节
        val frame = Message.Invite(1, "一二三四五六七八九十").encode(0)
        assertTrue("size=${frame.size}", frame.size <= 20)
    }

    @Test
    fun nameTruncationKeepsValidUtf8() {
        val cut = nameBytes("一二三四五六")
        assertEquals("一二三四", String(cut, Charsets.UTF_8))
    }

    @Test
    fun ackRoundTrip() {
        val p = Packet.decode(Message.Ack.encode(5))!!
        assertEquals(5, p.seq)
        assertEquals(Message.Ack, p.message)
    }

    @Test
    fun resumeRoundTrip() {
        val msg = Message.Resume(sessionId = 987654321, moveCount = 37, lastRow = 7, lastCol = 9)
        val p = Packet.decode(msg.encode(3))!!
        assertEquals(msg, p.message)
    }

    @Test
    fun resumeWithNoMovesUsesMinusOne() {
        val msg = Message.Resume(sessionId = 5, moveCount = 0, lastRow = -1, lastCol = -1)
        val p = Packet.decode(msg.encode(0))!!
        assertEquals(msg, p.message)
    }

    @Test
    fun truncatedFramesAreRejected() {
        assertNull(Packet.decode(byteArrayOf(MsgType.MOVE, 1, 2)))
        assertNull(Packet.decode(byteArrayOf(MsgType.INVITE, 1, 0, 0)))
        assertNull(Packet.decode(byteArrayOf(MsgType.RESUME, 1, 0, 0, 0, 1, 0, 3)))
    }
}
