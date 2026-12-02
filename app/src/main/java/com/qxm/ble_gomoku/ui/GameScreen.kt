package com.qxm.ble_gomoku.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import com.qxm.ble_gomoku.ble.BleController.DiscoveredDevice
import com.qxm.ble_gomoku.game.Stone
import com.qxm.ble_gomoku.viewmodel.GameViewModel
import com.qxm.ble_gomoku.viewmodel.Phase
import com.qxm.ble_gomoku.viewmodel.RematchState
import com.qxm.ble_gomoku.viewmodel.UiState

private const val N = 15

@Composable
fun GameScreen(vm: GameViewModel, onHost: () -> Unit, onScan: () -> Unit) {
    val state by vm.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("蓝牙五子棋", style = MaterialTheme.typography.headlineSmall)
        state.message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }

        when (state.phase) {
            Phase.IDLE -> LobbyPanel(state.nickname, vm::setNickname, onHost, onScan)
            Phase.HOSTING -> HostingPanel(vm::leave)
            Phase.SCANNING -> DevicePanel(state.devices, vm::connect, vm::leave)
            Phase.CONNECTING, Phase.WAITING_ACCEPT -> WaitingPanel(vm::leave)
            Phase.PLAYING, Phase.RECONNECTING, Phase.GAME_OVER -> GamePanel(state, vm)
        }
    }

    state.incomingInvite?.let { name ->
        InviteDialog(name, onAccept = vm::acceptInvite, onReject = vm::rejectInvite)
    }

    if (state.rematch == RematchState.INCOMING) {
        RematchDialog(onAccept = vm::acceptRematch, onDecline = vm::declineRematch)
    }
}

@Composable
private fun LobbyPanel(
    nickname: String,
    onNicknameChange: (String) -> Unit,
    onHost: () -> Unit,
    onScan: () -> Unit
) {
    OutlinedTextField(
        value = nickname,
        onValueChange = onNicknameChange,
        label = { Text("昵称（最多 12 字）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Button(onClick = onHost, modifier = Modifier.fillMaxWidth()) {
        Text("我来应战（让别人发现我）")
    }
    OutlinedButton(onClick = onScan, modifier = Modifier.fillMaxWidth()) {
        Text("搜索附近玩家")
    }
}

@Composable
private fun HostingPanel(onCancel: () -> Unit) {
    CircularProgressIndicator()
    OutlinedButton(onClick = onCancel) { Text("取消") }
}

@Composable
private fun WaitingPanel(onCancel: () -> Unit) {
    CircularProgressIndicator()
    OutlinedButton(onClick = onCancel) { Text("取消") }
}

@Composable
private fun DevicePanel(
    devices: List<DiscoveredDevice>,
    onConnect: (DiscoveredDevice) -> Unit,
    onCancel: () -> Unit
) {
    if (devices.isEmpty()) {
        Text("暂未发现玩家，请确认对方已点击「我来应战」")
    }
    devices.forEach { d ->
        OutlinedButton(onClick = { onConnect(d) }, modifier = Modifier.fillMaxWidth()) {
            Text("${d.name}    ${d.rssi} dBm")
        }
    }
    OutlinedButton(onClick = onCancel) { Text("返回") }
}

@Composable
private fun GamePanel(state: UiState, vm: GameViewModel) {
    val myTurn = state.phase == Phase.PLAYING && state.turn == state.myStone

    Text("你执${if (state.myStone == Stone.BLACK) "黑" else "白"}　${statusText(state)}")
    BoardView(board = state.board, enabled = myTurn, onCellClick = vm::onCellClick)

    when (state.phase) {
        Phase.PLAYING -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::resign) { Text("认输") }
            OutlinedButton(onClick = vm::leave) { Text("离开") }
        }
        Phase.RECONNECTING -> {
            CircularProgressIndicator()
            OutlinedButton(onClick = vm::leave) { Text("放弃重连并离开") }
        }
        else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.canRematch) {
                Button(
                    onClick = vm::requestRematch,
                    enabled = state.rematch == RematchState.NONE
                ) {
                    Text(if (state.rematch == RematchState.REQUESTED) "等待对方回应…" else "再来一局")
                }
            }
            OutlinedButton(onClick = vm::leave) { Text("返回大厅") }
        }
    }
}

private fun statusText(s: UiState): String = when {
    s.phase == Phase.RECONNECTING -> "连接中断，正在重连…"
    s.phase == Phase.GAME_OVER && s.winner == s.myStone -> "你赢了！"
    s.phase == Phase.GAME_OVER && s.winner != null -> "你输了"
    s.phase == Phase.GAME_OVER && s.isDraw -> "平局"
    s.phase == Phase.GAME_OVER -> "对局已结束"
    s.turn == s.myStone -> "轮到你落子"
    else -> "等待对方落子"
}

@Composable
private fun RematchDialog(onAccept: () -> Unit, onDecline: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("再来一局？") },
        text = { Text("对方想再来一局，黑白将互换。") },
        confirmButton = { TextButton(onClick = onAccept) { Text("来！") } },
        dismissButton = { TextButton(onClick = onDecline) { Text("不了") } }
    )
}

@Composable
private fun InviteDialog(name: String, onAccept: () -> Unit, onReject: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("对战邀请") },
        text = { Text("$name 邀请你下五子棋。接受后你执白，对方先手。") },
        confirmButton = { TextButton(onClick = onAccept) { Text("接受") } },
        dismissButton = { TextButton(onClick = onReject) { Text("拒绝") } }
    )
}

@Composable
private fun BoardView(
    board: List<List<Stone>>,
    enabled: Boolean,
    onCellClick: (Int, Int) -> Unit
) {
    var boardPx by remember { mutableStateOf(0f) }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .onSizeChanged { boardPx = it.width.toFloat() }
            .pointerInput(enabled) {
                detectTapGestures { offset ->
                    if (!enabled || boardPx == 0f) return@detectTapGestures
                    val cell = boardPx / N
                    val col = (offset.x / cell).toInt()
                    val row = (offset.y / cell).toInt()
                    if (row in 0 until N && col in 0 until N) onCellClick(row, col)
                }
            }
    ) {
        val cell = size.width / N
        drawRect(Color(0xFFE8B86D))

        for (i in 0 until N) {
            val p = cell * (i + 0.5f)
            drawLine(
                Color.Black,
                Offset(cell * 0.5f, p),
                Offset(size.width - cell * 0.5f, p),
                strokeWidth = 1.dp.toPx()
            )
            drawLine(
                Color.Black,
                Offset(p, cell * 0.5f),
                Offset(p, size.height - cell * 0.5f),
                strokeWidth = 1.dp.toPx()
            )
        }

        for (r in 0 until N) for (c in 0 until N) {
            val stone = board.getOrNull(r)?.getOrNull(c) ?: Stone.EMPTY
            if (stone == Stone.EMPTY) continue
            val center = Offset(cell * (c + 0.5f), cell * (r + 0.5f))
            val fill = if (stone == Stone.BLACK) Color.Black else Color.White
            drawCircle(fill, radius = cell * 0.42f, center = center)
            drawCircle(Color.Black, radius = cell * 0.42f, center = center, style = Stroke(1.dp.toPx()))
        }
    }
}
