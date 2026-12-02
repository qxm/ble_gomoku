package com.qxm.ble_gomoku.viewmodel

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.qxm.ble_gomoku.ble.BleController
import com.qxm.ble_gomoku.ble.BleController.DiscoveredDevice
import com.qxm.ble_gomoku.ble.BleController.Event
import com.qxm.ble_gomoku.ble.BleController.Role
import com.qxm.ble_gomoku.game.GomokuGame
import com.qxm.ble_gomoku.game.Stone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Phase { IDLE, HOSTING, SCANNING, CONNECTING, WAITING_ACCEPT, PLAYING, RECONNECTING, GAME_OVER }

/** 终局后「再来一局」的协商状态 */
enum class RematchState { NONE, REQUESTED, INCOMING }

data class UiState(
    val phase: Phase = Phase.IDLE,
    val nickname: String = Build.MODEL.take(12),
    val devices: List<DiscoveredDevice> = emptyList(),
    val incomingInvite: String? = null,
    val board: List<List<Stone>> = GomokuGame().snapshot(),
    val myStone: Stone = Stone.BLACK,
    val turn: Stone = Stone.BLACK,
    val winner: Stone? = null,
    val isDraw: Boolean = false,
    val message: String? = null,
    /** 终局后链路仍在，可以再来一局 */
    val canRematch: Boolean = false,
    val rematch: RematchState = RematchState.NONE,
)

class GameViewModel(app: Application) : AndroidViewModel(app) {

