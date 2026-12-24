"""Bluetooth LE link to the RoWrite pad, with bleak (Windows 10 WinRT Bluetooth).

Runs on the Qt event loop through qasync: every bleak callback arrives on the GUI thread,
so results are passed on as Qt signals.
"""
from __future__ import annotations

import asyncio
import time

from PySide6.QtCore import QObject, Signal

from . import protocol as P

try:
    from bleak import BleakClient, BleakScanner
except Exception:  # pragma: no cover - only when bleak is missing
    BleakClient = None
    BleakScanner = None

DISCONNECTED = "disconnected"
SCANNING = "scanning"
CONNECTING = "connecting"
READY = "ready"


class BleManager(QObject):
    state_changed = Signal(str)
    devices_found = Signal(list)          # [(name, address, rssi, is_rowrite)]
    log_line = Signal(str)
    points_received = Signal(list)        # [PenPoint]
    pad_event = Signal(int, str)
    info_changed = Signal(dict)
    page_downloaded = Signal(int, bytes)
    sync_progress = Signal(bool, int, int)  # active, current, total
    sync_finished = Signal(int, int)        # total, failed
    error = Signal(str)

    def __init__(self, parent=None):
        super().__init__(parent)
        self.state = DISCONNECTED
        self.client = None
        self.address = None
        self.name = None
        self.info = {}
        self.auto_sync = True
        self.auto_sync_pending = False
        self.syncing = False
        self.logs = []
        self._small = P.PacketAssembler()
        self._big = P.PacketAssembler()
        self._lock = asyncio.Lock()
        self._page_future = None
        self._cancel_sync = False
        self._user_disconnect = False
        self._tasks = set()
        self._poll_task = None

    # ------------------------------------------------------------------ helpers
    def log(self, text: str):
        line = time.strftime("%H:%M:%S ") + text
        self.logs.append(line)
        if len(self.logs) > 3000:
            del self.logs[:1000]
        self.log_line.emit(line)

    def _spawn(self, coro):
        task = asyncio.ensure_future(coro)
        self._tasks.add(task)
        task.add_done_callback(self._task_done)
        return task

    def _task_done(self, task):
        self._tasks.discard(task)
        if not task.cancelled() and task.exception() is not None:
            self.log(f"Lỗi: {task.exception()!r}")

    def _set_state(self, st: str):
        if st != self.state:
            self.state = st
            self.state_changed.emit(st)

    def available(self) -> bool:
        return BleakClient is not None

    # ------------------------------------------------------------------ scan
    def start_scan(self, only_rowrite: bool = True, timeout: float = 6.0):
        if not self.available():
            self.error.emit("Thiếu thư viện Bluetooth (bleak)")
            return
        if self.state == READY:
            return
        self._spawn(self._scan(only_rowrite, timeout))

    async def _scan(self, only_rowrite: bool, timeout: float):
        self._set_state(SCANNING)
        self.log("Đang quét Bluetooth LE...")
        try:
            found = await BleakScanner.discover(timeout=timeout, return_adv=True)
        except Exception as e:
            self._set_state(DISCONNECTED)
            self.error.emit(f"Không quét được Bluetooth: {e}. Hãy bật Bluetooth trong Cài đặt Windows.")
            return
        items = []
        for address, (dev, adv) in found.items():
            uuids = [u.lower() for u in (adv.service_uuids or [])]
            name = adv.local_name or dev.name or "(không tên)"
            is_rw = P.SERVICE_UUID in uuids or name.upper().startswith("RY") or "ROWRITE" in name.upper()
            if only_rowrite and not is_rw:
                continue
            items.append((name, address, adv.rssi, is_rw))
        items.sort(key=lambda t: (not t[3], -(t[2] or -200)))
        self.log(f"Tìm thấy {len(items)} thiết bị")
        if self.state == SCANNING:
            self._set_state(DISCONNECTED)
        self.devices_found.emit(items)

    # ------------------------------------------------------------------ connect
    def connect_to(self, address: str, name: str | None = None):
        if not self.available() or self.state in (CONNECTING, READY):
            return
        self._spawn(self._connect(address, name))

    async def _connect(self, address: str, name: str | None):
        self._set_state(CONNECTING)
        self._user_disconnect = False
        self.address = address
        self.name = name or address
        self.log(f"Đang kết nối {self.name} ({address})...")
        client = BleakClient(address, disconnected_callback=self._on_disconnected, timeout=20.0)
        try:
            await client.connect()
            self.client = client
            svc = client.services.get_service(P.SERVICE_UUID)
            if svc is None:
                raise RuntimeError("Thiết bị không có dịch vụ RoWrite")
            self._small.reset()
            self._big.reset()
            await client.start_notify(P.REALTIME_UUID, self._on_realtime)
            await client.start_notify(P.EVENT_UUID, self._on_event)
            await client.start_notify(P.SMALL_UUID, self._on_small)
            await client.start_notify(P.BIG_UUID, self._on_big)
        except Exception as e:
            self.log(f"Kết nối lỗi: {e!r}")
            try:
                await client.disconnect()
            except Exception:
                pass
            self.client = None
            self._set_state(DISCONNECTED)
            self.error.emit(f"Không kết nối được bảng: {e}")
            return
        self.info = {"name": self.name, "address": address}
        self.info_changed.emit(dict(self.info))
        self._set_state(READY)
        self.log("Sẵn sàng. Chuyển bảng sang chế độ viết trực tiếp...")
        # Same order as the original app: version, battery, storage, real-time mode
        self.auto_sync_pending = self.auto_sync
        await self.send(P.CMD_GET_VERSION)
        await self.send(P.CMD_GET_BATTERY_INFO)
        await self.send(P.CMD_GET_STORAGE_INFO)
        await self.send(P.CMD_SET_WORK_MODE, bytes([P.MODE_REAL_TIME]))
        if self._poll_task is None or self._poll_task.done():
            self._poll_task = self._spawn(self._poll_battery())

    async def _poll_battery(self):
        while self.state == READY:
            await asyncio.sleep(60)
            if self.state == READY and not self.syncing:
                await self.send(P.CMD_GET_BATTERY_INFO)

    def _on_disconnected(self, _client):
        self.log("Bảng đã ngắt kết nối")
        self.client = None
        if self._page_future is not None and not self._page_future.done():
            self._page_future.cancel()
        self._set_state(DISCONNECTED)
        if not self._user_disconnect and self.address:
            self._spawn(self._reconnect_later(self.address, self.name))

    async def _reconnect_later(self, address, name):
        for attempt in range(3):
            await asyncio.sleep(5 + attempt * 5)
            if self.state != DISCONNECTED or self._user_disconnect:
                return
            self.log(f"Thử kết nối lại ({attempt + 1}/3)...")
            await self._connect(address, name)
            if self.state == READY:
                return

    def disconnect(self):
        self._user_disconnect = True
        self._spawn(self._disconnect())

    async def _disconnect(self):
        c = self.client
        if c is not None:
            try:
                await c.disconnect()
            except Exception:
                pass
        self.client = None
        self._set_state(DISCONNECTED)

    # ------------------------------------------------------------------ commands
    async def send(self, cmd: int, payload: bytes = b""):
        c = self.client
        if c is None:
            return
        packet = P.build_command(cmd, payload)
        self.log(f"TX cmd={cmd} [{packet.hex(' ').upper()}]")
        async with self._lock:
            for part in P.chunks(packet):
                try:
                    await c.write_gatt_char(P.WRITE_UUID, part, response=True)
                except Exception as e:
                    self.log(f"Ghi lệnh lỗi: {e!r}")
                    return

    def send_nowait(self, cmd: int, payload: bytes = b""):
        if self.client is not None:
            self._spawn(self.send(cmd, payload))

    def request_battery(self):
        self.send_nowait(P.CMD_GET_BATTERY_INFO)

    def request_storage(self):
        self.send_nowait(P.CMD_GET_STORAGE_INFO)

    def new_page_on_device(self):
        self.send_nowait(P.CMD_NEW_PAGE)

    def delete_all_pages(self):
        self.send_nowait(P.CMD_DELETE_ALL_PAGE)
        self._spawn(self._refresh_storage_later())

    async def _refresh_storage_later(self):
        await asyncio.sleep(1.5)
        await self.send(P.CMD_GET_STORAGE_INFO)

    # ------------------------------------------------------------------ notifications
    def _on_realtime(self, _sender, data: bytearray):
        pts = P.parse_realtime_points(bytes(data))
        if pts:
            self.points_received.emit(pts)

    def _on_event(self, _sender, data: bytearray):
        data = bytes(data)
        if not data:
            return
        code = data[0]
        label = P.event_name(code)
        self.log(f"Sự kiện: {label} [{data.hex(' ').upper()}]")
        self.pad_event.emit(code, label)
        if code in (P.EVENT_NEW_NOTE_COMPLETED, P.EVENT_CREATE_NEW_PAGE):
            self.request_storage()

    def _on_small(self, _sender, data: bytearray):
        frame = self._small.append(bytes(data))
        if frame is None:
            return
        p = frame.payload
        self.log(f"Resp cmd={frame.command} [{p.hex(' ').upper()}]")
        if not p or p[0] != 0:
            return
        changed = True
        if frame.command == P.CMD_GET_BATTERY_INFO:
            b = P.parse_battery(p)
            if b:
                self.info["battery"], self.info["charging"] = b
        elif frame.command == P.CMD_GET_STORAGE_INFO:
            s = P.parse_storage(p)
            if s:
                self.info["total_bytes"], self.info["used_bytes"], self.info["pages"] = s
                if self.auto_sync_pending:
                    self.auto_sync_pending = False
                    if s[2] > 0:
                        self.sync_all()
        elif frame.command == P.CMD_GET_VERSION:
            self.info["firmware"] = P.parse_firmware(p)
        elif frame.command in (P.CMD_SET_WORK_MODE, P.CMD_GET_WORK_MODE):
            self.info["mode"] = p[1] if len(p) > 1 else 0
        else:
            changed = False
        if changed:
            self.info_changed.emit(dict(self.info))

    def _on_big(self, _sender, data: bytearray):
        frame = self._big.append(bytes(data))
        if frame is None:
            return
        if frame.command != P.CMD_GET_PAGE:
            self.log(f"BigData cmd={frame.command} ({len(frame.payload)} bytes)")
            return
        parsed = P.parse_page_frame(frame.payload)
        fut = self._page_future
        if fut is not None and not fut.done():
            fut.set_result(parsed)

    # ------------------------------------------------------------------ sync
    def sync_all(self):
        if self.client is None or self.syncing:
            return
        pages = self.info.get("pages")
        if pages is None:
            self.auto_sync_pending = True
            self.request_storage()
            return
        if pages <= 0:
            self.sync_finished.emit(0, 0)
            return
        self._spawn(self._sync_loop(pages))

    def cancel_sync(self):
        if self.syncing:
            self._cancel_sync = True
            if self._page_future is not None and not self._page_future.done():
                self._page_future.cancel()
            self.send_nowait(P.CMD_CANCEL_NOTE_SYNC)

    async def _sync_loop(self, count: int):
        self.syncing = True
        self._cancel_sync = False
        failed = 0
        loop = asyncio.get_running_loop()
        self.log(f"Bắt đầu đồng bộ {count} trang từ bảng...")
        try:
            await self.send(P.CMD_SET_WORK_MODE, bytes([P.MODE_FILES_SYNC]))
            for idx in range(count):
                if self._cancel_sync or self.client is None:
                    failed += count - idx
                    break
                self.sync_progress.emit(True, idx + 1, count)
                self._big.reset()
                self._page_future = loop.create_future()
                await self.send(P.CMD_GET_PAGE, idx.to_bytes(4, "big"))
                try:
                    result = await asyncio.wait_for(self._page_future, 20.0)
                except (asyncio.TimeoutError, asyncio.CancelledError):
                    self.log(f"Hết thời gian chờ trang #{idx}, bỏ qua")
                    failed += 1
                    continue
                if result is None or result[0] != 0:
                    failed += 1
                    continue
                self.page_downloaded.emit(idx, result[2])
        finally:
            self._page_future = None
            self.syncing = False
            self.sync_progress.emit(False, 0, 0)
            if self.client is not None:
                await self.send(P.CMD_SET_WORK_MODE, bytes([P.MODE_REAL_TIME]))
                await self.send(P.CMD_GET_STORAGE_INFO)
            self.log(f"Đồng bộ xong {count} trang, lỗi {failed}")
            self.sync_finished.emit(count, failed)
