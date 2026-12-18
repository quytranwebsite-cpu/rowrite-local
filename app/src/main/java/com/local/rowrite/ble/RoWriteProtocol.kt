package com.local.rowrite.ble

import java.util.UUID

/**
 * Verified BLE GATT UUIDs, command opcodes, and packet parsers for Royole RoWrite (RY0201).
 */
object RoWriteProtocol {
    val TRANSFER_SERVICE_UUID: UUID =
        UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    val WRITE_CMD_UUID: UUID =
        UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
    val REALTIME_DATA_NOTIFY_UUID: UUID =
        UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
    val EVENT_NOTIFY_UUID: UUID =
        UUID.fromString("6E400004-B5A3-F393-E0A9-E50E24DCCA9E")
    val SMALL_DATA_NOTIFY_UUID: UUID =
        UUID.fromString("6E400005-B5A3-F393-E0A9-E50E24DCCA9E")
    val BIG_DATA_NOTIFY_UUID: UUID =
        UUID.fromString("6E400006-B5A3-F393-E0A9-E50E24DCCA9E")
    val CCCD_UUID: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Command opcodes (com.royole.drawinglib.Constant.Command)
    const val CMD_SET_WORK_MODE: Byte = 0
    const val CMD_GET_WORK_MODE: Byte = 1
    const val CMD_GET_BATTERY_INFO: Byte = 2
    const val CMD_GET_STORAGE_INFO: Byte = 3
    const val CMD_GET_VERSION: Byte = 4
    const val CMD_GET_DEV_NAME: Byte = 5
    const val CMD_SLEEP: Byte = 9
    const val CMD_REQUEST_SECURITY_STATE: Byte = 16
    const val CMD_REQUEST_BIND_UID: Byte = 18
    const val CMD_REQUEST_VERIFY_UID: Byte = 21
    const val CMD_GET_PAGE: Byte = 49
    const val CMD_GET_PAGE_SIZE: Byte = 50
    const val CMD_CANCEL_NOTE_SYNC: Byte = 51
    const val CMD_NEW_PAGE: Byte = 52
    const val CMD_CLEAN_PAGE: Byte = 53
    const val CMD_DELETE_PAGE: Byte = 54
    const val CMD_DELETE_ALL_PAGE: Byte = 55
    const val CMD_GET_PAGE_LONG_PACKAGE: Byte = 57

    // Working modes
    const val MODE_REAL_TIME: Byte = 0
    const val MODE_FILES_SYNC: Byte = 1

    // Event codes (com.royole.drawinglib.Constant.Event)
    const val EVENT_LOW_POWER = 0
    const val EVENT_FULL_STORAGE = 1
    const val EVENT_LESS_STORAGE = 2
    const val EVENT_NEW_NOTE_COMPLETED = 3
    const val EVENT_CLEAN_PAGE = 4
    const val EVENT_CREATE_NEW_PAGE = 5
    const val EVENT_BUTTON_1_TAP = 6
    const val EVENT_BUTTON_2_TAP = 7
    const val EVENT_FORMAT_FLASH_FINISHED = 8
    const val EVENT_TIMEOUT_DISCONNECTED = 10
    const val EVENT_IMPORTANT_NOTE = 11

    data class PenPoint(
        val x: Int,
        val y: Int,
        val pressure: Int,
        val time: Long
    )

    data class PacketFrame(
        val command: Int,
        val totalPayloadLength: Int,
        val payload: ByteArray
    )

    fun buildCommand(cmd: Byte, payload: ByteArray = ByteArray(0)): ByteArray {
        val len = payload.size
        val out = ByteArray(5 + len)
        out[0] = cmd
        out[1] = ((len ushr 24) and 0xFF).toByte()
        out[2] = ((len ushr 16) and 0xFF).toByte()
        out[3] = ((len ushr 8) and 0xFF).toByte()
        out[4] = (len and 0xFF).toByte()
        if (len > 0) {
            System.arraycopy(payload, 0, out, 5, len)
        }
        return out
    }

