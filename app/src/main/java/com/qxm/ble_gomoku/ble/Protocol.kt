package com.qxm.ble_gomoku.ble

/**
 * 帧格式：[类型 1B][序号 1B][负载 N B]，整帧需 ≤ 20B（默认 MTU 23）
 *  INVITE  : [会话ID 4B][昵称 UTF-8]
 *  ACCEPT / REJECT / RESIGN : 无负载
 *  MOVE    : [行 1B][列 1B]
 *  ACK     : 无负载，序号字段为被确认的数据帧序号
 *  RESUME  : [会话ID 4B][已落子数 2B][最后一手行 1B][最后一手列 1B]（0xFF 表示无）
 *  REMATCH_REQ / REMATCH_YES / REMATCH_NO : 无负载，终局后「再来一局」的请求与回应
 */
object MsgType {
    const val INVITE: Byte = 0x01
    const val ACCEPT: Byte = 0x02
    const val REJECT: Byte = 0x03
    const val MOVE: Byte = 0x04
    const val RESIGN: Byte = 0x05
    const val ACK: Byte = 0x06
    const val RESUME: Byte = 0x07
    const val REMATCH_REQ: Byte = 0x08
    const val REMATCH_YES: Byte = 0x09
    const val REMATCH_NO: Byte = 0x0A
}

/** 按 UTF-8 字符边界截断，避免截出半个汉字 */
internal fun nameBytes(name: String): ByteArray {
    val bytes = name.toByteArray(Charsets.UTF_8)
    val max = BleConstants.MAX_NAME_BYTES
    if (bytes.size <= max) return bytes
    var end = max
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    return bytes.copyOfRange(0, end)
}

internal fun Int.toBytes4(): ByteArray = byteArrayOf(
    (this ushr 24).toByte(), (this ushr 16).toByte(), (this ushr 8).toByte(), this.toByte()
)

internal fun ByteArray.int32At(i: Int): Int =
    ((this[i].toInt() and 0xFF) shl 24) or
        ((this[i + 1].toInt() and 0xFF) shl 16) or
        ((this[i + 2].toInt() and 0xFF) shl 8) or
        (this[i + 3].toInt() and 0xFF)

private fun coordByte(v: Int): Byte = (if (v < 0) 0xFF else v).toByte()
private fun coordInt(b: Byte): Int = (b.toInt() and 0xFF).let { if (it == 0xFF) -1 else it }

sealed class Message {
    abstract val type: Byte
    abstract fun payload(): ByteArray

    fun encode(seq: Int): ByteArray = byteArrayOf(type, seq.toByte()) + payload()

    data class Invite(val sessionId: Int, val nickname: String) : Message() {
        override val type: Byte = MsgType.INVITE
        override fun payload(): ByteArray = sessionId.toBytes4() + nameBytes(nickname)
    }

    object Accept : Message() {
        override val type: Byte = MsgType.ACCEPT
        override fun payload(): ByteArray = ByteArray(0)
    }

    object Reject : Message() {
        override val type: Byte = MsgType.REJECT
        override fun payload(): ByteArray = ByteArray(0)
    }

    data class Move(val row: Int, val col: Int) : Message() {
        override val type: Byte = MsgType.MOVE
        override fun payload(): ByteArray = byteArrayOf(row.toByte(), col.toByte())
    }

    object Resign : Message() {
        override val type: Byte = MsgType.RESIGN
        override fun payload(): ByteArray = ByteArray(0)
    }

    object Ack : Message() {
        override val type: Byte = MsgType.ACK
        override fun payload(): ByteArray = ByteArray(0)
    }

    object RematchRequest : Message() {
        override val type: Byte = MsgType.REMATCH_REQ
        override fun payload(): ByteArray = ByteArray(0)
    }

    object RematchAccept : Message() {
        override val type: Byte = MsgType.REMATCH_YES
        override fun payload(): ByteArray = ByteArray(0)
    }

    object RematchDecline : Message() {
        override val type: Byte = MsgType.REMATCH_NO
        override fun payload(): ByteArray = ByteArray(0)
    }

    data class Resume(val sessionId: Int, val moveCount: Int, val lastRow: Int, val lastCol: Int) : Message() {
        override val type: Byte = MsgType.RESUME
        override fun payload(): ByteArray = sessionId.toBytes4() + byteArrayOf(
            (moveCount ushr 8).toByte(), moveCount.toByte(), coordByte(lastRow), coordByte(lastCol)
        )
    }
}

/** 解码后的帧：seq 为数据帧序号（ACK 帧中则是被确认的序号） */
data class Packet(val seq: Int, val message: Message) {
    companion object {
        fun decode(bytes: ByteArray): Packet? {
            if (bytes.size < 2) return null
            val seq = bytes[1].toInt() and 0xFF
            val body = bytes.copyOfRange(2, bytes.size)
            val message: Message = when (bytes[0]) {
                MsgType.INVITE ->
                    if (body.size >= 4) Message.Invite(body.int32At(0), String(body, 4, body.size - 4, Charsets.UTF_8))
                    else return null
                MsgType.ACCEPT -> Message.Accept
                MsgType.REJECT -> Message.Reject
                MsgType.MOVE -> if (body.size >= 2) Message.Move(body[0].toInt(), body[1].toInt()) else return null
                MsgType.RESIGN -> Message.Resign
                MsgType.ACK -> Message.Ack
                MsgType.REMATCH_REQ -> Message.RematchRequest
                MsgType.REMATCH_YES -> Message.RematchAccept
                MsgType.REMATCH_NO -> Message.RematchDecline
                MsgType.RESUME ->
                    if (body.size >= 8) Message.Resume(
                        sessionId = body.int32At(0),
                        moveCount = ((body[4].toInt() and 0xFF) shl 8) or (body[5].toInt() and 0xFF),
                        lastRow = coordInt(body[6]),
                        lastCol = coordInt(body[7])
                    ) else return null
                else -> return null
            }
            return Packet(seq, message)
        }
    }
}
