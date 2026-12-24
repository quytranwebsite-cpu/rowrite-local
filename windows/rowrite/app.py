"""Main window of QUYTM ROWRITE for Windows: library, page editor, pad connection."""
from __future__ import annotations

import hashlib
import os
import time
from pathlib import Path

from PySide6.QtCore import QItemSelectionModel, QSize, Qt, QTimer, QUrl
from PySide6.QtGui import QAction, QActionGroup, QColor, QDesktopServices, QFont, QIcon, QKeySequence, QPalette, QPixmap
from PySide6.QtWidgets import (
    QAbstractItemView, QApplication, QButtonGroup, QCheckBox, QComboBox, QDialog, QDialogButtonBox,
    QDockWidget, QFileDialog, QFormLayout, QGroupBox, QHBoxLayout, QInputDialog, QLabel, QLineEdit,
    QListWidget, QListWidgetItem, QMainWindow, QMenu, QMessageBox, QPlainTextEdit, QProgressBar,
    QPushButton, QRadioButton, QSlider, QToolBar, QToolButton, QVBoxLayout, QWidget,
)

from . import APP_NAME, APP_VERSION, render
from . import protocol as P
from .ble import CONNECTING, READY, SCANNING, BleManager
from .canvas import CanvasArea, PageCanvas
from .model import (
    BACKGROUND_LABELS, BACKGROUNDS, DEFAULT_NOTEBOOK, INK_COLORS, InkStroke, NotePage, StrokePoint, now_ms,
)
from .store import Store
from .sync_server import LanSyncServer, local_ips, pc_name

DAY_MS = 86_400_000
RED = "#DC2626"


# ====================================================================== helpers

def fmt_time(ms: int) -> str:
    return time.strftime("%H:%M %d/%m/%Y", time.localtime(ms / 1000))


def start_of_day(ms: int) -> int:
    t = time.localtime(ms / 1000)
    return int(time.mktime((t.tm_year, t.tm_mon, t.tm_mday, 0, 0, 0, 0, 0, -1)) * 1000)


def short_time(ms: int) -> str:
    if ms >= start_of_day(now_ms()):
        return time.strftime("%H:%M", time.localtime(ms / 1000))
    return time.strftime("%H:%M %d/%m", time.localtime(ms / 1000))


def day_bucket(ms: int) -> str:
    today = start_of_day(now_ms())
    if ms >= today:
        return "Hôm nay"
    if ms >= today - DAY_MS:
        return "Hôm qua"
    if ms >= today - 6 * DAY_MS:
        return "7 ngày qua"
    t = time.localtime(ms / 1000)
    return f"Tháng {t.tm_mon}/{t.tm_year}"


def safe_name(s: str) -> str:
    out = "".join(c if c.isalnum() or c in "-_ " else "_" for c in s).strip().replace(" ", "_")
    return out[:60] or "trang"


def stamp() -> str:
    return time.strftime("%Y%m%d_%H%M%S")


def docs_dir() -> Path:
    d = Path.home() / "Documents" / "QUYTM_ROWRITE"
    try:
        d.mkdir(parents=True, exist_ok=True)
    except OSError:
        d = Path.home()
    return d


def color_icon(argb: int, size: int = 18) -> QIcon:
    pm = QPixmap(size, size)
    pm.fill(QColor.fromRgba(argb & 0xFFFFFFFF))
    return QIcon(pm)


def apply_theme(app: QApplication, mode: str):
    app.setStyle("Fusion")
    dark = mode == "dark"
    if mode == "system":
        try:
            dark = app.styleHints().colorScheme() == Qt.ColorScheme.Dark
        except Exception:
            dark = False
    if dark:
        pal = QPalette()
        base = QColor(32, 33, 36)
        pal.setColor(QPalette.Window, QColor(41, 42, 45))
        pal.setColor(QPalette.WindowText, QColor(232, 234, 237))
        pal.setColor(QPalette.Base, base)
        pal.setColor(QPalette.AlternateBase, QColor(48, 49, 52))
        pal.setColor(QPalette.Text, QColor(232, 234, 237))
        pal.setColor(QPalette.Button, QColor(53, 54, 58))
        pal.setColor(QPalette.ButtonText, QColor(232, 234, 237))
        pal.setColor(QPalette.Highlight, QColor(122, 167, 255))
        pal.setColor(QPalette.HighlightedText, QColor(20, 20, 20))
        pal.setColor(QPalette.ToolTipBase, QColor(53, 54, 58))
        pal.setColor(QPalette.ToolTipText, QColor(232, 234, 237))
        pal.setColor(QPalette.PlaceholderText, QColor(154, 160, 166))
        pal.setColor(QPalette.Disabled, QPalette.Text, QColor(120, 120, 120))
        pal.setColor(QPalette.Disabled, QPalette.ButtonText, QColor(120, 120, 120))
        app.setPalette(pal)
        app.setStyleSheet("#canvasArea { background: #1f1f22; }")
    else:
        app.setPalette(app.style().standardPalette())
        app.setStyleSheet("#canvasArea { background: #E8EAEE; }")


# ====================================================================== dialogs

class ScanDialog(QDialog):
    def __init__(self, ble: BleManager, parent=None):
        super().__init__(parent)
        self.ble = ble
        self.setWindowTitle("Kết nối bảng RoWrite")
        self.resize(440, 380)
        lay = QVBoxLayout(self)
        lay.addWidget(QLabel("Bật nguồn bảng (đèn xanh nhấp nháy) và để bảng gần máy tính.\n"
                             "Bật Bluetooth trong Cài đặt Windows nếu chưa bật."))
        self.only = QCheckBox("Chỉ hiện bảng RoWrite")
        self.only.setChecked(True)
        self.only.toggled.connect(lambda _v: self.scan())
        lay.addWidget(self.only)
        self.list = QListWidget()
        self.list.itemDoubleClicked.connect(lambda _i: self.accept_selected())
        lay.addWidget(self.list, 1)
        self.status = QLabel("")
        lay.addWidget(self.status)
        row = QHBoxLayout()
        self.rescan = QPushButton("Quét lại")
        self.rescan.clicked.connect(self.scan)
        self.connect_btn = QPushButton("Kết nối")
        self.connect_btn.setDefault(True)
        self.connect_btn.clicked.connect(self.accept_selected)
        cancel = QPushButton("Đóng")
        cancel.clicked.connect(self.reject)
        row.addWidget(self.rescan)
        row.addStretch(1)
        row.addWidget(self.connect_btn)
        row.addWidget(cancel)
        lay.addLayout(row)
        ble.devices_found.connect(self.on_found)
        self.chosen = None
        self.scan()

    def scan(self):
        self.list.clear()
        self.status.setText("Đang quét...")
        self.rescan.setEnabled(False)
        self.ble.start_scan(self.only.isChecked())

    def on_found(self, items):
        self.rescan.setEnabled(True)
        self.list.clear()
        for name, address, rssi, is_rw in items:
            it = QListWidgetItem(f"{name}{'  [RoWrite]' if is_rw else ''}\n{address} • {rssi} dBm")
            it.setData(Qt.UserRole, (address, name))
            if is_rw:
                f = it.font()
                f.setBold(True)
                it.setFont(f)
            self.list.addItem(it)
        if items:
            self.list.setCurrentRow(0)
            self.status.setText(f"Tìm thấy {len(items)} thiết bị. Chọn bảng rồi bấm Kết nối.")
        else:
            self.status.setText("Chưa thấy bảng. Nhấn nút nguồn trên bảng rồi bấm \"Quét lại\".")

    def accept_selected(self):
        it = self.list.currentItem()
        if it is None:
            return
        self.chosen = it.data(Qt.UserRole)
        self.accept()

    def done(self, r):
        try:
            self.ble.devices_found.disconnect(self.on_found)
        except Exception:
            pass
        super().done(r)


class ExportDialog(QDialog):
    FORMATS = [("PDF", "PDF (một file, xếp theo thời gian)"), ("PNG", "Ảnh PNG (mỗi trang một ảnh)"),
               ("SVG", "SVG (vector, phóng to không vỡ)"), ("TXT", "Văn bản .txt (chữ đã nhận dạng)")]

    def __init__(self, scopes, parent=None):
        super().__init__(parent)
        self.setWindowTitle("Xuất / chia sẻ")
        lay = QVBoxLayout(self)
        g1 = QGroupBox("Phạm vi")
        l1 = QVBoxLayout(g1)
        self.scope_group = QButtonGroup(self)
        for i, (key, label, count) in enumerate(scopes):
            rb = QRadioButton(label)
            rb.setEnabled(count > 0)
            rb.setProperty("key", key)
            self.scope_group.addButton(rb, i)
            l1.addWidget(rb)
        first = next((b for b in self.scope_group.buttons() if b.isEnabled()), None)
        if first:
            first.setChecked(True)
        lay.addWidget(g1)
        g2 = QGroupBox("Định dạng")
        l2 = QVBoxLayout(g2)
        self.fmt_group = QButtonGroup(self)
        for i, (key, label) in enumerate(self.FORMATS):
            rb = QRadioButton(label)
            rb.setProperty("key", key)
            self.fmt_group.addButton(rb, i)
            l2.addWidget(rb)
            if i == 0:
                rb.setChecked(True)
        lay.addWidget(g2)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Ok).setText("Xuất")
        bb.button(QDialogButtonBox.Cancel).setText("Hủy")
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        lay.addWidget(bb)

    def result_keys(self):
        s = self.scope_group.checkedButton()
        f = self.fmt_group.checkedButton()
        return (s.property("key") if s else None), (f.property("key") if f else "PDF")


