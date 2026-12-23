package com.local.rowrite.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.local.rowrite.ble.RoWriteProtocol.toHexString
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.UUID

data class ScannedBleDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val device: BluetoothDevice,
    val hasRoWriteService: Boolean
)

enum class BleConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    DISCOVERING_SERVICES,
    READY
}

sealed interface RoWriteDeviceEvent {
    data class PointsReceived(val points: List<RoWriteProtocol.PenPoint>) : RoWriteDeviceEvent
    data class HardwareButton(val eventCode: Int, val label: String) : RoWriteDeviceEvent
    data class BatteryUpdate(val percent: Int, val charging: Boolean) : RoWriteDeviceEvent
    data class StorageUpdate(val pageCount: Int, val usedBytes: Long, val totalBytes: Long) : RoWriteDeviceEvent
    data class WorkModeChanged(val mode: Int) : RoWriteDeviceEvent
    data class VersionInfo(val rawHex: String, val textHint: String) : RoWriteDeviceEvent
    data class OfflinePageDownloaded(val pageIndex: Int, val rawBytes: ByteArray) : RoWriteDeviceEvent
    data class SyncFinished(val total: Int, val failed: Int = 0) : RoWriteDeviceEvent
}

data class DeviceInfo(
    val name: String? = null,
    val address: String? = null,
    val firmware: String? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean = false,
    val pageCount: Int? = null,
    val usedBytes: Long = 0,
    val totalBytes: Long = 0,
    val workMode: Int = 0
)

data class SyncState(
    val active: Boolean = false,
    val current: Int = 0,
    val total: Int = 0
)

private sealed interface GattOp {
    data class EnableNotify(val characteristic: BluetoothGattCharacteristic) : GattOp
    data class WriteCmd(val characteristic: BluetoothGattCharacteristic, val payload: ByteArray) : GattOp
}

private class PacketAssembler {
    var command: Int = -1
    var expectedLength: Int = 0
    private val buffer = ByteArrayOutputStream()

    fun reset() {
        command = -1
        expectedLength = 0
        buffer.reset()
    }

    fun append(chunk: ByteArray): RoWriteProtocol.PacketFrame? {
        if (command == -1) {
            val header = RoWriteProtocol.parseHeader(chunk) ?: return null
            command = header.command
            expectedLength = header.totalPayloadLength.coerceAtLeast(0)
            buffer.reset()
            if (header.payload.isNotEmpty()) {
                buffer.write(header.payload)
            }
        } else {
            buffer.write(chunk)
        }

        return if (buffer.size() >= expectedLength) {
            val all = buffer.toByteArray()
            val trimmed = if (all.size > expectedLength) all.copyOf(expectedLength) else all
            val frame = RoWriteProtocol.PacketFrame(command, expectedLength, trimmed)
            reset()
            frame
        } else {
            null
        }
    }
}