    private val ble = BleController(app)
    private val game = GomokuGame()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        viewModelScope.launch { ble.events.collect { handleEvent(it) } }
    }

    // ---------------- 用户操作 ----------------

    fun setNickname(name: String) {
        _state.update { it.copy(nickname = name.take(12)) }
    }

    fun startHosting() {
        ble.startHosting(_state.value.nickname)
        resetGame(Stone.BLACK, Phase.HOSTING, "你已可被发现，等待对方邀请…")
    }

    fun startScan() {
        ble.startScan()
        _state.update { it.copy(phase = Phase.SCANNING, devices = emptyList(), message = "正在搜索附近玩家…") }
    }

    fun connect(target: DiscoveredDevice) {
        ble.connect(target, _state.value.nickname)
        _state.update { it.copy(phase = Phase.CONNECTING, message = "正在连接 ${target.name}…") }
    }

    fun acceptInvite() {
        ble.respondInvite(true)
        resetGame(Stone.WHITE, Phase.PLAYING, "对局开始，你执白，对方先手")
    }

    fun rejectInvite() {
        ble.respondInvite(false)
        _state.update { it.copy(incomingInvite = null, message = "已拒绝邀请") }
    }

    fun onCellClick(row: Int, col: Int) {
        val s = _state.value
        if (s.phase != Phase.PLAYING || game.currentTurn != s.myStone) return
        if (!game.place(row, col, s.myStone)) return
        ble.sendMove(row, col)
        syncBoard(
            when {
                game.winner == s.myStone -> "你五连获胜！"
                game.isDraw -> "平局"
                else -> "等待对方落子"
            }
        )
    }

    fun resign() {
        val s = _state.value
        if (s.phase != Phase.PLAYING) return
        ble.sendResign()
        ble.endSession()
        _state.update {
            it.copy(
                phase = Phase.GAME_OVER, winner = s.myStone.opponent, message = "你已认输",
                canRematch = ble.isLinked, rematch = RematchState.NONE
            )
        }
    }

    // ---------------- 再来一局 ----------------

    fun requestRematch() {
        val s = _state.value
        if (s.phase != Phase.GAME_OVER || !s.canRematch || s.rematch != RematchState.NONE) return
        ble.sendRematchRequest()
        _state.update { it.copy(rematch = RematchState.REQUESTED, message = "已向对方发出请求，等待回应…") }
    }

    fun acceptRematch() {
        if (_state.value.rematch != RematchState.INCOMING) return
        ble.respondRematch(true)
        startRematchGame()
    }

    fun declineRematch() {
        if (_state.value.rematch != RematchState.INCOMING) return
        ble.respondRematch(false)
        _state.update { it.copy(rematch = RematchState.NONE, message = "已拒绝再来一局") }
    }

    /** 新一局：黑白互换（上一局执黑的这局执白），在现有链路上重新建立会话 */
    private fun startRematchGame() {
        val mine = _state.value.myStone.opponent
        ble.startNewRound()
        resetGame(
            mine, Phase.PLAYING,
            if (mine == Stone.BLACK) "新的一局，你执黑先手" else "新的一局，你执白，对方先手"
        )
    }

    private fun onRematchRequested() {
        val s = _state.value
        when {
            // 我这边还没结束或已无法再战，礼貌拒绝，免得对方一直等
            s.phase != Phase.GAME_OVER || !s.canRematch -> ble.respondRematch(false)
            // 双方同时提出，直接开局
            s.rematch == RematchState.REQUESTED -> startRematchGame()
            else -> _state.update { it.copy(rematch = RematchState.INCOMING) }
        }
    }

    /** 断开连接并回到大厅 */
    fun leave() {
        ble.close()
        game.reset()
        _state.update { UiState(nickname = it.nickname) }
    }

    override fun onCleared() {
        super.onCleared()
        ble.release()
    }

    // ---------------- 事件处理 ----------------

    private fun handleEvent(e: Event) {
        when (e) {
            is Event.DeviceFound -> _state.update { s ->
                val list = s.devices.filterNot { it.address == e.device.address } + e.device
                s.copy(devices = list.sortedByDescending { it.rssi })
            }

            is Event.Connected -> {
                if (e.role == Role.GUEST) {
                    _state.update { it.copy(phase = Phase.WAITING_ACCEPT, message = "已连接，等待对方接受邀请…") }
                } else {
                    _state.update { it.copy(message = "对方已连接，等待邀请…") }
                }
            }

            is Event.InviteReceived -> _state.update {
                it.copy(incomingInvite = e.nickname, message = null)
            }

            is Event.InviteAccepted -> resetGame(Stone.BLACK, Phase.PLAYING, "对方已接受，你执黑先手")

            is Event.InviteRejected -> _state.update {
                it.copy(phase = Phase.IDLE, message = "对方拒绝了邀请")
            }

            is Event.MoveReceived -> onRemoteMove(e.row, e.col)

            is Event.ResignReceived -> {
                ble.endSession()
                _state.update {
                    it.copy(
                        phase = Phase.GAME_OVER, winner = it.myStone, message = "对方认输，你赢了",
                        canRematch = ble.isLinked, rematch = RematchState.NONE
                    )
                }
            }

            is Event.Disconnected -> onDisconnected(e.reason)

            is Event.Error -> _state.update { it.copy(message = e.message) }

            Event.Reconnecting -> onReconnecting()

            is Event.Reconnected -> onReconnected(e.role)

            is Event.ResumeReceived -> onResume(e)

            Event.BluetoothOff -> onBluetoothOff()

            Event.RematchRequested -> onRematchRequested()

            Event.RematchAccepted -> {
                if (_state.value.rematch == RematchState.REQUESTED) startRematchGame()
            }

            Event.RematchDeclined -> {
                if (_state.value.rematch == RematchState.REQUESTED) {
                    _state.update { it.copy(rematch = RematchState.NONE, message = "对方拒绝了再来一局") }
                }
            }
        }
    }

    private fun onRemoteMove(row: Int, col: Int) {
        val s = _state.value
        if (s.phase != Phase.PLAYING) return
        val opp = s.myStone.opponent
        if (!game.place(row, col, opp)) {
            _state.update { it.copy(message = "收到非法落子，已忽略") }
            return
        }
        syncBoard(
            when {
                game.winner == opp -> "对方五连获胜"
                game.isDraw -> "平局"
                else -> "轮到你落子"
            }
        )
    }

    // ---------------- 断线重连 ----------------

    private fun onReconnecting() {
        val p = _state.value.phase
        if (p == Phase.PLAYING || p == Phase.RECONNECTING) {
            _state.update {
                it.copy(phase = Phase.RECONNECTING, message = "连接中断，正在重新连接（最长 60 秒）…")
            }
        }
    }

    private fun onReconnected(role: Role) {
        if (_state.value.phase != Phase.RECONNECTING) return
        _state.update { it.copy(message = "已重新连接，正在同步棋局…") }
        // GUEST 先发进度；HOST 收到后再回复
        if (role == Role.GUEST) sendResume()
    }

    /**
     * 对齐双方进度。双方轮流落子且每步都要确认，所以进度最多差 1 步：
     *  对方多 1 步 → 补上对方的最后一手；相同 → 无需处理；对方少 1 步 → 我方的 RESUME 会补给对方
     */
    private fun onResume(e: Event.ResumeReceived) {
        val s = _state.value
        if (s.phase != Phase.RECONNECTING) return

        val diff = e.moveCount - game.moveCount
        if (diff !in -1..1) return desync()
        if (diff == 1 && !game.place(e.lastRow, e.lastCol, s.myStone.opponent)) return desync()

        if (e.respond) sendResume()

        _state.update { it.copy(phase = Phase.PLAYING) }
        syncBoard(
            when {
                game.winner != null || game.isDraw ->
                    if (game.winner == s.myStone) "你五连获胜！" else if (game.isDraw) "平局" else "对方五连获胜"
                game.currentTurn == s.myStone -> "已恢复对局，轮到你落子"
                else -> "已恢复对局，等待对方落子"
            }
        )
    }

    private fun sendResume() {
        val last = game.lastMove
        ble.sendResume(game.moveCount, last?.first ?: -1, last?.second ?: -1)
    }

    private fun desync() {
        ble.endSession()
        _state.update {
            it.copy(
                phase = Phase.GAME_OVER, winner = null, message = "双方棋局不一致，对局结束",
                canRematch = ble.isLinked, rematch = RematchState.NONE
            )
        }
    }

    private fun onDisconnected(reason: String) {
        when (_state.value.phase) {
            Phase.PLAYING, Phase.RECONNECTING -> _state.update {
                it.copy(
                    phase = Phase.GAME_OVER, winner = null, message = "$reason，对局结束",
                    canRematch = false, rematch = RematchState.NONE
                )
            }
            // 房主断开后继续可见（BleController 会重新广播）
            Phase.HOSTING -> _state.update {
                it.copy(incomingInvite = null, message = "$reason，继续等待邀请")
            }
            // 终局后对方离开：不能再来一局了
            Phase.GAME_OVER -> {
                val s = _state.value
                if (s.canRematch || s.rematch != RematchState.NONE) {
                    _state.update {
                        it.copy(canRematch = false, rematch = RematchState.NONE, message = "$reason，无法再来一局")
                    }
                }
            }
            Phase.IDLE -> Unit
            else -> _state.update { it.copy(phase = Phase.IDLE, incomingInvite = null, message = reason) }
        }
    }

    private fun onBluetoothOff() {
        when (_state.value.phase) {
            Phase.HOSTING, Phase.SCANNING, Phase.CONNECTING, Phase.WAITING_ACCEPT -> {
                game.reset()
                _state.update { UiState(nickname = it.nickname, message = "蓝牙已关闭") }
            }
            Phase.GAME_OVER -> _state.update {
                it.copy(canRematch = false, rematch = RematchState.NONE, message = "蓝牙已关闭，无法再来一局")
            }
            else -> Unit
        }
    }

    // ---------------- 内部工具 ----------------

    private fun resetGame(myStone: Stone, phase: Phase, message: String?) {
        game.reset()
        _state.update {
            it.copy(
                phase = phase,
                myStone = myStone,
                board = game.snapshot(),
                turn = game.currentTurn,
                winner = null,
                isDraw = false,
                incomingInvite = null,
                canRematch = false,
                rematch = RematchState.NONE,
                message = message
            )
        }
    }

    private fun syncBoard(message: String) {
        if (game.isOver) ble.endSession()
        val linked = game.isOver && ble.isLinked
        _state.update {
            it.copy(
                board = game.snapshot(),
                turn = game.currentTurn,
                winner = game.winner,
                isDraw = game.isDraw,
                phase = if (game.isOver) Phase.GAME_OVER else it.phase,
                canRematch = linked,
                rematch = if (game.isOver) RematchState.NONE else it.rematch,
                message = message
            )
        }
    }
}