class SettingsDialog(QDialog):
    def __init__(self, settings: dict, parent=None):
        super().__init__(parent)
        self.setWindowTitle("Cài đặt")
        self.s = dict(settings)
        lay = QVBoxLayout(self)
        g = QGroupBox("Đồng bộ và kết nối")
        f = QVBoxLayout(g)
        self.auto_sync = QCheckBox("Tự đồng bộ trang khi kết nối")
        self.auto_sync.setChecked(self.s["auto_sync"])
        self.auto_wipe = QCheckBox("Tự xóa bộ nhớ bảng sau khi đồng bộ xong (chỉ khi mọi trang đã về an toàn)")
        self.auto_wipe.setChecked(self.s["auto_wipe"])
        self.auto_reconnect = QCheckBox("Tự kết nối lại bảng lần trước khi mở app")
        self.auto_reconnect.setChecked(self.s["auto_reconnect"])
        self.lan_enabled = QCheckBox("Cho phép điện thoại đồng bộ qua Wi-Fi với máy này")
        self.lan_enabled.setChecked(self.s.get("lan_enabled", True))
        for w in (self.auto_sync, self.auto_wipe, self.auto_reconnect, self.lan_enabled):
            f.addWidget(w)
        lay.addWidget(g)
        g = QGroupBox("Viết")
        f = QFormLayout(g)
        self.mouse_draw = QCheckBox("Vẽ bằng chuột / bút cảm ứng trên màn hình")
        self.mouse_draw.setChecked(self.s["mouse_draw"])
        self.smoothing = QCheckBox("Làm mượt nét chữ")
        self.smoothing.setChecked(self.s["smoothing"])
        self.pressure = QCheckBox("Nét dày mỏng theo lực nhấn")
        self.pressure.setChecked(self.s["use_pressure"])
        self.gamma = QSlider(Qt.Horizontal)
        self.gamma.setRange(4, 22)
        self.gamma.setValue(int(round(self.s["gamma"] * 10)))
        self.bg = QComboBox()
        for key, label in BACKGROUNDS:
            self.bg.addItem(label, key)
        self.bg.setCurrentIndex(max([k for k, _ in BACKGROUNDS].index(self.s["default_bg"]) if self.s["default_bg"] in BACKGROUND_LABELS else 0, 0))
        f.addRow(self.mouse_draw)
        f.addRow(self.smoothing)
        f.addRow(self.pressure)
        f.addRow("Độ nhạy lực nhấn (nhạy ↔ cứng)", self.gamma)
        f.addRow("Nền giấy mặc định", self.bg)
        lay.addWidget(g)
        g = QGroupBox("Giao diện")
        f = QFormLayout(g)
        self.theme = QComboBox()
        for key, label in (("system", "Theo Windows"), ("light", "Sáng"), ("dark", "Tối")):
            self.theme.addItem(label, key)
        self.theme.setCurrentIndex(["system", "light", "dark"].index(self.s.get("theme", "system")) if self.s.get("theme") in ("system", "light", "dark") else 0)
        f.addRow("Chủ đề", self.theme)
        lay.addWidget(g)
        note = QLabel("App chạy hoàn toàn offline. Dữ liệu lưu tại %APPDATA%\\QUYTM_ROWRITE.")
        note.setWordWrap(True)
        note.setStyleSheet("color: gray;")
        lay.addWidget(note)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Ok).setText("Lưu")
        bb.button(QDialogButtonBox.Cancel).setText("Hủy")
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        lay.addWidget(bb)

    def values(self) -> dict:
        s = dict(self.s)
        s.update(
            auto_sync=self.auto_sync.isChecked(),
            auto_wipe=self.auto_wipe.isChecked(),
            auto_reconnect=self.auto_reconnect.isChecked(),
            lan_enabled=self.lan_enabled.isChecked(),
            mouse_draw=self.mouse_draw.isChecked(),
            smoothing=self.smoothing.isChecked(),
            use_pressure=self.pressure.isChecked(),
            gamma=self.gamma.value() / 10.0,
            default_bg=self.bg.currentData(),
            theme=self.theme.currentData(),
        )
        return s


class PairDialog(QDialog):
    def __init__(self, lan: LanSyncServer, store: Store, parent=None):
        super().__init__(parent)
        self.lan = lan
        self.store = store
        self._paired_now = None
        self.setWindowTitle("Đồng bộ Wi-Fi với điện thoại")
        self.resize(480, 460)
        lay = QVBoxLayout(self)
        info = QLabel("Điện thoại và máy tính cần dùng chung một mạng Wi-Fi.\n"
                      "Trên app Android: Thư viện → ⋮ → Đồng bộ Wi-Fi với máy tính → Tìm máy tính, "
                      "chọn máy này rồi nhập mã dưới đây.")
        info.setWordWrap(True)
        lay.addWidget(info)
        self.code = QLabel()
        f = QFont()
        f.setPointSize(30)
        f.setBold(True)
        f.setLetterSpacing(QFont.AbsoluteSpacing, 6)
        self.code.setFont(f)
        self.code.setAlignment(Qt.AlignCenter)
        lay.addWidget(self.code)
        self.timer_label = QLabel()
        self.timer_label.setAlignment(Qt.AlignCenter)
        lay.addWidget(self.timer_label)
        self.addr = QLabel()
        self.addr.setWordWrap(True)
        self.addr.setStyleSheet("color: gray;")
        lay.addWidget(self.addr)
        new_code = QPushButton("Tạo mã mới")
        new_code.clicked.connect(self.new_code)
        lay.addWidget(new_code)
        lay.addWidget(QLabel("Điện thoại đã ghép:"))
        self.devices = QListWidget()
        lay.addWidget(self.devices, 1)
        row = QHBoxLayout()
        unpair = QPushButton("Bỏ ghép điện thoại đã chọn")
        unpair.clicked.connect(self.unpair)
        close = QPushButton("Đóng")
        close.clicked.connect(self.accept)
        row.addWidget(unpair)
        row.addStretch(1)
        row.addWidget(close)
        lay.addLayout(row)
        self._tick = QTimer(self)
        self._tick.timeout.connect(self.update_view)
        self._tick.start(1000)
        lan.paired.connect(self.on_paired)
        self.new_code()
        self.refresh_devices()

    def new_code(self):
        self._paired_now = None
        self.code.setText(self.lan.start_pairing())
        self.update_view()

    def update_view(self):
        if self._paired_now:
            self.timer_label.setText(f"Đã ghép với {self._paired_now}. Điện thoại sẽ tự đồng bộ.")
        else:
            left = self.lan.pairing_seconds_left()
            if left > 0:
                self.timer_label.setText(f"Mã ghép còn hiệu lực {left // 60}:{left % 60:02d}")
            else:
                self.code.setText("------")
                self.timer_label.setText("Mã đã hết hạn, bấm \"Tạo mã mới\"")
        ips = ", ".join(local_ips()) or "không rõ"
        self.addr.setText(f"Máy tính: {pc_name()} • IP: {ips} • cổng {self.lan.port}\nTrạng thái: {self.lan.status}")

    def refresh_devices(self):
        self.devices.clear()
        for dev_id, d in self.store.paired.items():
            last = d.get("lastSync") or 0
            when = fmt_time(last) if last else "chưa đồng bộ"
            it = QListWidgetItem(f"{d.get('name', 'Điện thoại')}  •  lần cuối: {when}")
            it.setData(Qt.UserRole, dev_id)
            self.devices.addItem(it)
        if not self.store.paired:
            it = QListWidgetItem("(chưa có)")
            it.setFlags(Qt.NoItemFlags)
            self.devices.addItem(it)

    def on_paired(self, name: str):
        self._paired_now = name
        self.code.setText("✓")
        self.refresh_devices()
        self.update_view()

    def unpair(self):
        it = self.devices.currentItem()
        if it is None or it.data(Qt.UserRole) is None:
            return
        self.lan.unpair(it.data(Qt.UserRole))
        self.refresh_devices()

    def done(self, r):
        self.lan.stop_pairing()
        try:
            self.lan.paired.disconnect(self.on_paired)
        except Exception:
            pass
        super().done(r)


class LogDialog(QDialog):
    def __init__(self, ble: BleManager, parent=None):
        super().__init__(parent)
        self.setWindowTitle("Nhật ký BLE (chẩn đoán)")
        self.resize(760, 460)
        lay = QVBoxLayout(self)
        self.text = QPlainTextEdit()
        self.text.setReadOnly(True)
        self.text.setFont(QFont("Consolas", 9))
        self.text.setPlainText("\n".join(ble.logs))
        lay.addWidget(self.text)
        row = QHBoxLayout()
        copy = QPushButton("Copy log")
        copy.clicked.connect(lambda: QApplication.clipboard().setText(self.text.toPlainText()))
        clear = QPushButton("Xóa log")
        clear.clicked.connect(lambda: (ble.logs.clear(), self.text.clear()))
        close = QPushButton("Đóng")
        close.clicked.connect(self.accept)
        row.addWidget(copy)
        row.addWidget(clear)
        row.addStretch(1)
        row.addWidget(close)
        lay.addLayout(row)
        self.ble = ble
        ble.log_line.connect(self.text.appendPlainText)

    def done(self, r):
        try:
            self.ble.log_line.disconnect(self.text.appendPlainText)
        except Exception:
            pass
        super().done(r)


# ====================================================================== main window