@SuppressLint("MissingPermission")
class RoWriteBleManager private constructor(context: Context) {
    companion object {
        @Volatile
        private var instance: RoWriteBleManager? = null

        /** One manager per process, shared by the UI and the foreground service. */
        fun get(context: Context): RoWriteBleManager =
            instance ?: synchronized(this) {
                instance ?: RoWriteBleManager(context.applicationContext).also { instance = it }
            }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager.adapter

    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private val _scannedDevices = MutableStateFlow<List<ScannedBleDevice>>(emptyList())
    val scannedDevices: StateFlow<List<ScannedBleDevice>> = _scannedDevices.asStateFlow()

    private val _connectedDeviceName = MutableStateFlow<String?>(null)
    val connectedDeviceName: StateFlow<String?> = _connectedDeviceName.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _events = MutableSharedFlow<RoWriteDeviceEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<RoWriteDeviceEvent> = _events.asSharedFlow()

    private val _deviceInfo = MutableStateFlow(DeviceInfo())
    val deviceInfo: StateFlow<DeviceInfo> = _deviceInfo.asStateFlow()

    private val _syncState = MutableStateFlow(SyncState())
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    /** Dump every offline page as hex into the log (for protocol debugging). */
    var verboseLog = false

    /** Download all pages from the pad right after connecting (like the original app). */
    var autoSyncOnConnect = true

    private val prefs = appContext.getSharedPreferences("rowrite_ble", Context.MODE_PRIVATE)

    // Offline sync queue
    private val syncQueue = ArrayDeque<Int>()
    private var syncTotal = 0
    private var syncSeq = 0
    private var autoSyncPending = false
    private var syncFailed = 0

    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null

    private val opQueue = ArrayDeque<GattOp>()
    private var opInFlight = false

    private val smallDataAssembler = PacketAssembler()
    private val bigDataAssembler = PacketAssembler()
    private var pendingOfflinePageIndex = 0

    private val scanMap = linkedMapOf<String, ScannedBleDevice>()

    // Debug counters (helps tune protocol from the BLE Log screen)
    private var servicesDiscoveryStarted = false
    private var currentMtu = 23
    private var realtimePacketCount = 0
    private var smallPacketCount = 0
    private var bigPacketCount = 0

    init {
        val ver = try {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        } catch (e: Throwable) {
            "?"
        }
        log("QUYTM ROWRITE v$ver")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = dev.name ?: result.scanRecord?.deviceName ?: "Unknown BLE"
            val uuids = result.scanRecord?.serviceUuids.orEmpty()
            val hasService = uuids.any { it.uuid == RoWriteProtocol.TRANSFER_SERVICE_UUID }
            val entry = ScannedBleDevice(
                name = name,
                address = dev.address,
                rssi = result.rssi,
                device = dev,
                hasRoWriteService = hasService
            )
            scanMap[dev.address] = entry
            _scannedDevices.value = scanMap.values
                .sortedWith(
                    compareByDescending<ScannedBleDevice> { it.hasRoWriteService }
                        .thenByDescending { it.name.contains("RoWrite", ignoreCase = true) || it.name.contains("RY", ignoreCase = true) }
                        .thenByDescending { it.rssi }
                )
        }

        override fun onScanFailed(errorCode: Int) {
            log("BLE Scan lỗi code=$errorCode")
            _connectionState.value = BleConnectionState.DISCONNECTED
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post { handleConnectionStateChange(gatt, status, newState) }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            mainHandler.post {
                log("MTU = $mtu (status=$status)")
                if (status == BluetoothGatt.GATT_SUCCESS) currentMtu = mtu
                startServiceDiscovery(gatt)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post { handleServicesDiscovered(gatt, status) }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            mainHandler.post {
                opInFlight = false
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Lỗi bật notify ${descriptor.characteristic.uuid}: status=$status")
                } else {
                    log("Bật notify OK: ${shortUuid(descriptor.characteristic.uuid)}")
                }
                pumpQueue()
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            mainHandler.post {
                opInFlight = false
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Gửi lệnh thất bại: status=$status")
                }
                pumpQueue()
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            // Android < 13 path. Copy the value: the characteristic buffer is reused by the stack.
            @Suppress("DEPRECATION")
            val value = characteristic.value?.copyOf() ?: return
            val uuid = characteristic.uuid
            mainHandler.post { handleIncomingPacket(uuid, value) }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val uuid = characteristic.uuid
            mainHandler.post { handleIncomingPacket(uuid, value) }
        }
    }

    private fun handleConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
            log("Ngắt kết nối (status=$status, state=$newState)")
            cleanupGatt()
            return
        }
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                log("Đã kết nối GATT, xin MTU 247...")
                _connectionState.value = BleConnectionState.DISCOVERING_SERVICES
                servicesDiscoveryStarted = false
                realtimePacketCount = 0
                smallPacketCount = 0
                bigPacketCount = 0
                val mtuRequested = g.requestMtu(247)
                if (!mtuRequested) {
                    startServiceDiscovery(g)
                } else {
                    // Fallback if onMtuChanged never arrives
                    mainHandler.postDelayed({ startServiceDiscovery(g) }, 1_500L)
                }
            }
            BluetoothProfile.STATE_DISCONNECTED -> {
                log("Đã ngắt kết nối thiết bị")
                cleanupGatt()
            }
        }
    }

    private fun startServiceDiscovery(g: BluetoothGatt) {
        if (servicesDiscoveryStarted || gatt !== g) return
        servicesDiscoveryStarted = true
        log("Đang tìm service...")
        if (!g.discoverServices()) {
            log("discoverServices() trả về false")
        }
    }

    private fun handleServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("discoverServices lỗi status=$status")
            cleanupGatt()
            return
        }
        val service = gatt.getService(RoWriteProtocol.TRANSFER_SERVICE_UUID)
        if (service == null) {
            log("Không tìm thấy RoWrite Service (6E400001-...)")
            cleanupGatt()
            return
        }

        writeCharacteristic = service.getCharacteristic(RoWriteProtocol.WRITE_CMD_UUID)
        val notifyUuids = listOf(
            RoWriteProtocol.REALTIME_DATA_NOTIFY_UUID,
            RoWriteProtocol.EVENT_NOTIFY_UUID,
            RoWriteProtocol.SMALL_DATA_NOTIFY_UUID,
            RoWriteProtocol.BIG_DATA_NOTIFY_UUID
        )
        opQueue.clear()
        opInFlight = false
        notifyUuids.forEach { uuid ->
            service.getCharacteristic(uuid)?.let { ch ->
                opQueue.add(GattOp.EnableNotify(ch))
            }
        }
        log("Tìm thấy Service RoWrite! Bật ${opQueue.size} kênh Notify...")
        logServices(service)
        pumpQueue()
    }

    private fun logServices(service: BluetoothGattService) {
        service.characteristics.forEach { ch ->
            log("  char ${shortUuid(ch.uuid)} props=0x${Integer.toHexString(ch.properties)}")
        }
    }

    private fun shortUuid(uuid: UUID): String = uuid.toString().substring(0, 8).uppercase()

    private fun onAllNotificationsReady() {
        _connectionState.value = BleConnectionState.READY
        log("Sẵn sàng! Đang chuyển bảng sang chế độ Real-time...")
        // Query device info & switch straight to real-time drawing mode
        // Same order as the original app: version -> battery -> storage -> real-time mode.
        // With auto-sync on, the storage answer starts downloading the pad's pages.
        autoSyncPending = autoSyncOnConnect
        sendCommand(RoWriteProtocol.CMD_GET_VERSION)
        sendCommand(RoWriteProtocol.CMD_GET_BATTERY_INFO)
        sendCommand(RoWriteProtocol.CMD_GET_STORAGE_INFO)
        setRealTimeMode()
    }

    private fun handleIncomingPacket(uuid: UUID, data: ByteArray) {
        when (uuid) {
            RoWriteProtocol.REALTIME_DATA_NOTIFY_UUID -> {
                realtimePacketCount++
                if (realtimePacketCount <= 8 || data.size % 10 != 0) {
                    log("RX RT#$realtimePacketCount len=${data.size} [${data.toHexString()}]")
                }
                val points = RoWriteProtocol.parseRealtimePoints(data)
                if (points.isNotEmpty()) {
                    _events.tryEmit(RoWriteDeviceEvent.PointsReceived(points))
                }
            }
            RoWriteProtocol.EVENT_NOTIFY_UUID -> {
                // Frame: [eventCode][frameLen u32][data]
                val frame = RoWriteProtocol.parseHeader(data)
                val code = frame?.command ?: (data.firstOrNull()?.toInt()?.and(0xFF) ?: -1)
                val label = RoWriteProtocol.eventName(code)
                log("Event: $label [${data.toHexString()}]")
                _events.tryEmit(RoWriteDeviceEvent.HardwareButton(code, label))
                if (code == RoWriteProtocol.EVENT_NEW_NOTE_COMPLETED ||
                    code == RoWriteProtocol.EVENT_CREATE_NEW_PAGE
                ) {
                    // Page count on the pad changed
                    requestStorageInfo()
                }
            }
            RoWriteProtocol.SMALL_DATA_NOTIFY_UUID -> {
                smallPacketCount++
                log("RX SMALL#$smallPacketCount len=${data.size} [${data.toHexString()}]")
                val frame = smallDataAssembler.append(data)
                if (frame != null) {
                    handleControlResponse(frame)
                }
            }
            RoWriteProtocol.BIG_DATA_NOTIFY_UUID -> {
                bigPacketCount++
                if (bigPacketCount <= 3) {
                    log("RX BIG#$bigPacketCount len=${data.size} [${data.toHexString()}]")
                }
                val frame = bigDataAssembler.append(data)
                if (frame != null) {
                    handleBigFrame(frame)
                }
            }
        }
    }

    private fun handleBigFrame(frame: RoWriteProtocol.PacketFrame) {
        val p = frame.payload
        log("Nhận xong BigData cmd=${frame.command}, payload=${p.size} bytes (${bigPacketCount} gói)")
        bigPacketCount = 0
        if (frame.command != RoWriteProtocol.CMD_GET_PAGE.toInt() || p.size < 9) {
            dumpHex("BIG", p)
            return
        }
        val status = p[0].toInt() and 0xFF
        val pageIdx = RoWriteProtocol.parseUInt32BE(p, 1).toInt()
        val dataLen = RoWriteProtocol.parseUInt32BE(p, 5).toInt()
        log("Trang #$pageIdx status=$status dataLen=$dataLen")
        val strokeData = p.copyOfRange(9, minOf(p.size, 9 + dataLen.coerceAtLeast(0)))
        saveRawPage(pageIdx, p)
        if (verboseLog) dumpHex("PAGE#$pageIdx", strokeData)
        if (status == 0) {
            _events.tryEmit(RoWriteDeviceEvent.OfflinePageDownloaded(pageIdx, strokeData))
        } else {
            syncFailed++
        }
        continueSync()
    }

    /** Download every page stored on the pad, one after another. */
    fun syncAllPages() {
        val count = _deviceInfo.value.pageCount
        if (count == null) {
            autoSyncPending = true
            requestStorageInfo()
            return
        }
        if (count <= 0) {
            log("Bảng không có trang nào để đồng bộ")
            _events.tryEmit(RoWriteDeviceEvent.SyncFinished(0))
            return
        }
        syncQueue.clear()
        for (i in 0 until count) syncQueue.add(i)
        syncTotal = count
        syncFailed = 0
        log("Bắt đầu đồng bộ $count trang từ bảng...")
        setFilesSyncMode()
        requestNextSyncPage()
    }

    fun cancelSync() {
        if (!_syncState.value.active) return
        syncQueue.clear()
        syncFailed++
        sendCommand(RoWriteProtocol.CMD_CANCEL_NOTE_SYNC)
        finishSync()
    }

    private fun requestNextSyncPage() {
        val idx = syncQueue.poll()
        if (idx == null) {
            finishSync()
            return
        }
        _syncState.value = SyncState(active = true, current = idx + 1, total = syncTotal)
        pendingOfflinePageIndex = idx
        bigDataAssembler.reset()
        sendCommand(RoWriteProtocol.CMD_GET_PAGE, RoWriteProtocol.intToBigEndian4(idx))
        // Watchdog: skip the page if nothing arrives
        val mySeq = ++syncSeq
        mainHandler.postDelayed({
            if (_syncState.value.active && syncSeq == mySeq) {
                log("Hết thời gian chờ trang #$idx, bỏ qua")
                syncFailed++
                requestNextSyncPage()
            }
        }, 20_000L)
    }

    private fun continueSync() {
        if (_syncState.value.active) {
            requestNextSyncPage()
        } else {
            // Single manual page sync -> back to live drawing
            setRealTimeMode()
        }
    }

    private fun finishSync() {
        syncSeq++
        val total = syncTotal
        _syncState.value = SyncState()
        setRealTimeMode()
        log("Đồng bộ xong $total trang")
        _events.tryEmit(RoWriteDeviceEvent.SyncFinished(total, syncFailed))
    }

    private fun dumpHex(tag: String, bytes: ByteArray) {
        val lineSize = 60
        var off = 0
        while (off < bytes.size) {
            val end = minOf(bytes.size, off + lineSize)
            log("$tag @$off: ${bytes.copyOfRange(off, end).toHexString()}")
            off = end
        }
    }

    private fun saveRawPage(pageIdx: Int, payload: ByteArray) {
        try {
            val dir = java.io.File(appContext.filesDir, "raw_pages").apply { mkdirs() }
            java.io.File(dir, "page_$pageIdx.bin").writeBytes(payload)
        } catch (e: Throwable) {
            log("Không lưu được raw page: ${e.message}")
        }
    }

    private fun handleControlResponse(frame: RoWriteProtocol.PacketFrame) {
        val p = frame.payload
        val status = p.firstOrNull()?.toInt()?.and(0xFF) ?: -1
        log("Resp cmd=${frame.command} status=$status data=[${p.drop(1).toByteArray().toHexString()}]")
        if (status != 0) return
        when (frame.command) {
            RoWriteProtocol.CMD_SET_WORK_MODE.toInt(),
            RoWriteProtocol.CMD_GET_WORK_MODE.toInt() -> {
                val mode = p.getOrNull(1)?.toInt()?.and(0xFF) ?: 0
                _deviceInfo.update { it.copy(workMode = mode) }
                _events.tryEmit(RoWriteDeviceEvent.WorkModeChanged(mode))
            }
            RoWriteProtocol.CMD_GET_BATTERY_INFO.toInt() -> {
                // [status][percent][charging]
                val percent = p.getOrNull(1)?.toInt()?.and(0xFF) ?: -1
                val charging = (p.getOrNull(2)?.toInt()?.and(0xFF) ?: 0) == 1
                if (percent in 0..100) {
                    _deviceInfo.update { it.copy(batteryPercent = percent, charging = charging) }
                    _events.tryEmit(RoWriteDeviceEvent.BatteryUpdate(percent, charging))
                }
            }
            RoWriteProtocol.CMD_GET_STORAGE_INFO.toInt() -> {
                // [status][total u32][used u32][pages u32] (tentative, from RY0201 log)
                if (p.size >= 13) {
                    val total = RoWriteProtocol.parseUInt32BE(p, 1)
                    val used = RoWriteProtocol.parseUInt32BE(p, 5)
                    val pages = RoWriteProtocol.parseUInt32BE(p, 9).toInt()
                    log("Bộ nhớ: $pages trang, đã dùng $used / $total bytes")
                    _deviceInfo.update { it.copy(pageCount = pages, usedBytes = used, totalBytes = total) }
                    _events.tryEmit(RoWriteDeviceEvent.StorageUpdate(pages, used, total))
                    if (autoSyncPending) {
                        autoSyncPending = false
                        syncAllPages()
                    }
                }
            }
            RoWriteProtocol.CMD_GET_VERSION.toInt() -> {
                val body = p.drop(1)
                val fw = RoWriteProtocol.parseFirmware(p)
                _deviceInfo.update { it.copy(firmware = fw) }
                _events.tryEmit(RoWriteDeviceEvent.VersionInfo(body.toByteArray().toHexString(), fw))
            }
        }
    }

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun startScan(filterByRoWriteService: Boolean = false) {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            log("Bluetooth chưa bật hoặc thiết bị không hỗ trợ BLE")
            return
        }
        stopScan()
        scanMap.clear()
        _scannedDevices.value = emptyList()
        scanner = adapter.bluetoothLeScanner
        val filters = if (filterByRoWriteService) {
            listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(RoWriteProtocol.TRANSFER_SERVICE_UUID))
                    .build()
            )
        } else {
            emptyList()
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        _connectionState.value = BleConnectionState.SCANNING
        log("Đang quét thiết bị BLE...")
        scanner?.startScan(filters, settings, scanCallback)
        mainHandler.postDelayed({
            if (_connectionState.value == BleConnectionState.SCANNING) {
                stopScan()
            }
        }, 12_000L)
    }

    fun stopScan() {
        scanner?.stopScan(scanCallback)
        if (_connectionState.value == BleConnectionState.SCANNING) {
            _connectionState.value = BleConnectionState.DISCONNECTED
        }
    }

    fun connect(device: ScannedBleDevice) {
        connectDevice(device.device, device.name)
    }

    private fun connectDevice(device: BluetoothDevice, name: String) {
        stopScan()
        cleanupGatt()
        _connectionState.value = BleConnectionState.CONNECTING
        _connectedDeviceName.value = name
        _deviceInfo.value = DeviceInfo(name = name, address = device.address)
        prefs.edit().putString("last_addr", device.address).putString("last_name", name).apply()
        log("Đang kết nối tới $name (${device.address})...")
        gatt = device.connectGatt(
            appContext,
            false,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE
        )
    }

    fun lastDeviceName(): String? = prefs.getString("last_name", null)

    /** Reconnect to the last used pad without scanning. Returns false if none is remembered. */
    fun reconnectLast(): Boolean {
        val addr = prefs.getString("last_addr", null) ?: return false
        val adapter = bluetoothAdapter ?: return false
        if (!adapter.isEnabled) return false
        if (_connectionState.value != BleConnectionState.DISCONNECTED) return true
        return try {
            val dev = adapter.getRemoteDevice(addr)
            connectDevice(dev, prefs.getString("last_name", null) ?: addr)
            true
        } catch (e: Throwable) {
            log("Không kết nối lại được: ${e.message}")
            false
        }
    }

    fun forgetLastDevice() {
        prefs.edit().remove("last_addr").remove("last_name").apply()
    }

    fun deleteAllPagesOnDevice() {
        sendCommand(RoWriteProtocol.CMD_DELETE_ALL_PAGE)
        mainHandler.postDelayed({ requestStorageInfo() }, 1_500L)
    }

    fun disconnect() {
        log("Đang ngắt kết nối...")
        cleanupGatt()
    }

    fun setRealTimeMode() {
        sendCommand(RoWriteProtocol.CMD_SET_WORK_MODE, byteArrayOf(RoWriteProtocol.MODE_REAL_TIME))
    }

    fun setFilesSyncMode() {
        sendCommand(RoWriteProtocol.CMD_SET_WORK_MODE, byteArrayOf(RoWriteProtocol.MODE_FILES_SYNC))
    }

    fun requestNewPageOnDevice() {
        sendCommand(RoWriteProtocol.CMD_NEW_PAGE)
    }

    fun requestCleanPageOnDevice() {
        sendCommand(RoWriteProtocol.CMD_CLEAN_PAGE)
    }

    fun requestBattery() {
        sendCommand(RoWriteProtocol.CMD_GET_BATTERY_INFO)
    }

    fun requestStorageInfo() {
        sendCommand(RoWriteProtocol.CMD_GET_STORAGE_INFO)
    }

    fun requestSecurityState() {
        sendCommand(RoWriteProtocol.CMD_REQUEST_SECURITY_STATE)
    }

    fun syncOfflinePage(pageIndex: Int) {
        pendingOfflinePageIndex = pageIndex
        setFilesSyncMode()
        sendCommand(RoWriteProtocol.CMD_GET_PAGE, RoWriteProtocol.intToBigEndian4(pageIndex))
    }

    fun sendCommand(cmd: Byte, payload: ByteArray = ByteArray(0)) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { sendCommand(cmd, payload) }
            return
        }
        val ch = writeCharacteristic ?: run {
            log("Chưa sẵn sàng ghi lệnh (WRITE_CMD null)")
            return
        }
        val packet = RoWriteProtocol.buildCommand(cmd, payload)
        log("TX cmd=${cmd.toInt() and 0xFF} [${packet.toHexString()}]")
        // A single ATT write carries at most MTU-3 bytes (20 with the RY0201's MTU 23):
        // split longer commands into consecutive writes.
        val chunkSize = (currentMtu - 3).coerceAtLeast(20)
        var off = 0
        while (off < packet.size) {
            val end = minOf(packet.size, off + chunkSize)
            opQueue.add(GattOp.WriteCmd(ch, packet.copyOfRange(off, end)))
            off = end
        }
        if (packet.size > chunkSize) log("  (chia thành ${(packet.size + chunkSize - 1) / chunkSize} gói ${chunkSize}B)")
        pumpQueue()
    }

    @Suppress("DEPRECATION")
    private fun pumpQueue() {
        val currentGatt = gatt ?: return
        if (opInFlight) return
        val next = opQueue.poll()
        if (next == null) {
            // All notify subscriptions done (or skipped) -> device is ready
            if (_connectionState.value == BleConnectionState.DISCOVERING_SERVICES && writeCharacteristic != null) {
                onAllNotificationsReady()
            }
            return
        }
        opInFlight = true
        when (next) {
            is GattOp.EnableNotify -> {
                val ch = next.characteristic
                currentGatt.setCharacteristicNotification(ch, true)
                val desc = ch.getDescriptor(RoWriteProtocol.CCCD_UUID)
                if (desc == null) {
                    opInFlight = false
                    pumpQueue()
                    return
                }
                val enableVal = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                }
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    currentGatt.writeDescriptor(desc, enableVal) == BluetoothStatusCodes.SUCCESS
                } else {
                    desc.value = enableVal
                    currentGatt.writeDescriptor(desc)
                }
                if (!ok) {
                    opInFlight = false
                    pumpQueue()
                }
            }
            is GattOp.WriteCmd -> {
                val ch = next.characteristic
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    currentGatt.writeCharacteristic(
                        ch,
                        next.payload,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ) == BluetoothStatusCodes.SUCCESS
                } else {
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ch.value = next.payload
                    currentGatt.writeCharacteristic(ch)
                }
                if (!ok) {
                    opInFlight = false
                    log("writeCharacteristic trả về false")
                    pumpQueue()
                }
            }
        }
    }

    private fun cleanupGatt() {
        opQueue.clear()
        opInFlight = false
        servicesDiscoveryStarted = false
        currentMtu = 23
        writeCharacteristic = null
        smallDataAssembler.reset()
        bigDataAssembler.reset()
        gatt?.let {
            try {
                it.disconnect()
                it.close()
            } catch (e: Throwable) {
            }
        }
        gatt = null
        syncQueue.clear()
        syncSeq++
        autoSyncPending = false
        _syncState.value = SyncState()
        _connectedDeviceName.value = null
        _deviceInfo.update { DeviceInfo(name = it.name, address = it.address) }
        _connectionState.value = BleConnectionState.DISCONNECTED
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    private fun log(msg: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        _logs.update { (it + "$stamp $msg").takeLast(400) }
    }
}
