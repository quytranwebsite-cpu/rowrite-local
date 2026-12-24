"""Wi-Fi sync with the phone: this PC is the hub, the Android app connects to it.

Protocol (same as LanSync.kt in the Android app):
- discovery: the phone sends a UDP datagram {"q": "quytm-rowrite"} to port 47821,
  this PC answers {"app": "quytm-rowrite", "id", "name", "port"}
- requests: one TCP connection to port 47820 per request, one frame each way:
  [length u32 BE][JSON envelope {"v", "kind", "device", "n", "d"}]
  "d" is AES-256-GCM encrypted JSON, key = SHA-256 of the pairing code (kind "pair")
  or of the token handed out when pairing (kind "call").
The phone decides what to copy (it keeps the sync state); this PC only answers
"manifest", "pull" and "push".
"""
from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import os
import secrets
import socket
import time

from PySide6.QtCore import QObject, Signal

from .model import DEFAULT_NOTEBOOK, NotePage, now_ms, page_from_dict, page_to_dict

try:
    from cryptography.exceptions import InvalidTag
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except Exception:  # pragma: no cover
    AESGCM = None
    InvalidTag = Exception

TCP_PORT = 47820
UDP_PORT = 47821
APP_TAG = "quytm-rowrite"
MAX_FRAME = 64 * 1024 * 1024
PAIR_SECONDS = 300


def b64e(b: bytes) -> str:
    return base64.b64encode(b).decode("ascii")


def b64d(s: str) -> bytes:
    return base64.b64decode(s)


def derive_key(prefix: str, secret: str) -> bytes:
    return hashlib.sha256((prefix + secret).encode("utf-8")).digest()


def pair_key(code: str) -> bytes:
    return derive_key("QUYTM-PAIR-v1:", code)


def token_key(token: str) -> bytes:
    return derive_key("QUYTM-KEY-v1:", token)


def seal(key: bytes, obj, aad: str):
    nonce = os.urandom(12)
    ct = AESGCM(key).encrypt(nonce, json.dumps(obj, ensure_ascii=False).encode("utf-8"), aad.encode("utf-8"))
    return b64e(nonce), b64e(ct)


def unseal(key: bytes, n: str, d: str, aad: str):
    return json.loads(AESGCM(key).decrypt(b64d(n), b64d(d), aad.encode("utf-8")).decode("utf-8"))


def frame(data: bytes) -> bytes:
    return len(data).to_bytes(4, "big") + data


async def read_frame(reader: asyncio.StreamReader) -> bytes:
    n = int.from_bytes(await reader.readexactly(4), "big")
    if n <= 0 or n > MAX_FRAME:
        raise ValueError("bad frame")
    return await reader.readexactly(n)


def is_pristine(p: NotePage) -> bool:
    """A blank page nobody touched yet (not worth syncing). Same rule as the Android app."""
    return (not p.strokes and p.sync_key is None and not p.important and not p.tags
            and abs(p.updated_at - p.created_at) < 2000)


def pc_name() -> str:
    return os.environ.get("COMPUTERNAME") or socket.gethostname() or "Máy tính"


def local_ips() -> list:
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))   # no packet is sent; picks the LAN interface
        ips.append(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith("127."):
                ips.append(ip)
    except OSError:
        pass
    return [ip for ip in ips if not ip.startswith("127.")]


class _Discovery(asyncio.DatagramProtocol):
    def __init__(self, server: "LanSyncServer"):
        self.server = server
        self.transport = None

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data, addr):
        try:
            q = json.loads(data.decode("utf-8"))
        except Exception:
            return
        if q.get("q") != APP_TAG or not self.server.enabled:
            return
        reply = {"app": APP_TAG, "v": 1, "id": self.server.pc_id, "name": pc_name(), "port": self.server.port}
        self.transport.sendto(json.dumps(reply).encode("utf-8"), addr)


