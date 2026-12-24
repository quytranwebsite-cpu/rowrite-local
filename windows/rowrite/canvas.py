"""The paper: shows the current page, draws with mouse / pen tablet, zooms and pans."""
from __future__ import annotations

from PySide6.QtCore import QEvent, QPoint, Qt, Signal
from PySide6.QtGui import QColor, QPainter, QPixmap
from PySide6.QtWidgets import QFrame, QScrollArea, QWidget

from . import render
from .model import ASPECT, SENSOR_H, SENSOR_W


class PageCanvas(QWidget):
    zoom_changed = Signal(float)

    def __init__(self, ctrl, parent=None):
        super().__init__(parent)
        self.ctrl = ctrl
        self.zoom = 1.0
        self.base_h = 800
        self.scroll: QScrollArea | None = None
        self._cache = None
        self._cache_key = None
        self._drawing = False
        self._pan_from = None
        self.setAttribute(Qt.WA_TabletTracking, False)
        self.setFocusPolicy(Qt.StrongFocus)
        self.setCursor(Qt.CrossCursor)
        self.apply_size()

    # ------------------------------------------------------------------ size / zoom
    def apply_size(self):
        h = max(int(self.base_h * self.zoom), 120)
        w = max(int(h * ASPECT), 80)
        self.setFixedSize(w, h)
        self.invalidate()

    def set_zoom(self, z: float, anchor: QPoint | None = None):
        z = min(max(z, 0.4), 6.0)
        if abs(z - self.zoom) < 1e-3:
            return
        old_w, old_h = self.width(), self.height()
        rel = None
        if anchor is not None and self.scroll is not None:
            rel = (anchor.x() / max(old_w, 1), anchor.y() / max(old_h, 1), anchor - self._scroll_offset())
        self.zoom = z
        self.apply_size()
        if rel is not None:
            hs = self.scroll.horizontalScrollBar()
            vs = self.scroll.verticalScrollBar()
            hs.setValue(int(rel[0] * self.width() - rel[2].x()))
            vs.setValue(int(rel[1] * self.height() - rel[2].y()))
        self.zoom_changed.emit(self.zoom)

    def _scroll_offset(self) -> QPoint:
        if self.scroll is None:
            return QPoint(0, 0)
        return QPoint(self.scroll.horizontalScrollBar().value(), self.scroll.verticalScrollBar().value())

    def invalidate(self):
        self._cache_key = None
        self.update()

    # ------------------------------------------------------------------ paint
    def paintEvent(self, _event):
        page = self.ctrl.current_page()
        w, h = self.width(), self.height()
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing, True)
        use_pressure = self.ctrl.use_pressure
        if self.ctrl.replay_points is not None:
            render.draw_page(p, page, w, h, use_pressure, max_points=self.ctrl.replay_points)
        else:
            dpr = self.devicePixelRatioF()
            key = (page.id, page.updated_at, len(page.strokes), page.background, w, h, dpr,
                   use_pressure, render.InkSettings.smoothing, render.InkSettings.gamma)
            if key != self._cache_key or self._cache is None:
                pm = QPixmap(int(w * dpr), int(h * dpr))
                pm.setDevicePixelRatio(dpr)
                pm.fill(QColor(255, 255, 255))
                pp = QPainter(pm)
                render.draw_page(pp, page, w, h, use_pressure)
                pp.end()
                self._cache = pm
                self._cache_key = key
            p.drawPixmap(0, 0, self._cache)
            active = self.ctrl.active_stroke
            if active is not None:
                render.draw_stroke(p, active, w / SENSOR_W, h / SENSOR_H, w / 1080.0 * 2.0, use_pressure)
        p.setPen(QColor(0, 0, 0, 45))
        p.setBrush(Qt.NoBrush)
        p.drawRect(0, 0, w - 1, h - 1)
        p.end()

    # ------------------------------------------------------------------ input
    def _to_sensor(self, pos):
        return (min(max(pos.x(), 0), self.width()) / max(self.width(), 1) * SENSOR_W,
                min(max(pos.y(), 0), self.height()) / max(self.height(), 1) * SENSOR_H)

    def mousePressEvent(self, e):
        if e.button() == Qt.LeftButton and self.ctrl.mouse_draw:
            self._drawing = True
            x, y = self._to_sensor(e.position())
            self.ctrl.touch_start(x, y, 1000.0)
        elif e.button() in (Qt.MiddleButton, Qt.LeftButton):
            self._pan_from = e.globalPosition().toPoint()
            self.setCursor(Qt.ClosedHandCursor)

    def mouseMoveEvent(self, e):
        if self._drawing:
            x, y = self._to_sensor(e.position())
            self.ctrl.touch_move(x, y, 1000.0)
        elif self._pan_from is not None and self.scroll is not None:
            now = e.globalPosition().toPoint()
            d = now - self._pan_from
            self._pan_from = now
            self.scroll.horizontalScrollBar().setValue(self.scroll.horizontalScrollBar().value() - d.x())
            self.scroll.verticalScrollBar().setValue(self.scroll.verticalScrollBar().value() - d.y())

    def mouseReleaseEvent(self, e):
        if self._drawing:
            self._drawing = False
            self.ctrl.touch_end()
        if self._pan_from is not None:
            self._pan_from = None
            self.setCursor(Qt.CrossCursor)

    def mouseDoubleClickEvent(self, e):
        if not self.ctrl.mouse_draw:
            self.set_zoom(1.0 if self.zoom > 1.05 else 2.5, e.position().toPoint())

    def tabletEvent(self, e):
        # Pen tablets / touch pens on Windows: real pressure
        if not self.ctrl.mouse_draw:
            e.ignore()
            return
        x, y = self._to_sensor(e.position())
        pressure = max(e.pressure(), 0.05) * 2047.0
        t = e.type()
        if t == QEvent.TabletPress:
            self._drawing = True
            self.ctrl.touch_start(x, y, pressure)
        elif t == QEvent.TabletMove and self._drawing:
            self.ctrl.touch_move(x, y, pressure)
        elif t == QEvent.TabletRelease and self._drawing:
            self._drawing = False
            self.ctrl.touch_end()
        e.accept()

    def wheelEvent(self, e):
        if e.modifiers() & Qt.ControlModifier:
            steps = e.angleDelta().y() / 120.0
            self.set_zoom(self.zoom * (1.15 ** steps), e.position().toPoint())
            e.accept()
        else:
            e.ignore()


class CanvasArea(QScrollArea):
    """Scroll area that keeps the page fitted to the window height at zoom 100%."""

    def __init__(self, canvas: PageCanvas, parent=None):
        super().__init__(parent)
        self.canvas = canvas
        canvas.scroll = self
        self.setWidget(canvas)
        self.setAlignment(Qt.AlignCenter)
        self.setFrameShape(QFrame.NoFrame)
        self.setWidgetResizable(False)
        self.setObjectName("canvasArea")

    def resizeEvent(self, e):
        super().resizeEvent(e)
        vh = self.viewport().height() - 24
        vw = self.viewport().width() - 24
        base = max(min(vh, int(vw / ASPECT)), 200)
        if base != self.canvas.base_h:
            self.canvas.base_h = base
            self.canvas.apply_size()