    fun intToBigEndian4(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    fun parseUInt16BE(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or
            (data[offset + 1].toInt() and 0xFF)
    }

    fun parseUInt32BE(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }

    /**
     * Parses 10-byte pen coordinate records from REALTIME_DATA_NOTIFY (6E400003).
     * Each 10-byte record: [x: uint16 BE][y: uint16 BE][pressure: uint16 BE][time: uint32 BE].
     */
    fun parseRealtimePoints(data: ByteArray): List<PenPoint> {
        if (data.size < 10) return emptyList()
        val points = ArrayList<PenPoint>(data.size / 10)
        var offset = 0
        while (offset + 10 <= data.size) {
            val x = parseUInt16BE(data, offset)
            val y = parseUInt16BE(data, offset + 2)
            val pressure = parseUInt16BE(data, offset + 4)
            val time = parseUInt32BE(data, offset + 6)
            points.add(PenPoint(x = x, y = y, pressure = pressure, time = time))
            offset += 10
        }
        return points
    }

    /**
     * Offline page stroke data (verified from RY0201 log 2026-12-18):
     * records are 6 bytes [x u16 BE][y u16 BE][pressure u16 BE]; right after the first
     * pressed point of a stroke the firmware inserts a 4-byte timestamp (u32 BE).
     * The timestamp is detected heuristically (next 6 bytes must be a point close to the
     * current one), so stray layouts don't break decoding.
     */
    fun parseOfflinePage(data: ByteArray): List<PenPoint> {
        val points = ArrayList<PenPoint>(data.size / 6)
        var i = 0
        var prevPressure = 0
        var lastTime = 0L
        while (i + 6 <= data.size) {
            val x = parseUInt16BE(data, i)
            val y = parseUInt16BE(data, i + 2)
            val p = parseUInt16BE(data, i + 4)
            i += 6
            if (p > 0 && prevPressure == 0 && i + 10 <= data.size) {
                val nx = parseUInt16BE(data, i + 4)
                val ny = parseUInt16BE(data, i + 6)
                if (kotlin.math.abs(nx - x) < 300 && kotlin.math.abs(ny - y) < 300) {
                    lastTime = parseUInt32BE(data, i)
                    i += 4
                }
            }
            points.add(PenPoint(x = x, y = y, pressure = p, time = lastTime))
            prevPressure = p
        }
        return points
    }

    /**
     * Frame header on SMALL/BIG notify: [cmd 1B][frameLen u32 BE][payload].
     * frameLen is the TOTAL frame length including the 5-byte header (verified on RY0201).
     * Response payloads start with a status byte (0 = OK).
     */
    fun parseHeader(data: ByteArray): PacketFrame? {
        if (data.size < 5) return null
        val cmd = data[0].toInt() and 0xFF
        val frameLen = parseUInt32BE(data, 1).toInt()
        val payloadLen = (frameLen - 5).coerceAtLeast(0)
        val body = if (data.size > 5) data.copyOfRange(5, data.size) else ByteArray(0)
        return PacketFrame(command = cmd, totalPayloadLength = payloadLen, payload = body)
    }

    /** GET_VERSION payload: [status]['1']['0']['7'][hw][fwCode u16] -> "1.0.7" */
    fun parseFirmware(payload: ByteArray): String {
        if (payload.size < 4) return "?"
        return "${(payload[1].toInt() and 0xFF) - 48}.${(payload[2].toInt() and 0xFF) - 48}.${(payload[3].toInt() and 0xFF) - 48}"
    }

    fun eventName(eventCode: Int): String = when (eventCode) {
        EVENT_LOW_POWER -> "Pin yếu"
        EVENT_FULL_STORAGE -> "Bộ nhớ bảng đầy"
        EVENT_LESS_STORAGE -> "Bộ nhớ bảng sắp đầy"
        EVENT_NEW_NOTE_COMPLETED -> "Bảng đã lưu trang"
        EVENT_CLEAN_PAGE -> "Xóa trang trên bảng"
        EVENT_CREATE_NEW_PAGE -> "Tạo trang mới trên bảng"
        EVENT_BUTTON_1_TAP -> "Bấm nút 1 trên bảng"
        EVENT_BUTTON_2_TAP -> "Bấm nút 2 trên bảng"
        EVENT_FORMAT_FLASH_FINISHED -> "Format bộ nhớ hoàn tất"
        EVENT_TIMEOUT_DISCONNECTED -> "Ngắt kết nối do timeout"
        EVENT_IMPORTANT_NOTE -> "Đánh dấu trang quan trọng"
        else -> "Sự kiện #$eventCode"
    }

    fun ByteArray.toHexString(): String =
        joinToString(" ") { "%02X".format(it) }
}
