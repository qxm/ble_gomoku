package com.qxm.ble_gomoku.ble

import java.util.UUID

object BleConstants {
    val SERVICE_UUID: UUID = UUID.fromString("0000FFF0-0000-1000-8000-00805F9B34FB")
    val GAME_CHAR_UUID: UUID = UUID.fromString("0000FFF1-0000-1000-8000-00805F9B34FB")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    /** 厂商数据 ID，用于在 scan response 中携带昵称（Demo 用，正式发布请换成自己申请的 ID） */
    const val MANUFACTURER_ID = 0xFFFF

    /** 昵称最大字节数（INVITE 帧：2B 头 + 4B 会话ID + 昵称，需 ≤ 20B 以适配默认 MTU） */
    const val MAX_NAME_BYTES = 14
}