class LanSyncServer(QObject):
    status_changed = Signal(str)
    paired = Signal(str)            # phone name
    synced = Signal(str, dict)      # phone name, stats
    data_changed = Signal()         # pages changed by a push

    def __init__(self, store, parent=None):
        super().__init__(parent)
        self.store = store
        self.port = TCP_PORT
        self.enabled = False
        self.status = "Đang tắt"
        self._server = None
        self._udp = None
        self._code = None
        self._code_until = 0.0
        self._bad_tries = 0

    @property
    def pc_id(self) -> str:
        return self.store.settings.get("pc_id") or ""

    def available(self) -> bool:
        return AESGCM is not None

    def _set_status(self, s: str):
        self.status = s
        self.status_changed.emit(s)

    # ------------------------------------------------------------------ start / stop
    def start(self):
        if not self.available():
            self._set_status("Thiếu thư viện mã hóa, không bật được đồng bộ Wi-Fi")
            return
        asyncio.ensure_future(self._start())

    async def _start(self):
        if self._server is not None:
            return
        loop = asyncio.get_running_loop()
        try:
            self._server = await asyncio.start_server(self._handle, host="0.0.0.0", port=self.port)
        except OSError as e:
            self._set_status(f"Không mở được cổng {self.port}: {e}")
            return
        try:
            self._udp, _ = await loop.create_datagram_endpoint(
                lambda: _Discovery(self), local_addr=("0.0.0.0", UDP_PORT), allow_broadcast=True)
        except OSError:
            self._udp = None   # the phone can still connect with the IP address
        self.enabled = True
        self._set_status("Sẵn sàng đồng bộ Wi-Fi")

    def stop(self):
        self.enabled = False
        if self._server is not None:
            self._server.close()
            self._server = None
        if self._udp is not None:
            self._udp.close()
            self._udp = None
        self._set_status("Đang tắt")

    # ------------------------------------------------------------------ pairing
    def start_pairing(self) -> str:
        self._code = f"{secrets.randbelow(1_000_000):06d}"
        self._code_until = time.time() + PAIR_SECONDS
        self._bad_tries = 0
        return self._code

    def stop_pairing(self):
        self._code = None

    def pairing_seconds_left(self) -> int:
        if not self._code:
            return 0
        return max(int(self._code_until - time.time()), 0)

    def unpair(self, device_id: str):
        self.store.paired.pop(device_id, None)
        self.store.save_meta()

    # ------------------------------------------------------------------ requests
    async def _handle(self, reader, writer):
        try:
            raw = await asyncio.wait_for(read_frame(reader), 30)
            resp = self.dispatch(json.loads(raw.decode("utf-8")))
        except Exception as e:
            resp = {"v": 1, "ok": False, "error": "bad_request", "detail": str(e)[:200]}
        try:
            writer.write(frame(json.dumps(resp, ensure_ascii=False).encode("utf-8")))
            await writer.drain()
        except Exception:
            pass
        finally:
            writer.close()

    @staticmethod
    def _err(code: str) -> dict:
        return {"v": 1, "ok": False, "error": code}

    def dispatch(self, env: dict) -> dict:
        kind = env.get("kind")
        device = str(env.get("device", ""))
        if not device:
            return self._err("bad_request")
        if kind == "pair":
            if not self._code or time.time() > self._code_until:
                return self._err("not_pairing")
            key = pair_key(self._code)
            try:
                req = unseal(key, env["n"], env["d"], f"pair:{device}")
            except InvalidTag:
                self._bad_tries += 1
                if self._bad_tries >= 5:
                    self._code = None
                return self._err("bad_code")
            token = secrets.token_urlsafe(32)
            name = str(req.get("name") or "Điện thoại")[:60]
            self.store.paired[device] = {"name": name, "token": token, "pairedAt": now_ms(), "lastSync": 0}
            self.store.save_meta()
            self._code = None
            self.paired.emit(name)
            n, d = seal(key, {"token": token, "pcId": self.pc_id, "pcName": pc_name(), "port": self.port}, f"resp:{device}")
            return {"v": 1, "ok": True, "n": n, "d": d}
        if kind == "call":
            dev = self.store.paired.get(device)
            if dev is None:
                return self._err("not_paired")
            key = token_key(dev["token"])
            try:
                req = unseal(key, env["n"], env["d"], f"call:{device}")
            except InvalidTag:
                return self._err("not_paired")
            result = self.operation(req, dev)
            n, d = seal(key, result, f"resp:{device}")
            return {"v": 1, "ok": True, "n": n, "d": d}
        return self._err("bad_request")

    def operation(self, req: dict, dev: dict) -> dict:
        op = req.get("op")
        st = self.store
        if op == "manifest":
            return {
                "pcId": self.pc_id,
                "pcName": pc_name(),
                "pages": [{"uid": p.uid, "u": p.updated_at} for p in st.pages if not is_pristine(p)],
                "deleted": st.deleted,
            }
        if op == "pull":
            want = set(req.get("uids", []))
            return {"pages": [page_to_dict(p) for p in st.pages if p.uid in want]}
        if op == "push":
            stats = self.apply_push(req.get("pages", []), req.get("deleted", {}))
            stats.update(req.get("summary", {}))
            dev["lastSync"] = now_ms()
            st.save_meta()
            self.synced.emit(dev.get("name", "Điện thoại"), stats)
            return {"ok": True, "applied": stats["received"]}
        return {"error": "unknown_op"}


    def apply_push(self, pages: list, deleted: dict) -> dict:
        st = self.store
        received = 0
        removed = 0
        changed = False
        blank = len(st.pages) == 1 and not st.pages[0].strokes and st.pages[0].sync_key is None
        for d in pages:
            try:
                p = page_from_dict(d)
            except Exception:
                continue
            st.deleted.pop(p.uid, None)
            idx, old = st.page_by_uid(p.uid)
            if old is not None:
                p.id = old.id
                st.pages[idx] = p
            else:
                if blank:
                    st.pages = []
                    blank = False
                p.id = st.next_id()
                st.pages.append(p)
            if p.notebook not in st.notebooks:
                st.notebooks.append(p.notebook)
            received += 1
            changed = True
        for uid, ts in deleted.items():
            ts = int(ts)
            if ts > st.deleted.get(uid, 0):
                st.deleted[uid] = ts
            idx, old = st.page_by_uid(uid)
            if old is not None and old.updated_at <= ts:
                st.pages.pop(idx)
                removed += 1
                changed = True
        if not st.pages:
            st.pages = [NotePage(id=1, title="Trang 1", notebook=st.active_notebook or DEFAULT_NOTEBOOK)]
        if changed:
            st.save_pages()
            self.data_changed.emit()
        st.save_meta()
        return {"received": received, "removed": removed}
