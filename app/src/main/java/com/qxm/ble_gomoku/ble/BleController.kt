package com.qxm.ble_gomoku.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * 蓝牙对战控制器。
 *  - HOST：GATT Server + 广播，被邀请方执白
 *  - GUEST：扫描 + GATT Client，邀请方执黑先手
 *
 * 可靠传输（stop-and-wait）：每个业务帧带序号，收到必回 ACK，超时重传，接收方按序号去重。
 *
 * 断线重连：
 *  - 对局开始（ACCEPT）后建立「会话」，邀请方生成的会话 ID 双方都记住
 *  - 对局中链路中断（含本机或对方关闭蓝牙）不结束对局，进入重连，最长 RECONNECT_TIMEOUT_MS
 *  - HOST 重新广播，并在 scan response 里携带会话 ID；GUEST 扫描并只连接会话 ID 相同的设备
 *  - 链路恢复后由上层交换 RESUME（步数 + 最后一手）对齐棋局
 *  - 会话在对局结束时由 [endSession] 清除，之后断开不再重连
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleController(context: Context) {

    companion object {
        private const val ACK_TIMEOUT_MS = 1500L
        private const val MAX_RETRIES = 3
        private const val RECONNECT_TIMEOUT_MS = 60_000L
        private const val RECONNECT_RETRY_MS = 1000L
        private const val BT_ON_SETTLE_MS = 1500L
        private const val CONNECT_WATCHDOG_MS = 10_000L
    }

    enum class Role { HOST, GUEST }

    data class DiscoveredDevice(val device: BluetoothDevice, val name: String, val rssi: Int) {
        val address: String get() = device.address
    }

    sealed class Event {
        data class DeviceFound(val device: DiscoveredDevice) : Event()
        data class Connected(val role: Role) : Event()
        data class InviteReceived(val nickname: String) : Event()
        object InviteAccepted : Event()
        object InviteRejected : Event()
        data class MoveReceived(val row: Int, val col: Int) : Event()
        object ResignReceived : Event()
        data class Disconnected(val reason: String) : Event()
        data class Error(val message: String) : Event()

        /** 对局中链路中断，正在重连 */
        object Reconnecting : Event()
        /** 链路已恢复（GUEST：订阅完成；HOST：收到合法的 RESUME），等待交换棋局进度 */
        data class Reconnected(val role: Role) : Event()
        /** 收到对方的棋局进度。respond=true 表示本机（HOST）需要回一个 RESUME */
        data class ResumeReceived(val moveCount: Int, val lastRow: Int, val lastCol: Int, val respond: Boolean) : Event()
        /** 没有对局时蓝牙被关闭 */
        object BluetoothOff : Event()

        /** 对方在终局后请求再来一局 */
        object RematchRequested : Event()
        object RematchAccepted : Event()
        object RematchDeclined : Event()
    }

    private class Frame(val bytes: ByteArray, val dataSeq: Int?)
    private class InFlight(val seq: Int, val bytes: ByteArray, var retries: Int = 0)
    private class Session(val id: Int, val role: Role)

    private val appContext = context.applicationContext
    private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = btManager.adapter

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 64)
    val events: SharedFlow<Event> = _events.asSharedFlow()
    private fun emit(event: Event) {
        _events.tryEmit(event)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val seen = ConcurrentHashMap<String, String>()

    // ---- 连接、角色、会话 ----
    @Volatile private var role: Role? = null
    @Volatile private var session: Session? = null
    @Volatile private var reconnecting = false
    @Volatile private var linkReady = false
    @Volatile private var server: BluetoothGattServer? = null
    @Volatile private var peer: BluetoothDevice? = null
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var gameChar: BluetoothGattCharacteristic? = null
    private var hostNickname = ""
    private var myNickname = ""
    private var pendingSessionId = 0
    private var reconnectTimeout: Runnable? = null
    private var resumeTask: Runnable? = null
    private var connectWatchdog: Runnable? = null

    // ---- 可靠传输状态：由 lock 保护 ----
    private val lock = Any()
    private val outbox = ArrayDeque<Message>()
    private val txQueue = ArrayDeque<Frame>()
    private var inFlight: InFlight? = null
    private var currentTx: Frame? = null
    private var busy = false
    private var nextSeq = 0
    private var lastRecvSeq: Int? = null
    private var closeAfterFlush = false
    private var pendingTimeout: Runnable? = null

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF -> onBluetoothOff()
                BluetoothAdapter.STATE_ON -> onBluetoothOn()
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            appContext, btStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    // ---------------- 公共 API ----------------

    fun startHosting(nickname: String) {
        if (!checkBluetooth()) return
        if (adapter?.bluetoothLeAdvertiser == null) return emit(Event.Error("本机不支持 BLE 广播"))
        close()
        role = Role.HOST
        hostNickname = nickname
        openServer()   // 服务添加成功后在 onServiceAdded 中开始广播
    }

    fun startScan() {
        if (!checkBluetooth()) return
        val scanner = adapter?.bluetoothLeScanner ?: return emit(Event.Error("蓝牙扫描不可用"))
        close()
        beginScan(scanner)
    }

    fun connect(target: DiscoveredDevice, nickname: String) {
        close()
        role = Role.GUEST
        myNickname = nickname
        pendingSessionId = Random.nextInt(1, Int.MAX_VALUE)
        connectTo(target.device)
    }

    /** HOST 端回应邀请。接受时建立会话；拒绝时等 REJECT 被 ACK 后再断开 */
    fun respondInvite(accept: Boolean) {
        if (accept) session = Session(pendingSessionId, Role.HOST)
        synchronized(lock) { closeAfterFlush = !accept }
        enqueue(if (accept) Message.Accept else Message.Reject)
    }

    fun sendMove(row: Int, col: Int) = enqueue(Message.Move(row, col))

    fun sendResign() = enqueue(Message.Resign)

    /** 当前是否仍与对手保持连接（终局后判断能否再来一局） */
    val isLinked: Boolean
        get() = when (role) {
            Role.GUEST -> gatt != null && linkReady
            Role.HOST -> peer != null
            null -> false
        }

    fun sendRematchRequest() = enqueue(Message.RematchRequest)

    fun respondRematch(accept: Boolean) =
        enqueue(if (accept) Message.RematchAccept else Message.RematchDecline)

    /** 新一局开始时调用：在现有链路上重新建立会话，使新一局同样支持断线重连 */
    fun startNewRound() = runMain {
        val r = role ?: return@runMain
        if (!isLinked) return@runMain
        session = Session(pendingSessionId, r)
    }

    /** 重连后向对方通报本机棋局进度 */
    fun sendResume(moveCount: Int, lastRow: Int, lastCol: Int) {
        val s = session ?: return
        enqueue(Message.Resume(s.id, moveCount, lastRow, lastCol))
    }

    /** 对局结束（胜负、平局、认输）后调用：之后断线不再重连 */
    fun endSession() = runMain {
        session = null
        reconnecting = false
        cancelReconnectTimers()
    }

    fun close() {
        cancelReconnectTimers()
        session = null
        reconnecting = false
        pendingSessionId = 0
        stopScan()
        stopAdvertising()
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        peer?.let { server?.cancelConnection(it) }
        server?.close()
        server = null
        peer = null
        gameChar = null
        role = null
        seen.clear()
        resetLinkState()
    }

    fun release() {
        close()
        runCatching { appContext.unregisterReceiver(btStateReceiver) }
    }

    // ---------------- 工具方法 ----------------

    private fun runMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }

    private fun checkBluetooth(): Boolean {
        if (adapter?.isEnabled != true) {
            emit(Event.Error("请先打开蓝牙"))
            return false
        }
        return true
    }

    private fun beginScan(scanner: BluetoothLeScanner) {
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    private fun stopScan() {
        adapter?.bluetoothLeScanner?.stopScan(scanCallback)
    }

    private fun stopAdvertising() {
        adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
    }

    private fun disconnectLink() {
        gatt?.disconnect()
        peer?.let { server?.cancelConnection(it) }
    }

    /** 释放蓝牙资源但保留角色与会话（蓝牙被关闭时使用） */
    private fun teardownTransport() {
        runCatching {
            stopScan()
            stopAdvertising()
            gatt?.let {
                it.disconnect()
                it.close()
            }
            server?.close()
        }
        gatt = null
        server = null
        peer = null
        gameChar = null
    }

    /** 清空一条链路上的可靠传输状态（连接建立 / 断开时调用） */
    private fun resetLinkState() {
        linkReady = false
        cancelConnectWatchdog()
        synchronized(lock) {
            outbox.clear()
            txQueue.clear()
            inFlight = null
            currentTx = null
            busy = false
            nextSeq = 0
            lastRecvSeq = null
            closeAfterFlush = false
            pendingTimeout?.let { handler.removeCallbacks(it) }
            pendingTimeout = null
        }
    }

    // ---------------- 链路丢失与重连（均在主线程执行） ----------------

    private fun onLinkLost(reason: String) {
        resetLinkState()
        if (session != null) {
            beginReconnect()
        } else {
            emit(Event.Disconnected(reason))
            // 房主断开后继续可见，方便下一位玩家邀请
            if (role == Role.HOST) startAdvertising()
        }
    }

    private fun beginReconnect() {
        if (!reconnecting) {
            reconnecting = true
            emit(Event.Reconnecting)
            val r = Runnable { onReconnectTimeout() }
            reconnectTimeout = r
            handler.postDelayed(r, RECONNECT_TIMEOUT_MS)
        }
        scheduleResume(RECONNECT_RETRY_MS)
    }

    private fun onReconnectTimeout() {
        reconnectTimeout = null
        if (!reconnecting) return
        close()
        emit(Event.Disconnected("重连超时"))
    }

    private fun scheduleResume(delayMs: Long) {
        resumeTask?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            resumeTask = null
            resumeTransport()
        }
        resumeTask = r
        handler.postDelayed(r, delayMs)
    }

    /** 重连的一次尝试：HOST 重新广播，GUEST 重新扫描 */
    private fun resumeTransport() {
        val s = session ?: return
        if (!reconnecting) return
        if (adapter?.isEnabled != true) return   // 蓝牙重新打开后由广播接收器再触发

        when (s.role) {
            Role.HOST -> {
                if (server == null) {
                    openServer()   // 服务添加成功后自动开始广播
                } else {
                    if (adapter.bluetoothLeAdvertiser == null) scheduleResume(RECONNECT_RETRY_MS)
                    else startAdvertising()
                }
            }
            Role.GUEST -> {
                if (gatt != null) return   // 已有连接尝试在进行
                val scanner = adapter.bluetoothLeScanner
                if (scanner == null) {
                    scheduleResume(RECONNECT_RETRY_MS)
                    return
                }
                scanner.stopScan(scanCallback)
                beginScan(scanner)
            }
        }
    }

    private fun markReconnected() {
        if (!reconnecting) return
        val s = session ?: return
        reconnecting = false
        cancelReconnectTimers()
        emit(Event.Reconnected(s.role))
    }

    private fun cancelReconnectTimers() {
        reconnectTimeout?.let { handler.removeCallbacks(it) }
        reconnectTimeout = null
        resumeTask?.let { handler.removeCallbacks(it) }
        resumeTask = null
    }

    private fun onBluetoothOff() = runMain {
        if (session != null) {
            teardownTransport()
            onLinkLost("蓝牙已关闭")
        } else {
            close()
            emit(Event.BluetoothOff)
        }
    }

    private fun onBluetoothOn() = runMain {
        if (session != null && reconnecting) scheduleResume(BT_ON_SETTLE_MS)
    }

    // ---------------- GUEST 连接 ----------------

    private fun connectTo(device: BluetoothDevice) {
        val g = device.connectGatt(appContext, false, gattClientCallback, BluetoothDevice.TRANSPORT_LE)
        if (g == null) {
            onLinkLost("无法发起连接")
            return
        }
        gatt = g
        armConnectWatchdog(g)
    }

    /** 连接 10 秒内没完成订阅就放弃，避免对着过期的广播无限等待 */
    private fun armConnectWatchdog(g: BluetoothGatt) {
        cancelConnectWatchdog()
        val r = Runnable {
            connectWatchdog = null
            if (gatt === g && !linkReady) {
                g.disconnect()
                g.close()
                gatt = null
                onLinkLost("连接超时")
            }
        }
        connectWatchdog = r
        handler.postDelayed(r, CONNECT_WATCHDOG_MS)
    }

    private fun cancelConnectWatchdog() {
        connectWatchdog?.let { handler.removeCallbacks(it) }
        connectWatchdog = null
    }

    // ---------------- HOST：GATT Server + 广播 ----------------

    private fun openServer() {
        val s = btManager.openGattServer(appContext, serverCallback)
            ?: return emit(Event.Error("无法开启 GATT 服务"))
        server = s

        val characteristic = BluetoothGattCharacteristic(
            BleConstants.GAME_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        characteristic.addDescriptor(
            BluetoothGattDescriptor(
                BleConstants.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        gameChar = characteristic

        val service = BluetoothGattService(BleConstants.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(characteristic)
        s.addService(service)
    }

    private fun startAdvertising() {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: return
        advertiser.stopAdvertising(advertiseCallback)
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID))
            .build()
        // scan response 厂商数据：[会话ID 4B（0 表示空闲可邀请）][昵称]
        val payload = (session?.id ?: 0).toBytes4() + nameBytes(hostNickname)
        val scanResponse = AdvertiseData.Builder()
            .addManufacturerData(BleConstants.MANUFACTURER_ID, payload)
            .build()
        advertiser.startAdvertising(settings, data, scanResponse, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            emit(Event.Error("广播失败，错误码：$errorCode"))
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising()
            else emit(Event.Error("GATT 服务添加失败"))
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // 只支持一对一，已有对手时拒绝新连接
                    if (peer != null) {
                        server?.cancelConnection(device)
                        return
                    }
                    resetLinkState()
                    peer = device
                    stopAdvertising()
                    // 重连时不上报 Connected，等收到合法的 RESUME 再确认
                    if (session == null) emit(Event.Connected(Role.HOST))
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (device.address != peer?.address) return
                    runMain {
                        if (peer?.address == device.address) {
                            peer = null
                            onLinkLost("对方已断开")
                        }
                    }
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (characteristic.uuid == BleConstants.GAME_CHAR_UUID) handleIncoming(value)
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            onSendFinished()
        }
    }

    // ---------------- GUEST：扫描 + GATT Client ----------------

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val raw = result.scanRecord?.getManufacturerSpecificData(BleConstants.MANUFACTURER_ID)
            val sid = if (raw != null && raw.size >= 4) raw.int32At(0) else 0

            val s = session
            if (s != null) {
                // 重连模式：只找原来的对局，认会话 ID
                if (s.role == Role.GUEST && sid == s.id) {
                    runMain {
                        if (reconnecting && gatt == null && session === s) {
                            stopScan()
                            connectTo(result.device)
                        }
                    }
                }
                return
            }

            // 普通扫描：正在对局中的房主（会话 ID 非 0）不出现在列表里
            if (raw != null && sid != 0) return

            val addr = result.device.address
            val named = raw?.takeIf { it.size > 4 }
                ?.let { String(it, 4, it.size - 4, Charsets.UTF_8) }
                ?.takeIf { it.isNotBlank() }
            val name = named ?: seen[addr] ?: "玩家 ${addr.takeLast(5)}"
            if (seen[addr] == name) return
            seen[addr] = name
            emit(Event.DeviceFound(DiscoveredDevice(result.device, name, result.rssi)))
        }

        override fun onScanFailed(errorCode: Int) {
            emit(Event.Error("扫描失败，错误码：$errorCode"))
        }
    }

    private val gattClientCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when {
                newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS ->
                    g.discoverServices()

                newState == BluetoothProfile.STATE_DISCONNECTED -> {
                    g.close()
                    runMain {
                        if (gatt !== g) return@runMain   // 已被主动清理的旧连接，忽略
                        gatt = null
                        onLinkLost("连接已断开")
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val characteristic = g.getService(BleConstants.SERVICE_UUID)
                ?.getCharacteristic(BleConstants.GAME_CHAR_UUID)
            if (status != BluetoothGatt.GATT_SUCCESS || characteristic == null) {
                emit(Event.Error("对方不是五子棋玩家或服务异常"))
                g.disconnect()
                return
            }
            gameChar = characteristic
            g.setCharacteristicNotification(characteristic, true)

            val cccd = characteristic.getDescriptor(BleConstants.CCCD_UUID)
            if (cccd == null) {
                emit(Event.Error("缺少通知描述符"))
                g.disconnect()
                return
            }
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(cccd)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                emit(Event.Error("订阅通知失败"))
                g.disconnect()
                return
            }
            runMain {
                linkReady = true
                cancelConnectWatchdog()
                if (session != null && reconnecting) {
                    // 重连：链路恢复，由上层发 RESUME 对齐棋局
                    markReconnected()
                } else {
                    // 订阅完成后才发邀请，保证对方的 Notify 一定能收到
                    emit(Event.Connected(Role.GUEST))
                    enqueue(Message.Invite(pendingSessionId, myNickname))
                }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            onSendFinished()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleIncoming(characteristic.value ?: return)
        }
    }

    // ---------------- 接收 ----------------

    private fun handleIncoming(bytes: ByteArray) {
        val packet = Packet.decode(bytes) ?: return emit(Event.Error("收到无法识别的消息"))

        if (packet.message is Message.Ack) {
            onAckReceived(packet.seq)
            return
        }

        // HOST 重连等待期间，只接受 RESUME，其他连接一律断开
        if (reconnecting && packet.message !is Message.Resume) {
            disconnectLink()
            return
        }

        // 无论是否重复，都要回 ACK，否则对方会一直重传
        enqueueAck(packet.seq)

        val duplicate = synchronized(lock) {
            if (packet.seq == lastRecvSeq) true
            else {
                lastRecvSeq = packet.seq
                false
            }
        }
        if (!duplicate) dispatch(packet.message)
    }

    private fun dispatch(message: Message) {
        when (message) {
            is Message.Invite -> {
                pendingSessionId = message.sessionId
                emit(Event.InviteReceived(message.nickname))
            }
            Message.Accept -> {
                session = Session(pendingSessionId, Role.GUEST)
                emit(Event.InviteAccepted)
            }
            Message.Reject -> emit(Event.InviteRejected)
            is Message.Move -> emit(Event.MoveReceived(message.row, message.col))
            Message.Resign -> emit(Event.ResignReceived)
            is Message.Resume -> runMain {
                val s = session
                if (s == null || message.sessionId != s.id) {
                    disconnectLink()   // 不是原来的对局
                    return@runMain
                }
                markReconnected()   // HOST 在此确认链路恢复；GUEST 已确认过，不会重复
                emit(Event.ResumeReceived(message.moveCount, message.lastRow, message.lastCol, respond = s.role == Role.HOST))
            }
            Message.RematchRequest -> emit(Event.RematchRequested)
            Message.RematchAccept -> emit(Event.RematchAccepted)
            Message.RematchDecline -> emit(Event.RematchDeclined)
            Message.Ack -> Unit
        }
    }

    // ---------------- 发送与可靠传输 ----------------

    private fun enqueue(message: Message) {
        synchronized(lock) { outbox.addLast(message) }
        pump()
    }

    private fun enqueueAck(seq: Int) {
        synchronized(lock) { txQueue.addFirst(Frame(Message.Ack.encode(seq), null)) }
        pump()
    }

    /** 若没有写操作在进行，取出下一帧并物理发送 */
    private fun pump() {
        val frame = synchronized(lock) {
            if (busy) return
            val next = txQueue.removeFirstOrNull() ?: startNewFlight()
            if (next != null) {
                busy = true
                currentTx = next
            }
            next
        } ?: return

        val ok = when (role) {
            Role.GUEST -> writeToHost(frame.bytes)
            Role.HOST -> notifyGuest(frame.bytes)
            null -> false
        }
        if (!ok) onSendFinished()
    }

    /** 调用方需持有 lock */
    private fun startNewFlight(): Frame? {
        if (inFlight != null || outbox.isEmpty()) return null
        val message = outbox.removeFirst()
        val seq = nextSeq
        nextSeq = (nextSeq + 1) and 0xFF
        val flight = InFlight(seq, message.encode(seq))
        inFlight = flight
        return Frame(flight.bytes, seq)
    }

    private fun onSendFinished() {
        synchronized(lock) {
            val sent = currentTx
            currentTx = null
            busy = false
            sent?.dataSeq?.let { scheduleTimeoutLocked(it) }
        }
        pump()
    }

    /** 调用方需持有 lock */
    private fun scheduleTimeoutLocked(seq: Int) {
        pendingTimeout?.let { handler.removeCallbacks(it) }
        val r = Runnable { onAckTimeout(seq) }
        pendingTimeout = r
        handler.postDelayed(r, ACK_TIMEOUT_MS)
    }

    private fun onAckReceived(seq: Int) {
        val finished = synchronized(lock) {
            val flight = inFlight
            if (flight == null || flight.seq != seq) return
            inFlight = null
            pendingTimeout?.let { handler.removeCallbacks(it) }
            pendingTimeout = null
            txQueue.removeAll { it.dataSeq == seq }
            closeAfterFlush && outbox.isEmpty()
        }
        if (finished) {
            disconnectLink()
            return
        }
        pump()
    }

    private fun onAckTimeout(seq: Int) {
        val giveUp = synchronized(lock) {
            val flight = inFlight
            if (flight == null || flight.seq != seq) return
            pendingTimeout = null
            if (flight.retries >= MAX_RETRIES) {
                inFlight = null
                outbox.clear()
                txQueue.removeAll { it.dataSeq != null }
                true
            } else {
                flight.retries++
                txQueue.addFirst(Frame(flight.bytes, flight.seq))
                false
            }
        }
        if (giveUp) {
            emit(Event.Error("对方长时间无响应，连接已断开"))
            disconnectLink()   // 对局中会随后进入重连，由 RESUME 补齐丢失的落子
        } else {
            pump()
        }
    }

    private fun writeToHost(data: ByteArray): Boolean {
        val g = gatt ?: return false
        val c = gameChar ?: return false
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        c.value = data
        return g.writeCharacteristic(c)
    }

    private fun notifyGuest(data: ByteArray): Boolean {
        val s = server ?: return false
        val d = peer ?: return false
        val c = gameChar ?: return false
        c.value = data
        return s.notifyCharacteristicChanged(d, c, false)
    }
}