class MainWindow(QMainWindow):
    def __init__(self, store: Store, ble: BleManager):
        super().__init__()
        self.store = store
        self.ble = ble
        s = store.settings
        self.current_index = max(range(len(store.pages)), key=lambda i: store.pages[i].updated_at) if store.pages else 0
        self.tool = "PEN"
        self.pen_color = int(s.get("pen_color", 0xFF111827))
        self.pen_width = float(s.get("pen_width", 4.0))
        self.use_pressure = bool(s.get("use_pressure", True))
        self.mouse_draw = bool(s.get("mouse_draw", True))
        render.InkSettings.smoothing = bool(s.get("smoothing", True))
        render.InkSettings.gamma = float(s.get("gamma", 1.0))
        self.ble.auto_sync = bool(s.get("auto_sync", True))
        self.active_stroke = None
        self.replay_points = None
        self._buf = []
        self._last_pen_time = 0
        self._gesture_snap = False
        self.undo_stack = []
        self.redo_stack = []
        self.snapshot = None
        self.sync_imported = 0
        self.sync_skipped = 0
        self._thumbs = {}
        self._msg_action = None
        self._low_battery_warned = False

        self.setWindowTitle(APP_NAME)
        self.resize(1280, 860)
        self.setAcceptDrops(True)
        self.lan = LanSyncServer(store, self)
        self._build_ui()
        self._connect_ble()
        self.lan.synced.connect(self.on_lan_synced)
        self.lan.data_changed.connect(self.on_lan_data)
        self.lan.status_changed.connect(lambda _s: self.refresh_lan())
        if s.get("lan_enabled", True):
            QTimer.singleShot(0, self.start_lan)
        self.refresh_all()
        if not s.get("onboarded"):
            QTimer.singleShot(300, self.show_welcome)
        elif s.get("auto_reconnect") and s.get("last_address"):
            QTimer.singleShot(800, lambda: self.ble.connect_to(s["last_address"], s.get("last_name")))

    # ------------------------------------------------------------------ state helpers
    def current_page(self) -> NotePage:
        pages = self.store.pages
        if not pages:
            pages.append(NotePage(id=1, title="Trang 1", notebook=self.store.active_notebook))
        self.current_index = min(max(self.current_index, 0), len(pages) - 1)
        return pages[self.current_index]

    def page_by_id(self, pid: int):
        for i, p in enumerate(self.store.pages):
            if p.id == pid:
                return i, p
        return -1, None

    def touch_page(self, page: NotePage):
        page.updated_at = now_ms()

    def save(self):
        try:
            self.store.save_pages()
        except OSError as e:
            self.show_message(f"Không lưu được ghi chú: {e}")

    def save_meta(self):
        try:
            self.store.save_meta()
        except OSError:
            pass

    # ------------------------------------------------------------------ UI
    def _act(self, text, slot=None, shortcut=None, checkable=False, tip=None):
        a = QAction(text, self)
        if shortcut:
            a.setShortcut(QKeySequence(shortcut))
        if checkable:
            a.setCheckable(True)
        if tip:
            a.setToolTip(tip)
        if slot:
            a.triggered.connect(slot)
        self.addAction(a)
        return a

    def _build_ui(self):
        # Actions
        self.a_connect = self._act("Kết nối bảng", self.on_connect_clicked, "Ctrl+K")
        self.a_sync = self._act("Đồng bộ", self.ble.sync_all, "F5", tip="Lấy các trang đã viết trên bảng (như nút 1)")
        self.a_new = self._act("Trang mới", self.new_page, "Ctrl+N")
        self.a_undo = self._act("Hoàn tác", self.undo, "Ctrl+Z")
        self.a_redo = self._act("Làm lại", self.redo, "Ctrl+Y")
        self.a_export = self._act("Xuất / chia sẻ...", self.export_dialog, "Ctrl+E")
        self.a_backup = self._act("Sao lưu tất cả (.zip)...", self.backup, "Ctrl+B")
        self.a_restore = self._act("Khôi phục từ bản sao lưu...", self.restore, "Ctrl+O")
        self.a_rename = self._act("Đổi tên trang...", self.rename_current, "F2")
        self.a_tags = self._act("Gắn thẻ...", self.tag_current, "Ctrl+T")
        self.a_move = self._act("Chuyển sang sổ khác...", self.move_current, "Ctrl+M")
        self.a_star = self._act("Đánh dấu quan trọng", self.toggle_star_current, "Ctrl+D")
        self.a_replay = self._act("Phát lại quá trình viết", self.toggle_replay, "Ctrl+P")
        self.a_clear = self._act("Xóa nét trên trang", self.clear_page)
        self.a_delete = self._act("Xóa trang này", self.delete_current, "Ctrl+Del")
        self.a_prev = self._act("Trang trước", lambda: self.select_index(self.current_index - 1), "PgUp")
        self.a_next = self._act("Trang sau", lambda: self.select_index(self.current_index + 1), "PgDown")
        self.a_zoom_in = self._act("Phóng to", lambda: self.canvas.set_zoom(self.canvas.zoom * 1.25), "Ctrl+=")
        self.a_zoom_out = self._act("Thu nhỏ", lambda: self.canvas.set_zoom(self.canvas.zoom / 1.25), "Ctrl+-")
        self.a_zoom_fit = self._act("Vừa khung", lambda: self.canvas.set_zoom(1.0), "Ctrl+0")
        self.a_settings = self._act("Cài đặt...", self.open_settings, "Ctrl+,")
        self.a_log = self._act("Nhật ký BLE...", lambda: LogDialog(self.ble, self).exec())
        self.a_info = self._act("Thông tin bảng...", self.show_device_info)
        self.a_disconnect = self._act("Ngắt kết nối", self.ble.disconnect)
        self.a_forget = self._act("Đổi bảng khác...", self.change_device)
        self.a_wipe = self._act("Xóa bộ nhớ bảng...", self.wipe_device)
        self.a_new_nb = self._act("Sổ mới...", self.new_notebook)
        self.a_search = self._act("Tìm kiếm", lambda: self.search.setFocus(), "Ctrl+F")
        self.a_lan = self._act("Đồng bộ Wi-Fi với điện thoại...", self.open_pairing, "Ctrl+Shift+W",
                               tip="Ghép điện thoại để đồng bộ ghi chú qua Wi-Fi")

        self.tool_group = QActionGroup(self)
        self.tool_actions = {}
        for key, label, sc in (("PEN", "Bút", "P"), ("HIGHLIGHTER", "Dạ quang", "H"), ("ERASER", "Tẩy", "E")):
            a = self._act(label, None, sc, checkable=True, tip=f"{label} ({sc})")
            a.triggered.connect(lambda _c=False, k=key: self.set_tool(k))
            self.tool_group.addAction(a)
            self.tool_actions[key] = a
        self.tool_actions["PEN"].setChecked(True)

        # Menus
        mb = self.menuBar()
        m = mb.addMenu("&Tệp")
        for a in (self.a_new, None, self.a_export, self.a_backup, self.a_restore, None, self.a_lan, None):
            m.addSeparator() if a is None else m.addAction(a)
        m.addAction("Thoát", self.close)
        m = mb.addMenu("&Sửa")
        for a in (self.a_undo, self.a_redo, None, self.a_clear, self.a_delete, None, self.a_search):
            m.addSeparator() if a is None else m.addAction(a)
        m = mb.addMenu("T&rang")
        for a in (self.a_rename, self.a_tags, self.a_move, self.a_star, None, self.a_replay, None, self.a_prev, self.a_next):
            m.addSeparator() if a is None else m.addAction(a)
        bgm = m.addMenu("Nền giấy")
        self.bg_actions = {}
        bg_group = QActionGroup(self)
        for key, label in BACKGROUNDS:
            a = QAction(label, self, checkable=True)
            a.triggered.connect(lambda _c=False, k=key: self.set_background(k))
            bg_group.addAction(a)
            bgm.addAction(a)
            self.bg_actions[key] = a
        m = mb.addMenu("&Xem")
        for a in (self.a_zoom_in, self.a_zoom_out, self.a_zoom_fit):
            m.addAction(a)
        m.addSeparator()
        m.addAction(self.a_settings)
        m = mb.addMenu("&Bảng RoWrite")
        for a in (self.a_connect, self.a_sync, self.a_info, None, self.a_disconnect, self.a_forget, self.a_wipe, None, self.a_log):
            m.addSeparator() if a is None else m.addAction(a)
        m = mb.addMenu("Trợ &giúp")
        m.addAction("Hướng dẫn sử dụng", self.show_welcome)
        m.addAction("Phím tắt", self.show_shortcuts)
        m.addAction(f"Giới thiệu {APP_NAME}", self.show_about)

        # Toolbar
        tb = QToolBar("Công cụ")
        tb.setMovable(False)
        tb.setToolButtonStyle(Qt.ToolButtonTextOnly)
        tb.setIconSize(QSize(18, 18))
        self.addToolBar(tb)
        tb.addAction(self.a_connect)
        tb.addAction(self.a_sync)
        tb.addSeparator()
        tb.addAction(self.a_new)
        tb.addSeparator()
        for key in ("PEN", "HIGHLIGHTER", "ERASER"):
            tb.addAction(self.tool_actions[key])
        tb.addSeparator()
        self.color_buttons = {}
        for argb in INK_COLORS:
            b = QToolButton()
            b.setIcon(color_icon(argb))
            b.setCheckable(True)
            b.setAutoRaise(True)
            b.setToolTip("Màu bút")
            b.clicked.connect(lambda _c=False, c=argb: self.set_color(c))
            tb.addWidget(b)
            self.color_buttons[argb] = b
        tb.addWidget(QLabel("  Độ dày "))
        self.width_slider = QSlider(Qt.Horizontal)
        self.width_slider.setRange(15, 120)
        self.width_slider.setFixedWidth(110)
        self.width_slider.setValue(int(self.pen_width * 10))
        self.width_slider.valueChanged.connect(self.set_width)
        tb.addWidget(self.width_slider)
        tb.addSeparator()
        tb.addAction(self.a_undo)
        tb.addAction(self.a_redo)
        tb.addSeparator()
        tb.addAction(self.a_zoom_out)
        tb.addAction(self.a_zoom_fit)
        tb.addAction(self.a_zoom_in)
        tb.addSeparator()
        tb.addAction(self.a_export)
        tb.addAction(self.a_lan)

        # Library (left dock)
        lib = QWidget()
        ll = QVBoxLayout(lib)
        ll.setContentsMargins(8, 8, 8, 8)
        row = QHBoxLayout()
        self.nb_combo = QComboBox()
        self.nb_combo.currentIndexChanged.connect(self.on_notebook_filter)
        nb_btn = QToolButton()
        nb_btn.setText("Sổ ▾")
        nb_btn.setPopupMode(QToolButton.InstantPopup)
        nb_menu = QMenu(nb_btn)
        nb_menu.addAction(self.a_new_nb)
        nb_menu.addAction("Đổi tên sổ đang chọn...", self.rename_notebook)
        nb_menu.addAction("Xóa sổ đang chọn...", self.delete_notebook)
        nb_btn.setMenu(nb_menu)
        row.addWidget(self.nb_combo, 1)
        row.addWidget(nb_btn)
        ll.addLayout(row)
        self.search = QLineEdit()
        self.search.setPlaceholderText("Tìm tên trang, chữ đã nhận dạng, thẻ (Ctrl+F)")
        self.search.setClearButtonEnabled(True)
        self.search.textChanged.connect(lambda _t: self.refresh_library())
        ll.addWidget(self.search)
        row = QHBoxLayout()
        self.sort_combo = QComboBox()
        self.sort_combo.addItems(["Mới nhất", "Cũ nhất", "Tên A-Z"])
        self.range_combo = QComboBox()
        self.range_combo.addItems(["Mọi lúc", "Hôm nay", "7 ngày", "30 ngày"])
        self.star_only = QCheckBox("★")
        self.star_only.setToolTip("Chỉ trang quan trọng")
        for w in (self.sort_combo, self.range_combo):
            w.currentIndexChanged.connect(lambda _i: self.refresh_library())
        self.star_only.toggled.connect(lambda _v: self.refresh_library())
        row.addWidget(self.sort_combo, 1)
        row.addWidget(self.range_combo, 1)
        row.addWidget(self.star_only)
        ll.addLayout(row)
        self.tag_combo = QComboBox()
        self.tag_combo.currentIndexChanged.connect(lambda _i: self.refresh_library())
        ll.addWidget(self.tag_combo)
        self.page_list = QListWidget()
        self.page_list.setIconSize(QSize(72, 101))
        self.page_list.setSelectionMode(QAbstractItemView.ExtendedSelection)
        self.page_list.setSpacing(2)
        self.page_list.setContextMenuPolicy(Qt.CustomContextMenu)
        self.page_list.customContextMenuRequested.connect(self.library_menu)
        self.page_list.itemClicked.connect(self.on_item_clicked)
        self.page_list.itemActivated.connect(self.on_item_clicked)
        ll.addWidget(self.page_list, 1)
        self.lib_hint = QLabel("")
        self.lib_hint.setStyleSheet("color: gray;")
        self.lib_hint.setWordWrap(True)
        ll.addWidget(self.lib_hint)
        dock = QDockWidget("Thư viện", self)
        dock.setObjectName("library")
        dock.setWidget(lib)
        dock.setFeatures(QDockWidget.DockWidgetMovable)
        dock.setMinimumWidth(270)
        self.addDockWidget(Qt.LeftDockWidgetArea, dock)
        del_key = QAction(self)
        del_key.setShortcut(QKeySequence.Delete)
        del_key.setShortcutContext(Qt.WidgetShortcut)
        del_key.triggered.connect(self.delete_selected)
        self.page_list.addAction(del_key)

        # Editor (center)
        center = QWidget()
        cl = QVBoxLayout(center)
        cl.setContentsMargins(0, 0, 0, 0)
        cl.setSpacing(0)
        head = QWidget()
        hl = QHBoxLayout(head)
        hl.setContentsMargins(8, 4, 8, 4)
        self.prev_btn = QToolButton()
        self.prev_btn.setText("‹")
        self.prev_btn.clicked.connect(self.a_prev.trigger)
        self.next_btn = QToolButton()
        self.next_btn.setText("›")
        self.next_btn.clicked.connect(self.a_next.trigger)
        self.title_btn = QPushButton()
        self.title_btn.setFlat(True)
        self.title_btn.setToolTip("Bấm để đổi tên (F2)")
        f = self.title_btn.font()
        f.setPointSize(f.pointSize() + 2)
        f.setBold(True)
        self.title_btn.setFont(f)
        self.title_btn.clicked.connect(self.rename_current)
        self.meta_label = QLabel()
        self.meta_label.setStyleSheet("color: gray;")
        self.star_btn = QToolButton()
        self.star_btn.setAutoRaise(True)
        self.star_btn.clicked.connect(self.toggle_star_current)
        self.page_menu_btn = QToolButton()
        self.page_menu_btn.setText("Trang ▾")
        self.page_menu_btn.setPopupMode(QToolButton.InstantPopup)
        pm = QMenu(self.page_menu_btn)
        for a in (self.a_rename, self.a_tags, self.a_move, self.a_star, None, self.a_replay, None, self.a_clear, self.a_delete):
            pm.addSeparator() if a is None else pm.addAction(a)
        pm.addMenu(bgm)
        self.page_menu_btn.setMenu(pm)
        self.page_label = QLabel()
        hl.addWidget(self.prev_btn)
        hl.addWidget(self.page_label)
        hl.addWidget(self.next_btn)
        hl.addSpacing(8)
        hl.addWidget(self.title_btn)
        hl.addWidget(self.meta_label, 1)
        hl.addWidget(self.star_btn)
        hl.addWidget(self.page_menu_btn)
        cl.addWidget(head)
        self.canvas = PageCanvas(self)
        self.canvas_area = CanvasArea(self.canvas)
        cl.addWidget(self.canvas_area, 1)
        self.setCentralWidget(center)

        # Status bar
        sb = self.statusBar()
        self.device_label = QLabel()
        self.device_label.setMinimumWidth(320)
        sb.addWidget(self.device_label)
        self.lan_label = QLabel()
        self.lan_label.setStyleSheet("color: gray;")
        sb.addWidget(self.lan_label)
        self.progress = QProgressBar()
        self.progress.setMaximumWidth(180)
        self.progress.setVisible(False)
        sb.addWidget(self.progress)
        self.cancel_sync_btn = QPushButton("Dừng")
        self.cancel_sync_btn.setVisible(False)
        self.cancel_sync_btn.clicked.connect(self.ble.cancel_sync)
        sb.addWidget(self.cancel_sync_btn)
        self.msg_label = QLabel()
        sb.addPermanentWidget(self.msg_label, 1)
        self.msg_action_btn = QPushButton()
        self.msg_action_btn.setVisible(False)
        self.msg_action_btn.clicked.connect(self.on_message_action)
        sb.addPermanentWidget(self.msg_action_btn)
        self._msg_timer = QTimer(self)
        self._msg_timer.setSingleShot(True)
        self._msg_timer.timeout.connect(self.clear_message)
        self._replay_timer = QTimer(self)
        self._replay_timer.timeout.connect(self._replay_step)
        self._lib_timer = QTimer(self)
        self._lib_timer.setSingleShot(True)
        self._lib_timer.timeout.connect(self.refresh_library)

    # ------------------------------------------------------------------ messages
    def show_message(self, text: str, action_label: str | None = None, action=None, timeout: int = 7000):
        self.msg_label.setText(text)
        self._msg_action = action
        self.msg_action_btn.setVisible(action is not None)
        if action is not None:
            self.msg_action_btn.setText(action_label or "OK")
            timeout = max(timeout, 10000)
        self._msg_timer.start(timeout)

    def clear_message(self):
        self.msg_label.setText("")
        self.msg_action_btn.setVisible(False)
        self._msg_action = None

    def on_message_action(self):
        act = self._msg_action
        self.clear_message()
        if act:
            act()

    # ------------------------------------------------------------------ refresh
    def refresh_all(self):
        self.refresh_notebooks()
        self.refresh_editor()
        self.refresh_library()
        self.refresh_device()
        self.refresh_tools()
        self.refresh_lan()

    def refresh_lan(self):
        if not getattr(self, "lan_label", None):
            return
        if not self.lan.enabled:
            self.lan_label.setText("  Wi-Fi: tắt")
            return
        n = len(self.store.paired)
        last = max((d.get("lastSync") or 0 for d in self.store.paired.values()), default=0)
        if n == 0:
            text = "  Wi-Fi: sẵn sàng (chưa ghép điện thoại)"
        elif last:
            text = f"  Wi-Fi: đồng bộ lúc {short_time(last)}"
        else:
            text = f"  Wi-Fi: đã ghép {n} điện thoại"
        self.lan_label.setText(text)

    def start_lan(self):
        try:
            import asyncio
            asyncio.get_running_loop()
        except RuntimeError:
            return
        self.lan.start()

    def open_pairing(self):
        if not self.lan.enabled:
            self.store.settings["lan_enabled"] = True
            self.save_meta()
            self.start_lan()
        PairDialog(self.lan, self.store, self).exec()
        self.refresh_lan()

    def on_lan_synced(self, name: str, stats: dict):
        got = stats.get("received", 0)
        gone = stats.get("removed", 0)
        sent = stats.get("pulled", 0)
        parts = []
        if got:
            parts.append(f"nhận {got} trang")
        if sent:
            parts.append(f"gửi {sent} trang")
        if gone:
            parts.append(f"xóa {gone} trang")
        self.show_message(f"Đã đồng bộ Wi-Fi với {name}" + (": " + ", ".join(parts) if parts else " (không có gì mới)"))
        self.refresh_lan()

    def on_lan_data(self):
        self.current_index = min(self.current_index, len(self.store.pages) - 1)
        self.undo_stack.clear()
        self.redo_stack.clear()
        self.refresh_notebooks()
        self.refresh_editor()
        self.refresh_library()

    def refresh_editor(self):
        page = self.current_page()
        self.title_btn.setText(page.title)
        meta = f"{page.notebook} • {fmt_time(page.created_at)}"
        if page.tags:
            meta += " • #" + " #".join(page.tags)
        self.meta_label.setText(meta)
        self.page_label.setText(f"{self.current_index + 1}/{len(self.store.pages)}")
        self.star_btn.setText("★" if page.important else "☆")
        self.star_btn.setStyleSheet("color: #F59E0B; font-size: 18px;" if page.important else "font-size: 18px;")
        self.a_star.setText("Bỏ đánh dấu quan trọng" if page.important else "Đánh dấu quan trọng")
        self.prev_btn.setEnabled(self.current_index > 0)
        self.next_btn.setEnabled(self.current_index < len(self.store.pages) - 1)
        if page.background in self.bg_actions:
            self.bg_actions[page.background].setChecked(True)
        self.a_undo.setEnabled(bool(self.undo_stack))
        self.a_redo.setEnabled(bool(self.redo_stack))
        self.a_replay.setText("Dừng phát lại" if self.replay_points is not None else "Phát lại quá trình viết")
        self.setWindowTitle(f"{page.title} - {APP_NAME}")
        self.canvas.invalidate()

    def refresh_tools(self):
        self.tool_actions[self.tool].setChecked(True)
        for argb, b in self.color_buttons.items():
            b.setChecked(argb == self.pen_color and self.tool != "ERASER")
        self.canvas.setCursor(Qt.CrossCursor if self.mouse_draw else Qt.OpenHandCursor)

    def refresh_notebooks(self):
        cur = self.nb_combo.currentData()
        self.nb_combo.blockSignals(True)
        self.nb_combo.clear()
        self.nb_combo.addItem(f"Tất cả sổ ({len(self.store.pages)})", None)
        for nb in self.store.notebooks:
            n = sum(1 for p in self.store.pages if p.notebook == nb)
            self.nb_combo.addItem(f"{nb} ({n})", nb)
        idx = self.nb_combo.findData(cur) if cur is not None else 0
        self.nb_combo.setCurrentIndex(max(idx, 0))
        self.nb_combo.blockSignals(False)
        tags = sorted({t for p in self.store.pages for t in p.tags})
        cur_tag = self.tag_combo.currentData()
        self.tag_combo.blockSignals(True)
        self.tag_combo.clear()
        self.tag_combo.addItem("Mọi thẻ", None)
        for t in tags:
            self.tag_combo.addItem("#" + t, t)
        ti = self.tag_combo.findData(cur_tag) if cur_tag is not None else 0
        self.tag_combo.setCurrentIndex(max(ti, 0))
        self.tag_combo.setVisible(bool(tags))
        self.tag_combo.blockSignals(False)

    def schedule_library(self):
        self._lib_timer.start(80)

    def visible_pages(self):
        q = self.search.text().strip().lower()
        nb = self.nb_combo.currentData()
        tag = self.tag_combo.currentData()
        days = [0, 1, 7, 30][self.range_combo.currentIndex()]
        since = 0 if days == 0 else start_of_day(now_ms()) - (days - 1) * DAY_MS
        out = []
        for p in self.store.pages:
            if nb is not None and p.notebook != nb:
                continue
            if self.star_only.isChecked() and not p.important:
                continue
            if tag is not None and tag not in p.tags:
                continue
            if p.created_at < since:
                continue
            if q and q not in p.title.lower() and q not in (p.ocr_text or "").lower() and not any(q in t.lower() for t in p.tags):
                continue
            out.append(p)
        sort = self.sort_combo.currentIndex()
        if sort == 0:
            out.sort(key=lambda p: p.created_at, reverse=True)
        elif sort == 1:
            out.sort(key=lambda p: p.created_at)
        else:
            out.sort(key=lambda p: p.title.lower())
        return out

    def thumb(self, page: NotePage) -> QIcon:
        key = (page.updated_at, len(page.strokes), page.background)
        hit = self._thumbs.get(page.id)
        if hit and hit[0] == key:
            return hit[1]
        img = render.render_image(page, 144, use_pressure=False, smooth=False)
        icon = QIcon(QPixmap.fromImage(img))
        self._thumbs[page.id] = (key, icon)
        return icon

    def refresh_library(self):
        selected = set(self.selected_ids())
        cur_id = self.current_page().id
        pages = self.visible_pages()
        lst = self.page_list
        lst.blockSignals(True)
        lst.clear()
        grouped = self.sort_combo.currentIndex() != 2
        last_bucket = None
        header_font = QFont()
        header_font.setBold(True)
        for p in pages:
            if grouped:
                b = day_bucket(p.created_at)
                if b != last_bucket:
                    h = QListWidgetItem(b)
                    h.setFlags(Qt.NoItemFlags)
                    h.setFont(header_font)
                    h.setForeground(QColor("#1F6FEB"))
                    lst.addItem(h)
                    last_bucket = b
            text = ("★ " if p.important else "") + p.title + "\n" + short_time(p.created_at)
            if p.tags:
                text += " • #" + " #".join(p.tags)
            it = QListWidgetItem(self.thumb(p), text)
            it.setData(Qt.UserRole, p.id)
            it.setToolTip(f"{p.title}\n{p.notebook} • {fmt_time(p.created_at)}\n{len(p.strokes)} nét")
            lst.addItem(it)
            if p.id in selected or (not selected and p.id == cur_id):
                it.setSelected(True)
            if p.id == cur_id:
                lst.setCurrentItem(it, QItemSelectionModel.NoUpdate)
                lst.scrollToItem(it)
        lst.blockSignals(False)
        total = len(self.store.pages)
        empty = all(not p.strokes for p in self.store.pages)
        if empty:
            self.lib_hint.setText("Chưa có ghi chú. Bấm \"Kết nối bảng\" rồi viết trên bảng RoWrite, "
                                  "hoặc bấm nút 1 trên bảng để lấy các trang đã viết.")
        else:
            nb = self.store.active_notebook
            self.lib_hint.setText(f"{len(pages)}/{total} trang • trang mới vào sổ \"{nb}\"")

    def refresh_device(self):
        st = self.ble.state
        info = self.ble.info
        if st == READY:
            parts = [f"● {info.get('name') or 'Bảng RoWrite'}"]
            if "battery" in info:
                parts.append(f"Pin {info['battery']}%" + (" (đang sạc)" if info.get("charging") else ""))
            if "pages" in info:
                parts.append(f"{info['pages']} trang trên bảng" if info["pages"] else "Bảng trống")
            text = "   ".join(parts)
            low = info.get("battery", 100) <= 15
            self.device_label.setStyleSheet(f"color: {RED};" if low else "color: #16A34A;")
            self.a_connect.setText("Bảng đã kết nối")
        elif st == CONNECTING:
            text = "○ Đang kết nối bảng..."
            self.device_label.setStyleSheet("")
            self.a_connect.setText("Đang kết nối...")
        elif st == SCANNING:
            text = "○ Đang quét Bluetooth..."
            self.device_label.setStyleSheet("")
            self.a_connect.setText("Kết nối bảng")
        else:
            text = "○ Chưa kết nối bảng (Ctrl+K)"
            self.device_label.setStyleSheet("color: gray;")
            self.a_connect.setText("Kết nối bảng")
        self.device_label.setText(text)
        ready = st == READY
        for a in (self.a_sync, self.a_info, self.a_disconnect, self.a_wipe):
            a.setEnabled(ready)

    # ------------------------------------------------------------------ BLE wiring
    def _connect_ble(self):
        b = self.ble
        b.state_changed.connect(self.on_ble_state)
        b.info_changed.connect(self.on_device_info)
        b.points_received.connect(self.on_points)
        b.pad_event.connect(self.on_pad_event)
        b.page_downloaded.connect(self.import_offline_page)
        b.sync_progress.connect(self.on_sync_progress)
        b.sync_finished.connect(self.on_sync_finished)
        b.error.connect(lambda m: self.show_message(m))

    def on_ble_state(self, st: str):
        if st == READY:
            self.store.settings["last_address"] = self.ble.address
            self.store.settings["last_name"] = self.ble.name
            self.save_meta()
            self.show_message(f"Đã kết nối {self.ble.name}. Viết trên bảng, chữ hiện ngay ở đây.")
        self.refresh_device()

    def on_device_info(self, info: dict):
        bat = info.get("battery")
        if bat is not None:
            if bat <= 15 and not self._low_battery_warned:
                self._low_battery_warned = True
                self.show_message(f"Pin bảng yếu: {bat}%. Hãy sạc bảng sớm.")
            elif bat > 20:
                self._low_battery_warned = False
        self.refresh_device()

    def on_connect_clicked(self):
        st = self.ble.state
        if st == READY:
            self.show_device_info()
            return
        if st in (CONNECTING, SCANNING):
            return
        last = self.store.settings.get("last_address")
        if last and QApplication.keyboardModifiers() != Qt.ShiftModifier and self.ble.state != READY and self._try_last_first:
            self._try_last_first = False
            self.ble.connect_to(last, self.store.settings.get("last_name"))
            self.show_message("Đang kết nối lại bảng lần trước... (bấm lần nữa để chọn bảng khác)")
            return
        self.open_scan()

    _try_last_first = True

    def open_scan(self):
        dlg = ScanDialog(self.ble, self)
        if dlg.exec() == QDialog.Accepted and dlg.chosen:
            address, name = dlg.chosen
            self.ble.connect_to(address, name)

    def change_device(self):
        self.ble.disconnect()
        self.store.settings["last_address"] = None
        self.store.settings["last_name"] = None
        self.save_meta()
        QTimer.singleShot(600, self.open_scan)

    def show_device_info(self):
        i = self.ble.info
        lines = [
            f"Tên: {i.get('name', '-')}",
            f"Địa chỉ: {i.get('address', '-')}",
            f"Firmware: {i.get('firmware', '-')}",
            f"Pin: {str(i['battery']) + '%' if 'battery' in i else '-'}{' (đang sạc)' if i.get('charging') else ''}",
            f"Bộ nhớ bảng: {i.get('pages', '-')} trang • {i.get('used_bytes', 0) // 1024} KB / {i.get('total_bytes', 0) // (1024 * 1024)} MB",
            "Nút 1 / Nút 2: Đồng bộ / Trang mới",
        ]
        QMessageBox.information(self, "Thông tin bảng", "\n".join(lines))

    def wipe_device(self):
        r = QMessageBox.warning(
            self, "Xóa toàn bộ trang trong bảng?",
            "Mọi trang lưu trong bộ nhớ bảng RoWrite sẽ bị xóa vĩnh viễn, không hoàn tác được.\n"
            "Các trang đã đồng bộ vào app vẫn giữ nguyên. Nên bấm \"Đồng bộ\" trước.",
            QMessageBox.Yes | QMessageBox.Cancel, QMessageBox.Cancel)
        if r == QMessageBox.Yes:
            self.ble.delete_all_pages()
            self.show_message("Đã gửi lệnh xóa bộ nhớ bảng")

    def on_sync_progress(self, active: bool, current: int, total: int):
        self.progress.setVisible(active)
        self.cancel_sync_btn.setVisible(active)
        if active:
            self.progress.setRange(0, total)
            self.progress.setValue(current)
            self.progress.setFormat(f"Đồng bộ {current}/{total}")
        else:
            self.sync_imported_shown = True

    def on_sync_finished(self, total: int, failed: int):
        if total == 0:
            self.show_message("Bảng không có trang nào")
        else:
            text = f"Đồng bộ xong: {self.sync_imported} trang mới, {self.sync_skipped} trang đã có"
            if failed:
                text += f", {failed} trang lỗi"
            s = self.store.settings
            if s.get("auto_wipe") and failed == 0 and self.sync_imported + self.sync_skipped == total:
                self.ble.delete_all_pages()
                text += " • đã xóa bộ nhớ bảng"
            if failed:
                self.show_message(text, "Thử lại", self.ble.sync_all)
            else:
                self.show_message(text)
        self.sync_imported = 0
        self.sync_skipped = 0

    # ------------------------------------------------------------------ pad input
    def on_points(self, pts: list):
        for pt in pts:
            # A gap > 300 ms also ends a stroke (same rule as the original app)
            if self._buf and pt.time - self._last_pen_time > 300:
                self.commit_active()
            self._last_pen_time = pt.time
            if pt.pressure > 0:
                if not self._buf and self.current_page().sync_key is not None:
                    # The pad writes on a fresh page after the pages it stored: keep synced pages as they are
                    self.new_page(from_pad=True)
                self._buf.append(StrokePoint(float(pt.x), float(pt.y), float(pt.pressure), pt.time))
                self.active_stroke = InkStroke(list(self._buf), self.pen_color, self.pen_width, self.tool == "HIGHLIGHTER")
            else:
                self.commit_active()
        self.canvas.update()

    def commit_active(self):
        if not self._buf:
            if self.active_stroke is not None:
                self.active_stroke = None
                self.canvas.update()
            return
        stroke = InkStroke(list(self._buf), self.pen_color, self.pen_width, self.tool == "HIGHLIGHTER")
        self._buf = []
        self.active_stroke = None
        page = self.current_page()
        self.push_undo(page)
        page.strokes = page.strokes + [stroke]
        self.touch_page(page)
        self.save()
        self.refresh_editor()
        self.schedule_library()

    def on_pad_event(self, code: int, label: str):
        if code == P.EVENT_BUTTON_1_TAP:
            QApplication.beep()
            if self.ble.syncing:
                self.show_message("Đang đồng bộ, vui lòng chờ...")
            else:
                self.commit_active()
                self.show_message("Nút 1: đồng bộ trang từ bảng...")
                self.ble.sync_all()
        elif code == P.EVENT_BUTTON_2_TAP:
            QApplication.beep()
            self.commit_active()
            if not self.current_page().strokes:
                self.show_message("Nút 2: đã ở trang mới")
            else:
                self.new_page(from_pad=True)
                self.show_message("Nút 2: đã lưu trang và tạo trang mới")
        elif code == P.EVENT_IMPORTANT_NOTE:
            self.toggle_star_current()
        elif code in (P.EVENT_LOW_POWER, P.EVENT_FULL_STORAGE, P.EVENT_LESS_STORAGE):
            msg = {P.EVENT_LOW_POWER: "Pin bảng yếu, hãy sạc bảng",
                   P.EVENT_FULL_STORAGE: "Bộ nhớ bảng đầy: đồng bộ rồi xóa bộ nhớ bảng",
                   P.EVENT_LESS_STORAGE: "Bộ nhớ bảng sắp đầy"}[code]
            self.show_message(msg)

    @staticmethod
    def pad_timestamp(strokes: list) -> int:
        now = now_ms()
        try:
            t = strokes[0].points[0].time
        except IndexError:
            return now
        min_sec = 1_483_228_800
        if min_sec <= t <= now // 1000 + 86_400:
            return t * 1000
        if min_sec * 1000 <= t <= now + 86_400_000:
            return t
        return now

    def find_realtime_duplicate(self, offline: list) -> int:
        for idx, page in enumerate(self.store.pages):
            if page.sync_key is not None or not page.strokes:
                continue
            cands = [s for s in page.strokes if not s.highlighter and s.points]
            if len(cands) < len(offline) // 2:
                continue
            matched = 0
            for s in offline:
                f = s.points[0]
                for c in cands:
                    cf = c.points[0]
                    if abs(cf.x - f.x) < 80 and abs(cf.y - f.y) < 80 and abs(len(c.points) - len(s.points)) <= max(6, len(s.points) // 3):
                        matched += 1
                        break
            if matched >= len(offline) * 0.7:
                return idx
        return -1

    def import_offline_page(self, page_index: int, raw: bytes):
        key = hashlib.sha1(raw).hexdigest()
        if any(p.sync_key == key for p in self.store.pages):
            self.sync_skipped += 1
            return
        strokes = []
        buf = []
        for pt in P.parse_offline_page(raw):
            if pt.pressure > 0:
                buf.append(StrokePoint(float(pt.x), float(pt.y), float(pt.pressure), pt.time))
            elif buf:
                strokes.append(InkStroke(buf))
                buf = []
        if buf:
            strokes.append(InkStroke(buf))
        if not strokes:
            self.sync_skipped += 1
            return
        dup = self.find_realtime_duplicate(strokes)
        if dup >= 0:
            self.store.pages[dup].sync_key = key
            self.sync_skipped += 1
            self.save()
            return
        page = NotePage(
            id=self.store.next_id(),
            title=f"Bảng #{page_index + 1}",
            strokes=strokes,
            created_at=self.pad_timestamp(strokes),
            sync_key=key,
            notebook=self.store.active_notebook,
            background=self.store.settings.get("default_bg", "PLAIN"),
        )
        pages = self.store.pages
        cur = self.current_page()
        if len(pages) == 1 and not pages[0].strokes and pages[0].sync_key is None:
            pages.clear()
            stay = False
        else:
            stay = bool(cur.strokes)
        pages.append(page)
        if not stay:
            self.current_index = len(pages) - 1
        else:
            self.current_index = pages.index(cur)
        self.sync_imported += 1
        self.undo_stack.clear()
        self.redo_stack.clear()
        self.save()
        self.refresh_notebooks()
        self.refresh_editor()
        self.schedule_library()

    # ------------------------------------------------------------------ mouse / tablet drawing
    def touch_start(self, x, y, pressure):
        self.stop_replay()
        if self.tool == "ERASER":
            self._gesture_snap = False
            self.erase_at(x, y)
            return
        self._buf = [StrokePoint(x, y, pressure, now_ms())]
        self.active_stroke = InkStroke(list(self._buf), self.pen_color, self.pen_width, self.tool == "HIGHLIGHTER")
        self.canvas.update()

    def touch_move(self, x, y, pressure):
        if self.tool == "ERASER":
            self.erase_at(x, y)
            return
        if not self._buf:
            return
        self._buf.append(StrokePoint(x, y, pressure, now_ms()))
        self.active_stroke = InkStroke(list(self._buf), self.pen_color, self.pen_width, self.tool == "HIGHLIGHTER")
        self.canvas.update()

    def touch_end(self):
        if self.tool == "ERASER":
            if self._gesture_snap:
                self.save()
                self.schedule_library()
            return
        self.commit_active()

    def erase_at(self, x, y):
        page = self.current_page()
        r2 = 220.0 * 220.0
        keep = [s for s in page.strokes if not any((p.x - x) ** 2 + (p.y - y) ** 2 < r2 for p in s.points)]
        if len(keep) != len(page.strokes):
            if not self._gesture_snap:
                self.push_undo(page)
                self._gesture_snap = True
            page.strokes = keep
            self.touch_page(page)
            self.refresh_editor()

    # ------------------------------------------------------------------ tools
    def set_tool(self, key: str):
        self.tool = key
        self.refresh_tools()

    def set_color(self, argb: int):
        self.pen_color = argb
        if self.tool == "ERASER":
            self.tool = "PEN"
        self.store.settings["pen_color"] = argb
        self.save_meta()
        self.refresh_tools()

    def set_width(self, v: int):
        self.pen_width = v / 10.0
        self.store.settings["pen_width"] = self.pen_width
        self._lib_timer.start(400)

    # ------------------------------------------------------------------ undo / redo
    def push_undo(self, page: NotePage):
        self.undo_stack.append((page.id, list(page.strokes)))
        del self.undo_stack[:-60]
        self.redo_stack.clear()

    def _restore(self, src: list, dst: list):
        if not src:
            return
        pid, strokes = src.pop()
        idx, page = self.page_by_id(pid)
        if page is None:
            return
        dst.append((pid, list(page.strokes)))
        page.strokes = strokes
        self.touch_page(page)
        self.current_index = idx
        self.save()
        self.refresh_editor()
        self.schedule_library()

    def undo(self):
        self._restore(self.undo_stack, self.redo_stack)

    def redo(self):
        self._restore(self.redo_stack, self.undo_stack)

    # ------------------------------------------------------------------ replay
    def toggle_replay(self):
        if self.replay_points is not None:
            self.stop_replay()
            return
        total = self.current_page().point_count()
        if total == 0:
            return
        self._replay_total = total
        self._replay_step_size = max(total // 400, 2)
        self.replay_points = 0
        self._replay_timer.start(16)
        self.refresh_editor()

    def _replay_step(self):
        if self.replay_points is None:
            self._replay_timer.stop()
            return
        self.replay_points += self._replay_step_size
        if self.replay_points >= self._replay_total + self._replay_step_size * 25:
            self.stop_replay()
            return
        self.canvas.update()

    def stop_replay(self):
        if self.replay_points is not None:
            self._replay_timer.stop()
            self.replay_points = None
            self.refresh_editor()

    # ------------------------------------------------------------------ pages
    def select_index(self, idx: int):
        if 0 <= idx < len(self.store.pages):
            self.stop_replay()
            self.commit_active()
            self.current_index = idx
            self.refresh_editor()
            self.refresh_library()

    def select_id(self, pid: int):
        idx, _ = self.page_by_id(pid)
        if idx >= 0 and idx != self.current_index:
            self.select_index(idx)

    def new_page(self, from_pad: bool = False):
        self.stop_replay()
        self.commit_active()
        nid = self.store.next_id()
        page = NotePage(id=nid, title=f"Trang {nid}", notebook=self.store.active_notebook,
                        background=self.store.settings.get("default_bg", "PLAIN"))
        self.store.pages.append(page)
        self.current_index = len(self.store.pages) - 1
        if not from_pad and self.ble.state == READY:
            self.ble.new_page_on_device()
        self.save()
        self.refresh_notebooks()
        self.refresh_editor()
        self.refresh_library()

    def take_snapshot(self):
        self.snapshot = ([p for p in self.store.pages], list(self.store.notebooks), self.current_index,
                         {p.id: (list(p.strokes), p.notebook) for p in self.store.pages})

    def restore_snapshot(self):
        snap = self.snapshot
        if snap is None:
            return
        self.snapshot = None
        pages, notebooks, cur, contents = snap
        for p in pages:
            if p.id in contents:
                p.strokes, p.notebook = list(contents[p.id][0]), contents[p.id][1]
        self.store.pages = pages
        self.store.notebooks = notebooks
        for p in pages:
            self.store.deleted.pop(p.uid, None)
        self.current_index = cur
        self.undo_stack.clear()
        self.redo_stack.clear()
        self.save()
        self.save_meta()
        self.refresh_all()
        self.show_message("Đã hoàn tác")

    def delete_pages(self, ids: set):
        removed = [p for p in self.store.pages if p.id in ids]
        if not removed:
            return
        self.stop_replay()
        self.take_snapshot()
        self.store.mark_deleted(removed)
        self.save_meta()
        cur_id = self.current_page().id
        remaining = [p for p in self.store.pages if p.id not in ids]
        if not remaining:
            remaining = [NotePage(id=self.store.next_id(), title="Trang mới", notebook=self.store.active_notebook)]
        self.store.pages = remaining
        idx, _ = self.page_by_id(cur_id)
        self.current_index = idx if idx >= 0 else min(self.current_index, len(remaining) - 1)
        self.undo_stack.clear()
        self.redo_stack.clear()
        self.save()
        self.refresh_all()
        label = f"Đã xóa \"{removed[0].title}\"" if len(removed) == 1 else f"Đã xóa {len(removed)} trang"
        self.show_message(label, "Hoàn tác", self.restore_snapshot)

    def delete_current(self):
        self.delete_pages({self.current_page().id})

    def delete_selected(self):
        ids = set(self.selected_ids())
        if ids:
            self.delete_pages(ids)

    def clear_page(self):
        page = self.current_page()
        if not page.strokes:
            return
        self.push_undo(page)
        page.strokes = []
        self.touch_page(page)
        self.save()
        self.refresh_editor()
        self.schedule_library()
        self.show_message("Đã xóa nét trên trang", "Hoàn tác", self.undo)

    def rename_page(self, page: NotePage):
        text, ok = QInputDialog.getText(self, "Đổi tên trang", "Tên trang:", text=page.title)
        if ok and text.strip():
            page.title = text.strip()
            self.touch_page(page)
            self.save()
            self.refresh_editor()
            self.refresh_library()

    def rename_current(self):
        self.rename_page(self.current_page())

    def tag_pages(self, pages: list):
        if not pages:
            return
        known = sorted({t for p in self.store.pages for t in p.tags})
        hint = ("Thẻ đã dùng: " + ", ".join(known) + "\n") if known else ""
        text, ok = QInputDialog.getText(self, "Gắn thẻ", hint + "Các thẻ cách nhau bằng dấu phẩy:",
                                        text=", ".join(pages[0].tags))
        if not ok:
            return
        tags = []
        for t in text.replace("#", ",").split(","):
            t = t.strip()
            if t and t not in tags:
                tags.append(t)
        for p in pages:
            p.tags = list(tags)
            self.touch_page(p)
        self.save()
        self.refresh_notebooks()
        self.refresh_editor()
        self.refresh_library()

    def tag_current(self):
        self.tag_pages([self.current_page()])

    def move_pages(self, ids: set):
        if not ids:
            return
        items = list(self.store.notebooks) + ["+ Sổ mới..."]
        cur = next((p.notebook for p in self.store.pages if p.id in ids), DEFAULT_NOTEBOOK)
        nb, ok = QInputDialog.getItem(self, "Chuyển sang sổ", f"Chuyển {len(ids)} trang sang sổ:", items,
                                      items.index(cur) if cur in items else 0, False)
        if not ok:
            return
        if nb == items[-1]:
            nb = self.new_notebook()
            if not nb:
                return
        for p in self.store.pages:
            if p.id in ids:
                p.notebook = nb
                self.touch_page(p)
        self.save()
        self.refresh_all()
        self.show_message(f"Đã chuyển {len(ids)} trang sang sổ \"{nb}\"")

    def move_current(self):
        self.move_pages({self.current_page().id})

    def set_star(self, ids: set, value: bool):
        for p in self.store.pages:
            if p.id in ids:
                p.important = value
                self.touch_page(p)
        self.save()
        self.refresh_editor()
        self.refresh_library()

    def toggle_star_current(self):
        page = self.current_page()
        self.set_star({page.id}, not page.important)

    def set_background(self, key: str):
        page = self.current_page()
        page.background = key
        self.touch_page(page)
        self.save()
        self.refresh_editor()
        self.schedule_library()

    # ------------------------------------------------------------------ notebooks
    def on_notebook_filter(self, _i):
        nb = self.nb_combo.currentData()
        if nb is not None:
            self.store.active_notebook = nb
            self.save_meta()
        self.refresh_library()

    def new_notebook(self):
        name, ok = QInputDialog.getText(self, "Sổ mới", "Tên sổ:")
        name = name.strip()
        if not ok or not name:
            return None
        if name in self.store.notebooks:
            self.show_message("Sổ này đã có")
            return name
        self.store.notebooks.append(name)
        self.store.active_notebook = name
        self.save_meta()
        self.refresh_notebooks()
        self.nb_combo.setCurrentIndex(self.nb_combo.findData(name))
        return name

    def rename_notebook(self):
        nb = self.nb_combo.currentData()
        if nb is None:
            self.show_message("Hãy chọn một sổ trong danh sách trước")
            return
        name, ok = QInputDialog.getText(self, "Đổi tên sổ", "Tên mới:", text=nb)
        name = name.strip()
        if not ok or not name or name == nb:
            return
        if name in self.store.notebooks:
            self.show_message("Tên sổ đã có")
            return
        self.store.notebooks = [name if n == nb else n for n in self.store.notebooks]
        for p in self.store.pages:
            if p.notebook == nb:
                p.notebook = name
                self.touch_page(p)
        if self.store.active_notebook == nb:
            self.store.active_notebook = name
        self.save()
        self.save_meta()
        self.refresh_notebooks()
        self.nb_combo.setCurrentIndex(self.nb_combo.findData(name))
        self.refresh_editor()

    def delete_notebook(self):
        nb = self.nb_combo.currentData()
        if nb is None or nb == DEFAULT_NOTEBOOK:
            self.show_message("Không xóa được sổ này")
            return
        self.take_snapshot()
        self.store.notebooks = [n for n in self.store.notebooks if n != nb]
        for p in self.store.pages:
            if p.notebook == nb:
                p.notebook = DEFAULT_NOTEBOOK
                self.touch_page(p)
        self.store.active_notebook = DEFAULT_NOTEBOOK
        self.save()
        self.save_meta()
        self.refresh_all()
        self.show_message(f"Đã xóa sổ \"{nb}\", các trang chuyển về \"{DEFAULT_NOTEBOOK}\"", "Hoàn tác", self.restore_snapshot)

    # ------------------------------------------------------------------ library events
    def selected_ids(self) -> list:
        return [it.data(Qt.UserRole) for it in self.page_list.selectedItems() if it.data(Qt.UserRole) is not None]

    def on_item_clicked(self, item: QListWidgetItem):
        pid = item.data(Qt.UserRole)
        if pid is None:
            return
        if QApplication.keyboardModifiers() & (Qt.ControlModifier | Qt.ShiftModifier):
            return
        self.select_id(pid)

    def library_menu(self, pos):
        item = self.page_list.itemAt(pos)
        if item is not None and item.data(Qt.UserRole) is not None and not item.isSelected():
            self.page_list.clearSelection()
            item.setSelected(True)
        ids = set(self.selected_ids())
        if not ids:
            return
        pages = [p for p in self.store.pages if p.id in ids]
        m = QMenu(self)
        if len(pages) == 1:
            m.addAction("Mở", lambda: self.select_id(pages[0].id))
            m.addAction("Đổi tên...", lambda: self.rename_page(pages[0]))
        m.addAction("Gắn thẻ...", lambda: self.tag_pages(pages))
        m.addAction("Chuyển sổ...", lambda: self.move_pages(ids))
        all_star = all(p.important for p in pages)
        m.addAction("Bỏ đánh dấu quan trọng" if all_star else "Đánh dấu quan trọng", lambda: self.set_star(ids, not all_star))
        m.addAction(f"Xuất {len(pages)} trang...", lambda: self.export_dialog(preselected=ids))
        m.addSeparator()
        a = m.addAction(f"Xóa {len(pages)} trang" if len(pages) > 1 else "Xóa trang", lambda: self.delete_pages(ids))
        a.setIcon(color_icon(0xFFDC2626, 10))
        m.exec(self.page_list.viewport().mapToGlobal(pos))

    # ------------------------------------------------------------------ export / backup
    def export_dialog(self, preselected: set | None = None):
        self.commit_active()
        page = self.current_page()
        sel = set(preselected) if preselected else set(self.selected_ids())
        nb_pages = [p for p in self.store.pages if p.notebook == page.notebook and p.strokes]
        all_pages = [p for p in self.store.pages if p.strokes]
        scopes = []
        if len(sel) > 1 or (sel and page.id not in sel):
            scopes.append(("SEL", f"Các trang đã chọn ({len(sel)})", len(sel)))
        scopes += [("CUR", f"Trang này: {page.title}", 1),
                   ("NB", f"Cả sổ \"{page.notebook}\" ({len(nb_pages)} trang)", len(nb_pages)),
                   ("ALL", f"Tất cả ({len(all_pages)} trang)", len(all_pages))]
        dlg = ExportDialog(scopes, self)
        if dlg.exec() != QDialog.Accepted:
            return
        scope, fmt = dlg.result_keys()
        pages = {"SEL": [p for p in self.store.pages if p.id in sel], "CUR": [page],
                 "NB": nb_pages, "ALL": all_pages}.get(scope, [page])
        pages = sorted(pages, key=lambda p: p.created_at)
        if not pages:
            return
        self.export_pages(pages, fmt)

    def export_pages(self, pages: list, fmt: str):
        base = docs_dir()
        title = pages[0].title if len(pages) == 1 else f"{len(pages)}_trang"
        default = str(base / f"QUYTM_{safe_name(title)}_{stamp()}")
        out_dir = None
        ok = False
        if fmt == "PDF":
            path, _ = QFileDialog.getSaveFileName(self, "Xuất PDF", default + ".pdf", "PDF (*.pdf)")
            if not path:
                return
            ok = render.export_pdf(pages, path, self.use_pressure)
            out_dir = os.path.dirname(path)
        elif fmt == "TXT":
            path, _ = QFileDialog.getSaveFileName(self, "Xuất văn bản", default + ".txt", "Văn bản (*.txt)")
            if not path:
                return
            ok = render.export_text(pages, path, fmt_time)
            out_dir = os.path.dirname(path)
        else:
            ext = fmt.lower()
            if len(pages) == 1:
                path, _ = QFileDialog.getSaveFileName(self, f"Xuất {fmt}", default + "." + ext, f"{fmt} (*.{ext})")
                if not path:
                    return
                ok = render.export_png(pages[0], path, self.use_pressure) if fmt == "PNG" else render.export_svg(pages[0], path, self.use_pressure)
                out_dir = os.path.dirname(path)
            else:
                d = QFileDialog.getExistingDirectory(self, f"Chọn thư mục lưu {len(pages)} file {fmt}", str(base))
                if not d:
                    return
                ok = True
                for i, p in enumerate(pages, 1):
                    path = os.path.join(d, f"QUYTM_{i:02d}_{safe_name(p.title)}.{ext}")
                    r = render.export_png(p, path, self.use_pressure) if fmt == "PNG" else render.export_svg(p, path, self.use_pressure)
                    ok = ok and r
                out_dir = d
        if ok:
            self.show_message(f"Đã xuất {len(pages)} trang ({fmt})", "Mở thư mục",
                              lambda: QDesktopServices.openUrl(QUrl.fromLocalFile(out_dir)))
        else:
            self.show_message("Xuất không thành công")

    def backup(self):
        default = str(docs_dir() / f"QUYTM_ROWRITE_backup_{stamp()}.zip")
        path, _ = QFileDialog.getSaveFileName(self, "Sao lưu tất cả ghi chú", default, "Bản sao lưu (*.zip)")
        if not path:
            return
        try:
            Store.write_backup(path, self.store.pages, self.store.notebooks)
            self.show_message(f"Đã sao lưu {len(self.store.pages)} trang. Mở file này trên điện thoại để chuyển ghi chú.",
                              "Mở thư mục", lambda: QDesktopServices.openUrl(QUrl.fromLocalFile(os.path.dirname(path))))
        except OSError as e:
            self.show_message(f"Lỗi sao lưu: {e}")

    def restore(self, path: str | None = None):
        if not path:
            path, _ = QFileDialog.getOpenFileName(self, "Khôi phục từ bản sao lưu", str(docs_dir()), "Bản sao lưu (*.zip)")
            if not path:
                return
        try:
            pages, notebooks = Store.read_backup(path)
        except Exception as e:
            self.show_message(f"Không đọc được bản sao lưu: {e}")
            return
        added, skipped = self.store.merge_backup(pages, notebooks)
        self.undo_stack.clear()
        self.redo_stack.clear()
        self.save()
        self.save_meta()
        self.current_index = min(self.current_index, len(self.store.pages) - 1)
        self.refresh_all()
        self.show_message(f"Khôi phục xong: {added} trang mới, {skipped} trang đã có")

    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls() and any(u.toLocalFile().lower().endswith(".zip") for u in e.mimeData().urls()):
            e.acceptProposedAction()

    def dropEvent(self, e):
        for u in e.mimeData().urls():
            f = u.toLocalFile()
            if f.lower().endswith(".zip"):
                self.restore(f)
                break

    # ------------------------------------------------------------------ settings / help
    def open_settings(self):
        dlg = SettingsDialog(self.store.settings, self)
        if dlg.exec() != QDialog.Accepted:
            return
        s = dlg.values()
        self.store.settings.update(s)
        self.mouse_draw = s["mouse_draw"]
        self.use_pressure = s["use_pressure"]
        render.InkSettings.smoothing = s["smoothing"]
        render.InkSettings.gamma = s["gamma"]
        self.ble.auto_sync = s["auto_sync"]
        self.save_meta()
        if s.get("lan_enabled", True) and not self.lan.enabled:
            self.start_lan()
        elif not s.get("lan_enabled", True) and self.lan.enabled:
            self.lan.stop()
        apply_theme(QApplication.instance(), s["theme"])
        self._thumbs.clear()
        self.refresh_all()

    def show_welcome(self):
        QMessageBox.information(
            self, f"Chào mừng đến {APP_NAME}",
            "App dành cho bảng viết Royole RoWrite, chạy hoàn toàn offline: không tài khoản, không internet, "
            "ghi chú chỉ lưu trên máy này.\n\n"
            "1. Bật Bluetooth của máy tính (Cài đặt Windows > Bluetooth).\n"
            "2. Giữ nút nguồn trên bảng đến khi đèn xanh nhấp nháy.\n"
            "3. Bấm \"Kết nối bảng\" (Ctrl+K) và chọn bảng RY....\n\n"
            "Viết trên bảng: chữ hiện ngay trên màn hình.\n"
            "Nút 1 trên bảng: đồng bộ các trang đã viết khi chưa kết nối.\n"
            "Nút 2 trên bảng: lưu trang và sang trang mới.\n\n"
            "Chuyển ghi chú với điện thoại: Tệp > Sao lưu (.zip) rồi mở file trên app Android "
            "(Khôi phục), và ngược lại. Có thể kéo thả file .zip vào cửa sổ này.\n\n"
            "Lưu ý: mỗi lúc bảng chỉ kết nối với một thiết bị (điện thoại hoặc máy tính).")
        self.store.settings["onboarded"] = True
        self.save_meta()

    def show_shortcuts(self):
        QMessageBox.information(self, "Phím tắt", "\n".join([
            "Ctrl+K  Kết nối bảng          F5  Đồng bộ",
            "Ctrl+N  Trang mới             Ctrl+E  Xuất / chia sẻ",
            "Ctrl+Z / Ctrl+Y  Hoàn tác / Làm lại",
            "P / H / E  Bút / Dạ quang / Tẩy",
            "PgUp / PgDn  Trang trước / sau",
            "Ctrl + lăn chuột, Ctrl+= / Ctrl+-  Phóng to / thu nhỏ, Ctrl+0  Vừa khung",
            "F2  Đổi tên    Ctrl+T  Gắn thẻ    Ctrl+M  Chuyển sổ    Ctrl+D  Quan trọng",
            "Ctrl+F  Tìm kiếm   Delete  Xóa trang đang chọn trong thư viện",
            "Ctrl+B  Sao lưu    Ctrl+O  Khôi phục",
        ]))

    def show_about(self):
        QMessageBox.about(self, APP_NAME, f"{APP_NAME} {APP_VERSION} cho Windows\n\n"
                          "App offline cho bảng Royole RoWrite RY0201.\n"
                          f"Dữ liệu: {self.store.dir}")

    def closeEvent(self, e):
        self.commit_active()
        self.save()
        self.save_meta()
        self.lan.stop()
        if self.ble.client is not None:
            self.ble.disconnect()
        super().closeEvent(e)
