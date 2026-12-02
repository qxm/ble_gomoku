package com.qxm.ble_gomoku.game

enum class Stone {
    EMPTY, BLACK, WHITE;

    val opponent: Stone
        get() = when (this) {
            BLACK -> WHITE
            WHITE -> BLACK
            EMPTY -> EMPTY
        }
}

/** 纯逻辑的五子棋规则，不依赖 Android，便于单元测试 */
class GomokuGame(val size: Int = 15) {

    private val grid = Array(size) { Array(size) { Stone.EMPTY } }
    private val history = ArrayList<Pair<Int, Int>>()

    var currentTurn: Stone = Stone.BLACK
        private set
    var winner: Stone? = null
        private set
    var isDraw: Boolean = false
        private set

    val isOver: Boolean get() = winner != null || isDraw

    /** 已落子数，断线重连时用来对齐双方进度 */
    val moveCount: Int get() = history.size

    /** 最后一手 (行, 列)，没有落子时为 null */
    val lastMove: Pair<Int, Int>? get() = history.lastOrNull()

    fun snapshot(): List<List<Stone>> = grid.map { it.toList() }

    fun place(row: Int, col: Int, stone: Stone): Boolean {
        if (isOver) return false
        if (stone == Stone.EMPTY || stone != currentTurn) return false
        if (row !in 0 until size || col !in 0 until size) return false
        if (grid[row][col] != Stone.EMPTY) return false

        grid[row][col] = stone
        history.add(row to col)
        if (checkWin(row, col, stone)) winner = stone
        else if (history.size == size * size) isDraw = true
        currentTurn = stone.opponent
        return true
    }

    private fun checkWin(r: Int, c: Int, s: Stone): Boolean {
        val directions = listOf(0 to 1, 1 to 0, 1 to 1, 1 to -1)
        for ((dr, dc) in directions) {
            var count = 1
            for (sign in listOf(1, -1)) {
                var i = 1
                while (true) {
                    val nr = r + dr * i * sign
                    val nc = c + dc * i * sign
                    if (nr !in 0 until size || nc !in 0 until size || grid[nr][nc] != s) break
                    count++
                    i++
                }
            }
            if (count >= 5) return true
        }
        return false
    }

    fun reset() {
        for (r in 0 until size) for (c in 0 until size) grid[r][c] = Stone.EMPTY
        history.clear()
        currentTurn = Stone.BLACK
        winner = null
        isDraw = false
    }
}
