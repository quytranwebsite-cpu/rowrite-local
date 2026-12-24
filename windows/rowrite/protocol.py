"""BLE protocol of the Royole RoWrite (RY0201).

Port of RoWriteProtocol.kt from the Android app (verified on a real RY0201):
- command frame:  [cmd 1B][payload length u32 BE][payload]
- response/event: [cmd 1B][frame length u32 BE, header included][payload], payload[0] = status
"""
from __future__ import annotations

import struct
from dataclasses import dataclass

SERVICE_UUID = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
WRITE_UUID = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
REALTIME_UUID = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
EVENT_UUID = "6e400004-b5a3-f393-e0a9-e50e24dcca9e"
SMALL_UUID = "6e400005-b5a3-f393-e0a9-e50e24dcca9e"
BIG_UUID = "6e400006-b5a3-f393-e0a9-e50e24dcca9e"
NOTIFY_UUIDS = (REALTIME_UUID, EVENT_UUID, SMALL_UUID, BIG_UUID)

CMD_SET_WORK_MODE = 0
CMD_GET_WORK_MODE = 1
CMD_GET_BATTERY_INFO = 2
CMD_GET_STORAGE_INFO = 3
CMD_GET_VERSION = 4
CMD_GET_PAGE = 49
CMD_CANCEL_NOTE_SYNC = 51
CMD_NEW_PAGE = 52
CMD_CLEAN_PAGE = 53
CMD_DELETE_ALL_PAGE = 55

MODE_REAL_TIME = 0
MODE_FILES_SYNC = 1

EVENT_LOW_POWER = 0
EVENT_FULL_STORAGE = 1
EVENT_LESS_STORAGE = 2
EVENT_NEW_NOTE_COMPLETED = 3
EVENT_CLEAN_PAGE = 4
EVENT_CREATE_NEW_PAGE = 5
EVENT_BUTTON_1_TAP = 6
EVENT_BUTTON_2_TAP = 7
EVENT_FORMAT_FLASH_FINISHED = 8
EVENT_TIMEOUT_DISCONNECTED = 10
EVENT_IMPORTANT_NOTE = 11

EVENT_NAMES = {
    EVENT_LOW_POWER: "Pin yếu",
    EVENT_FULL_STORAGE: "Bộ nhớ bảng đầy",
    EVENT_LESS_STORAGE: "Bộ nhớ bảng sắp đầy",
    EVENT_NEW_NOTE_COMPLETED: "Bảng đã lưu trang",
    EVENT_CLEAN_PAGE: "Xóa trang trên bảng",
    EVENT_CREATE_NEW_PAGE: "Tạo trang mới trên bảng",
    EVENT_BUTTON_1_TAP: "Nút 1 (đồng bộ)",
    EVENT_BUTTON_2_TAP: "Nút 2 (trang mới)",
    EVENT_FORMAT_FLASH_FINISHED: "Format bộ nhớ hoàn tất",
    EVENT_TIMEOUT_DISCONNECTED: "Ngắt kết nối do timeout",
    EVENT_IMPORTANT_NOTE: "Đánh dấu trang quan trọng",
}

# One ATT write carries at most MTU-3 bytes; the RY0201 keeps MTU 23
WRITE_CHUNK = 20


@dataclass
class PenPoint:
    x: int
    y: int
    pressure: int
    time: int


@dataclass
class Frame:
    command: int
    payload_length: int
    payload: bytes


def event_name(code: int) -> str:
    return EVENT_NAMES.get(code, f"Sự kiện #{code}")


def build_command(cmd: int, payload: bytes = b"") -> bytes:
    payload = bytes(payload)
    return bytes([cmd & 0xFF]) + struct.pack(">I", len(payload)) + payload


def chunks(packet: bytes, size: int = WRITE_CHUNK):
    for i in range(0, len(packet), size):
        yield packet[i:i + size]


def u16(d: bytes, o: int) -> int:
    return (d[o] << 8) | d[o + 1]


def u32(d: bytes, o: int) -> int:
    return struct.unpack_from(">I", d, o)[0]


def parse_realtime_points(data: bytes) -> list[PenPoint]:
    """10-byte records: [x u16][y u16][pressure u16][time u32], all big endian."""
    out = []
    for o in range(0, len(data) - 9, 10):
        out.append(PenPoint(u16(data, o), u16(data, o + 2), u16(data, o + 4), u32(data, o + 6)))
    return out


def parse_offline_page(data: bytes) -> list[PenPoint]:
    """6-byte records [x][y][pressure]; a 4-byte timestamp follows the first pressed point
    of a stroke. The timestamp is detected heuristically: the next 6 bytes must be a point
    close to the current one."""
    out = []
    i = 0
    prev_p = 0
    last_time = 0
    n = len(data)
    while i + 6 <= n:
        x = u16(data, i)
        y = u16(data, i + 2)
        p = u16(data, i + 4)
        i += 6
        if p > 0 and prev_p == 0 and i + 10 <= n:
            nx = u16(data, i + 4)
            ny = u16(data, i + 6)
            if abs(nx - x) < 300 and abs(ny - y) < 300:
                last_time = u32(data, i)
                i += 4
        out.append(PenPoint(x, y, p, last_time))
        prev_p = p
    return out


def parse_header(data: bytes) -> Frame | None:
    if len(data) < 5:
        return None
    frame_len = u32(data, 1)
    return Frame(data[0], max(frame_len - 5, 0), bytes(data[5:]))


class PacketAssembler:
    """Joins notification chunks into one frame (length from the first chunk's header)."""

    def __init__(self):
        self.reset()

    def reset(self):
        self.command = -1
        self.expected = 0
        self.buffer = bytearray()

    def append(self, chunk: bytes) -> Frame | None:
        if self.command == -1:
            header = parse_header(chunk)
            if header is None:
                return None
            self.command = header.command
            self.expected = header.payload_length
            self.buffer = bytearray(header.payload)
        else:
            self.buffer.extend(chunk)
        if len(self.buffer) >= self.expected:
            frame = Frame(self.command, self.expected, bytes(self.buffer[:self.expected]))
            self.reset()
            return frame
        return None


def parse_firmware(payload: bytes) -> str:
    """GET_VERSION payload: [status]['1']['0']['7'][hw][fw u16] -> "1.0.7"."""
    if len(payload) < 4:
        return "?"
    return f"{payload[1] - 48}.{payload[2] - 48}.{payload[3] - 48}"


def parse_battery(payload: bytes):
    """[status][percent][charging] -> (percent, charging) or None."""
    if len(payload) < 2 or payload[0] != 0:
        return None
    percent = payload[1]
    if not 0 <= percent <= 100:
        return None
    charging = len(payload) > 2 and payload[2] == 1
    return percent, charging


def parse_storage(payload: bytes):
    """[status][total u32][used u32][pages u32] -> (total, used, pages) or None."""
    if len(payload) < 13 or payload[0] != 0:
        return None
    return u32(payload, 1), u32(payload, 5), u32(payload, 9)


def parse_page_frame(payload: bytes):
    """GET_PAGE big frame: [status][page index u32][data length u32][data]."""
    if len(payload) < 9:
        return None
    status = payload[0]
    index = u32(payload, 1)
    length = u32(payload, 5)
    return status, index, bytes(payload[9:9 + max(length, 0)])
